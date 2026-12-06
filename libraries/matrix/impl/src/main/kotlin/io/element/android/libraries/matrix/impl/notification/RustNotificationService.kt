/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2023-2025 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.matrix.impl.notification

import io.element.android.libraries.core.coroutine.CoroutineDispatchers
import io.element.android.libraries.core.extensions.runCatchingExceptions
import io.element.android.libraries.matrix.api.core.EventId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.libraries.matrix.api.exception.ClientException
import io.element.android.libraries.matrix.api.exception.NotificationResolverException
import io.element.android.libraries.matrix.api.exception.isNetworkError
import io.element.android.libraries.matrix.api.notification.GetNotificationDataResult
import io.element.android.libraries.matrix.api.notification.NotificationContent
import io.element.android.libraries.matrix.api.notification.NotificationData
import io.element.android.libraries.matrix.api.notification.NotificationService
import io.element.android.libraries.matrix.impl.exception.mapClientException
import io.element.android.libraries.matrix.impl.room.join.map
import io.element.android.services.toolbox.api.systemclock.SystemClock
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.matrix.rustcomponents.sdk.BatchNotificationResult
import org.matrix.rustcomponents.sdk.NotificationClient
import org.matrix.rustcomponents.sdk.NotificationItemsRequest
import org.matrix.rustcomponents.sdk.NotificationStatus
import org.matrix.rustcomponents.sdk.use
import timber.log.Timber
import uniffi.matrix_sdk_base.EncryptionState
import kotlin.time.Duration.Companion.seconds

// 2ecure: how long a reaction waits for the message it reacts to, so it doesn't hold up the other notifications.
private val REACTED_EVENT_TIMEOUT = 10.seconds

