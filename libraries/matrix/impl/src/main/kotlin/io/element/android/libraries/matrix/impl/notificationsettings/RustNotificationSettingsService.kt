/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2023-2025 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.matrix.impl.notificationsettings

import io.element.android.libraries.core.coroutine.CoroutineDispatchers
import io.element.android.libraries.core.coroutine.suspendLazy
import io.element.android.libraries.core.extensions.runCatchingExceptions
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.notificationsettings.NotificationSettingsService
import io.element.android.libraries.matrix.api.room.RoomNotificationMode
import io.element.android.libraries.matrix.api.room.RoomNotificationSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import org.matrix.rustcomponents.sdk.Client
import org.matrix.rustcomponents.sdk.NotificationSettingsDelegate
import org.matrix.rustcomponents.sdk.NotificationSettingsException
import timber.log.Timber
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class RustNotificationSettingsService(
    private val client: Client,
    sessionCoroutineScope: CoroutineScope,
    private val dispatchers: CoroutineDispatchers,
) : NotificationSettingsService {
    private val notificationSettings by suspendLazy(sessionCoroutineScope.coroutineContext + dispatchers.io) { client.getNotificationSettings() }
    // 2ecure: the reaction switch's last successful write, until the synced push rules show it.
    @Volatile private var reactionNotificationsWritten: Boolean? = null
    private val _notificationSettingsChangeFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val notificationSettingsChangeFlow: SharedFlow<Unit> = _notificationSettingsChangeFlow.asSharedFlow()

    private var notificationSettingsDelegate = object : NotificationSettingsDelegate {
        override fun settingsDidChange() {
            _notificationSettingsChangeFlow.tryEmit(Unit)
        }
    }

    suspend fun start() {
        notificationSettings.await().setDelegate(notificationSettingsDelegate)
    }

    suspend fun destroy() {
        notificationSettings.await().setDelegate(null)
    }

    override suspend fun getRoomNotificationSettings(roomId: RoomId, isEncrypted: Boolean, isOneToOne: Boolean): Result<RoomNotificationSettings> = withContext(
        dispatchers.io
    ) {
        runCatchingExceptions {
                notificationSettings.await().getRoomNotificationSettings(roomId.value, isEncrypted, isOneToOne).let(RoomNotificationSettingsMapper::map)
        }
    }

    override suspend fun getDefaultRoomNotificationMode(isEncrypted: Boolean, isOneToOne: Boolean): Result<RoomNotificationMode> = withContext(dispatchers.io) {
        runCatchingExceptions {
                notificationSettings.await().getDefaultRoomNotificationMode(isEncrypted, isOneToOne).let(RoomNotificationSettingsMapper::mapMode)
        }
    }

    override suspend fun setDefaultRoomNotificationMode(
        isEncrypted: Boolean,
        mode: RoomNotificationMode,
        isDM: Boolean
    ): Result<Unit> = withContext(dispatchers.io) {
        runCatchingExceptions {
            try {
                notificationSettings.await().setDefaultRoomNotificationMode(isEncrypted, isDM, mode.let(RoomNotificationSettingsMapper::mapMode))
            } catch (exception: NotificationSettingsException.RuleNotFound) {
                // `setDefaultRoomNotificationMode` updates multiple rules including unstable rules (e.g. the polls push rules defined in the MSC3930)
                // since production home servers may not have these rules yet, we drop the RuleNotFound error
                Timber.w("Unable to find the rule: ${exception.ruleId}")
            }
        }
    }

    override suspend fun setRoomNotificationMode(roomId: RoomId, mode: RoomNotificationMode): Result<Unit> = withContext(dispatchers.io) {
        runCatchingExceptions {
            notificationSettings.await().setRoomNotificationMode(roomId.value, mode.let(RoomNotificationSettingsMapper::mapMode))
        }
    }

    override suspend fun restoreDefaultRoomNotificationMode(roomId: RoomId): Result<Unit> = withContext(dispatchers.io) {
        runCatchingExceptions {
            notificationSettings.await().restoreDefaultRoomNotificationMode(roomId.value)
        }
    }

    override suspend fun muteRoom(roomId: RoomId): Result<Unit> = setRoomNotificationMode(roomId, RoomNotificationMode.MUTE)

    override suspend fun unmuteRoom(roomId: RoomId, isEncrypted: Boolean, isOneToOne: Boolean) = withContext(dispatchers.io) {
        runCatchingExceptions {
            notificationSettings.await().unmuteRoom(roomId.value, isEncrypted, isOneToOne)
        }
    }

    override suspend fun isRoomMentionEnabled(): Result<Boolean> = withContext(dispatchers.io) {
        runCatchingExceptions {
            notificationSettings.await().isRoomMentionEnabled()
        }
    }

    override suspend fun setRoomMentionEnabled(enabled: Boolean): Result<Unit> = withContext(dispatchers.io) {
        runCatchingExceptions {
            notificationSettings.await().setRoomMentionEnabled(enabled)
        }
    }

    override suspend fun isCallEnabled(): Result<Boolean> = withContext(dispatchers.io) {
        runCatchingExceptions {
            notificationSettings.await().isCallEnabled()
        }
    }

    override suspend fun setCallEnabled(enabled: Boolean): Result<Unit> = withContext(dispatchers.io) {
        runCatchingExceptions {
            notificationSettings.await().setCallEnabled(enabled)
        }
    }

    override suspend fun isInviteForMeEnabled(): Result<Boolean> = withContext(dispatchers.io) {
        runCatchingExceptions {
            notificationSettings.await().isInviteForMeEnabled()
        }
    }

    override suspend fun setInviteForMeEnabled(enabled: Boolean): Result<Unit> = withContext(dispatchers.io) {
        runCatchingExceptions {
            notificationSettings.await().setInviteForMeEnabled(enabled)
        }
    }

    override suspend fun isReactionNotificationsEnabled(): Result<Boolean> = withContext(dispatchers.io) {
        runCatchingExceptions {
            val synced = ReactionPushRule.isEnabled(notificationSettings.await().getRawPushRules())
            // The rules are read from the synced account data, which lags behind a write until the next sync.
            val written = reactionNotificationsWritten
            if (written == null || written == synced) {
                reactionNotificationsWritten = null
                synced
            } else {
                written
            }
        }
    }

    override suspend fun setReactionNotificationsEnabled(enabled: Boolean): Result<Unit> = withContext(dispatchers.io) {
        runCatchingExceptions {
            applyReactionPushRules(switchOn = enabled)
            reactionNotificationsWritten = enabled
        }
    }

    override suspend fun repairReactionPushRules(): Result<Unit> = withContext(dispatchers.io) {
        runCatchingExceptions {
            val operations = applyReactionPushRules(switchOn = null)
            if (operations.isNotEmpty()) Timber.i("Reaction push rules repaired: $operations")
        }
    }

    // Planned from the account's current rules, read just before, so a write from another device in between isn't undone.
    private fun applyReactionPushRules(switchOn: Boolean?): List<String> {
        val current = pushRulesRequest("GET", "/_matrix/client/v3/pushrules/")
        val operations = ReactionPushRule.plan(current, client.userId(), switchOn)
        operations.forEach { operation ->
            val rule = "/_matrix/client/v3/pushrules/global/override/" + URLEncoder.encode(operation.ruleId, "UTF-8")
            when (operation) {
                is ReactionPushRule.Operation.PutRule -> {
                    val query = operation.after?.let { "?after=" + URLEncoder.encode(it, "UTF-8") }.orEmpty()
                    pushRulesRequest("PUT", rule + query, operation.body)
                }
                is ReactionPushRule.Operation.SetActions -> pushRulesRequest("PUT", "$rule/actions", operation.body)
                is ReactionPushRule.Operation.Enable -> pushRulesRequest("PUT", "$rule/enabled", """{"enabled":true}""")
            }
        }
        return operations.map { "${it::class.simpleName} ${it.ruleId}" }
    }

    // The SDK can't write a related_event_match condition: the client-server API with the session's access token, as for presence.
    private fun pushRulesRequest(method: String, path: String, body: String? = null): String {
        val session = client.session()
        val connection = URL(session.homeserverUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Authorization", "Bearer ${session.accessToken}")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = connection.responseCode
            if (code !in 200..299) error("Push rule request $method ${path.substringBefore('?')} failed with HTTP $code")
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    override suspend fun getRoomsWithUserDefinedRules(): Result<List<RoomId>> = withContext(dispatchers.io) {
        runCatchingExceptions {
                notificationSettings.await().getRoomsWithUserDefinedRules(enabled = true).map(::RoomId)
        }
    }

    override suspend fun canHomeServerPushEncryptedEventsToDevice(): Result<Boolean> = withContext(dispatchers.io) {
        runCatchingExceptions {
                notificationSettings.await().canPushEncryptedEventToDevice()
        }
    }

    override suspend fun getRawPushRules(): Result<String?> = withContext(dispatchers.io) {
        runCatchingExceptions {
            notificationSettings.await().getRawPushRules()
        }
    }
}