class RustNotificationService(
    private val sessionId: SessionId,
    private val notificationClient: NotificationClient,
    private val dispatchers: CoroutineDispatchers,
    private val clock: SystemClock,
) : NotificationService {
    private val notificationMapper: NotificationMapper = NotificationMapper(clock)
    private val timelineEventMapper = TimelineEventToNotificationContentMapper()

    override suspend fun getNotifications(
        ids: Map<RoomId, List<EventId>>
    ): GetNotificationDataResult = withContext(dispatchers.io) {
        runCatchingExceptions {
            val requests = ids.map { (roomId, eventIds) ->
                NotificationItemsRequest(
                    roomId = roomId.value,
                    eventIds = eventIds.map { it.value }
                )
            }
            val items = notificationClient.getNotifications(requests)
            // 2ecure: events the SDK filtered out, looked at after the others so they don't hold them up.
            val filteredOut = mutableListOf<Pair<RoomId, EventId>>()
            val results = buildMap<EventId, Result<NotificationData>> {
                val eventIds = requests.flatMap { it.eventIds }.distinct()
                for (rawEventId in eventIds) {
                    val roomId = RoomId(requests.find { it.eventIds.contains(rawEventId) }?.roomId!!)
                    val eventId = EventId(rawEventId)
                    items[rawEventId].use { result ->
                        when (result) {
                            is BatchNotificationResult.Ok -> {
                                when (val status = result.status) {
                                    is NotificationStatus.Event -> {
                                        val result = notificationMapper.map(sessionId, eventId, roomId, status.item)
                                            .fold(onSuccess = { it.withReactedEvent(roomId) }, onFailure = { Result.failure(it) })
                                        result.onFailure { Timber.e(it, "Could not map notification event $eventId") }
                                        put(eventId, result)
                                    }
                                    is NotificationStatus.EventNotFound -> {
                                        Timber.e("Could not retrieve event for notification with $eventId - event not found")
                                        put(eventId, Result.failure(NotificationResolverException.EventNotFound))
                                    }
                                    is NotificationStatus.EventFilteredOut -> {
                                        Timber.d("Could not retrieve event for notification with $eventId - event filtered out")
                                        put(eventId, Result.failure(NotificationResolverException.EventFilteredOut))
                                        filteredOut += roomId to eventId
                                    }
                                    NotificationStatus.EventRedacted -> {
                                        Timber.d("Could not retrieve event for notification with $eventId - event redacted")
                                        put(eventId, Result.failure(NotificationResolverException.EventRedacted))
                                    }
                                }
                            }
                            is BatchNotificationResult.Error -> {
                                Timber.e("Error while retrieving notification with $rawEventId - ${result.message}")
                                put(
                                    eventId,
                                    Result.failure(NotificationResolverException.UnknownError(result.message))
                                )
                            }
                            null -> {
                                Timber.e("The notification data for $rawEventId was not in the retrieved results. This is unexpected.")
                                put(
                                    eventId,
                                    Result.failure(NotificationResolverException.UnknownError("Notification data not found"))
                                )
                            }
                        }
                    }
                }
            }
            val reactions = coroutineScope {
                filteredOut.map { (roomId, eventId) -> async { eventId to filteredOutReaction(roomId, eventId) } }.awaitAll()
            }
            results + reactions.mapNotNull { (eventId, reaction) -> reaction?.let { eventId to it } }
        }
    }

    /**
     * 2ecure: the server pushes a reaction only to the author of the message reacted to, when they turned on the switch
     * (push rule `com.2ecure.reactions` with MSC3664 `related_event_match`, docs/reaction-notifications.md). The SDK
     * can't evaluate that rule and filters the reaction out, so it's loaded here and shown if it is a reaction; the
     * resolver then checks whose message it was. Its key isn't available on this path (no raw event).
     */
    private suspend fun filteredOutReaction(roomId: RoomId, eventId: EventId): Result<NotificationData>? {
        // withTimeout's TimeoutCancellationException is a CancellationException, which runCatchingExceptions rethrows.
        val loaded = try {
            runCatchingExceptions { withTimeout(REACTED_EVENT_TIMEOUT) { loadFilteredOutReaction(roomId, eventId) } }
        } catch (e: TimeoutCancellationException) {
            Result.failure(e)
        }
        loaded.exceptionOrNull()?.let { error ->
            // A reaction that couldn't be loaded for now is tried again later, like any push that failed on the network.
            val retry = when (error) {
                is TimeoutCancellationException -> ClientException.Generic("error sending request for url (timed out loading $eventId)", null)
                else -> error.mapClientException().takeIf { it.isNetworkError() }
            }
            Timber.w(error, "Could not load the filtered out event $eventId")
            return retry?.let { Result.failure(it) }
        }
        val data = loaded.getOrNull() ?: return null
        return data.withReactedEvent(roomId)
    }

    /** The filtered-out event as notification data if it is a reaction, null otherwise. */
    private suspend fun loadFilteredOutReaction(roomId: RoomId, eventId: EventId): NotificationData? {
        return notificationClient.getRoom(roomId.value)?.use { room ->
            val event = room.loadOrFetchEvent(eventId.value)
            val senderId = runCatchingExceptions { UserId(event.senderId()) }.getOrNull()
            val timestamp = runCatchingExceptions { event.timestamp().toLong() }.getOrNull()
            // The mapper closes the event.
            val content = timelineEventMapper.map(event).getOrNull()
            if (senderId == null || content !is NotificationContent.MessageLike.ReactionContent) return@use null
            val info = room.roomInfo()
            val sender = runCatchingExceptions { room.member(senderId.value) }.getOrNull()
            NotificationData(
                sessionId = sessionId,
                eventId = eventId,
                threadId = null,
                roomId = roomId,
                senderAvatarUrl = sender?.avatarUrl,
                senderDisplayName = sender?.displayName,
                senderIsNameAmbiguous = sender?.isNameAmbiguous ?: false,
                roomAvatarUrl = info.avatarUrl ?: sender?.avatarUrl.takeIf { info.isDm },
                roomDisplayName = info.displayName,
                isDirect = info.isDirect,
                isDm = info.isDm,
                isSpace = info.isSpace,
                isEncrypted = info.encryptionState == EncryptionState.ENCRYPTED,
                isNoisy = false,
                timestamp = timestamp ?: clock.epochMillis(),
                content = content,
                hasMention = false,
                roomJoinRule = info.joinRule?.map(),
            )
        }
    }

    /**
     * 2ecure: a reaction only gets through the push rules when the account turned on notifications for reactions to its
     * own messages. Whether to show it, and what to show, depends on the message reacted to: who sent it and what it
     * said. Loaded from the event cache, or else from the server, for at most [REACTED_EVENT_TIMEOUT]; a network error or
     * a timeout fails the item, so the push is tried again later; without the message the reaction isn't shown.
     */
    private suspend fun NotificationData.withReactedEvent(roomId: RoomId): Result<NotificationData> {
        val reaction = content as? NotificationContent.MessageLike.ReactionContent ?: return Result.success(this)
        // Own reactions are never shown: nothing to load.
        if (reaction.senderId == null || reaction.senderId == sessionId) return Result.success(this)
        // withTimeout's TimeoutCancellationException is a CancellationException, which runCatchingExceptions rethrows.
        val reactedEvent = try {
            runCatchingExceptions {
                withTimeout(REACTED_EVENT_TIMEOUT) {
                    notificationClient.getRoom(roomId.value)?.use { room ->
                        val event = room.loadOrFetchEvent(reaction.relatedEventId)
                        val senderId = runCatchingExceptions { UserId(event.senderId()) }
                        // The mapper closes the event.
                        val content = timelineEventMapper.map(event).getOrNull()
                        senderId.getOrThrow() to content
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            Result.failure(e)
        }
        reactedEvent.exceptionOrNull()?.let { error ->
            val clientException = if (error is TimeoutCancellationException) {
                ClientException.Generic("error sending request for url (timed out loading the event reacted to by $eventId)", null)
            } else {
                error.mapClientException()
            }
            if (clientException.isNetworkError()) {
                Timber.w("Network error while loading the event reacted to by $eventId, trying again later")
                return Result.failure(clientException)
            }
            Timber.w(error, "Could not load the event reacted to by $eventId")
        }
        val (relatedEventSenderId, relatedEventContent) = reactedEvent.getOrNull() ?: return Result.success(this)
        return Result.success(
            copy(content = reaction.copy(relatedEventSenderId = relatedEventSenderId, relatedEventContent = relatedEventContent))
        )
    }

    fun close() {
        notificationClient.close()
    }
}
