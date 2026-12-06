/*
 * Copyright (c) 2026 2ecure.
 *
 * SPDX-License-Identifier: AGPL-3.0-only.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.matrix.impl.notificationsettings

import io.element.android.libraries.core.extensions.runCatchingExceptions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * 2ecure: the account's push rules for reactions (docs/reaction-notifications.md).
 *
 * In encrypted rooms the server sees `m.room.encrypted` and would push every reaction to every member, and an iPhone
 * without Apple's filtering entitlement can't drop a push silently. So the server decides, with two override rules
 * that come before Matrix's server default rules:
 * - [RULE_ID], the switch: a reaction to a message the account sent notifies, with `related_event_match` (MSC3664,
 *   Synapse `experimental_features.msc3664_enabled`), which the server can evaluate on encrypted events because the
 *   relation and the related event's sender are cleartext. Off is the same rule without actions.
 * - [OTHERS_RULE_ID], always present: every other reaction (`m.relates_to.rel_type == m.annotation`, also cleartext)
 *   never notifies.
 *
 * The pair sits at the end of the account's own override rules, right after each other: a room's mute rule (a newer
 * one goes to the top by itself) keeps silencing reactions there. The Rust SDK applies the rules again after
 * decrypting but doesn't know `related_event_match`, so on the phone a reaction never notifies and never counts as
 * unread; the app shows the pushed ones itself (RustNotificationService). The SDK can't write a `related_event_match`
 * condition, so the rules are written with the client-server API, planned from the account's current rules.
 */
internal object ReactionPushRule {
    const val RULE_ID = "com.2ecure.reactions"
    const val OTHERS_RULE_ID = "com.2ecure.reactions.others"

    private const val RELATED_EVENT_MATCH = "im.nheko.msc3664.related_event_match"

    /** One request on `/pushrules/global/override/{ruleId}`. */
    sealed interface Operation {
        val ruleId: String

        /** The whole rule (`PUT …/{ruleId}?after=…`), placed right after [after], or at the top without it. */
        data class PutRule(override val ruleId: String, val body: String, val after: String?) : Operation

        /** Only the actions (`PUT …/{ruleId}/actions`): the rule keeps its place. */
        data class SetActions(override val ruleId: String, val body: String) : Operation

        /** `PUT …/{ruleId}/enabled`: a rule written in full keeps an earlier `enabled: false`. */
        data class Enable(override val ruleId: String) : Operation
    }

    /**
     * The requests that bring the account's rules into shape, in order. The switch's rule goes first and the others rule
     * right after it, so a failed second request leaves the switch working rather than silencing every reaction.
     *
     * @param rawPushRules the account's current push rules (`GET /pushrules/`).
     * @param switchOn the switch's new state, or null to keep the current one (a repair: an account that never used
     *   the switch gets only the others rule).
     */
    fun plan(rawPushRules: String, userId: String, switchOn: Boolean?): List<Operation> {
        val overrides = overrideRules(rawPushRules) ?: return emptyList()
        val own = overrides.filter { it.isUserDefined() }
        val anchor = own.lastOrNull { it.ruleId() != RULE_ID && it.ruleId() != OTHERS_RULE_ID }?.ruleId()
        val rule = own.firstOrNull { it.ruleId() == RULE_ID }
        val others = own.firstOrNull { it.ruleId() == OTHERS_RULE_ID }
        val ownIds = own.map { it.ruleId() }
        val operations = mutableListOf<Operation>()

        val keepsRule = switchOn != null || rule != null
        if (keepsRule) {
            val on = switchOn ?: (rule!!.isEnabled() && rule.notifies())
            val inPlace = rule != null && ownIds.indexOf(RULE_ID) == (anchor?.let { ownIds.indexOf(it) + 1 } ?: 0)
            if (rule == null || !inPlace || !rule.matchesReactionsTo(userId)) {
                operations += Operation.PutRule(RULE_ID, ruleBody(userId, on), after = anchor)
            } else if (rule.notifies() != on) {
                operations += Operation.SetActions(RULE_ID, actionsBody(on))
            }
            if (rule != null && !rule.isEnabled()) operations += Operation.Enable(RULE_ID)
        }

        val othersAfter = if (keepsRule) RULE_ID else anchor
        val othersInPlace = others != null && ownIds.indexOf(OTHERS_RULE_ID) == (othersAfter?.let { ownIds.indexOf(it) + 1 } ?: 0)
        val rulePlanned = operations.any { it is Operation.PutRule && it.ruleId == RULE_ID }
        if (others == null || !others.isOthersRule() || !othersInPlace || rulePlanned) {
            operations += Operation.PutRule(OTHERS_RULE_ID, othersRuleBody(), after = othersAfter)
        }
        if (others != null && !others.isEnabled()) operations += Operation.Enable(OTHERS_RULE_ID)
        return operations
    }

    /** Whether the push rules (JSON) have the switch on. */
    fun isEnabled(rawPushRules: String?): Boolean {
        if (rawPushRules == null) return false
        val rule = overrideRules(rawPushRules)?.firstOrNull { it.ruleId() == RULE_ID } ?: return false
        return rule.isEnabled() && rule.notifies()
    }

    internal fun ruleBody(userId: String, enabled: Boolean): String = buildJsonObject {
        put("conditions", buildJsonArray {
            add(buildJsonObject {
                put("kind", RELATED_EVENT_MATCH)
                put("rel_type", "m.annotation")
                put("key", "sender")
                put("pattern", userId)
            })
        })
        put("actions", actions(enabled))
    }.toString()

    internal fun actionsBody(enabled: Boolean): String = buildJsonObject { put("actions", actions(enabled)) }.toString()

    internal fun othersRuleBody(): String = buildJsonObject {
        put("conditions", othersConditions())
        put("actions", JsonArray(emptyList()))
    }.toString()

    private fun actions(enabled: Boolean): JsonArray = buildJsonArray {
        if (enabled) {
            add(JsonPrimitive("notify"))
            add(buildJsonObject {
                put("set_tweak", "sound")
                put("value", "default")
            })
        }
    }

    private fun othersConditions(): JsonArray = buildJsonArray {
        add(buildJsonObject {
            put("kind", "event_property_is")
            put("key", "content.m\\.relates_to.rel_type")
            put("value", "m.annotation")
        })
    }

    private fun overrideRules(rawPushRules: String): List<JsonObject>? = runCatchingExceptions {
        val root = Json.parseToJsonElement(rawPushRules).jsonObject
        val ruleset = root["global"]?.jsonObject ?: root
        ruleset["override"]?.jsonArray?.map { it.jsonObject }.orEmpty()
    }.getOrNull()

    private fun JsonObject.ruleId(): String? = (this["rule_id"] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.isUserDefined(): Boolean = (this["default"] as? JsonPrimitive)?.booleanOrNull != true

    private fun JsonObject.isEnabled(): Boolean = (this["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true

    private fun JsonObject.notifies(): Boolean = runCatchingExceptions {
        this["actions"]?.jsonArray?.any { it is JsonPrimitive && it.isString && it.content == "notify" } ?: false
    }.getOrDefault(false)

    // Field by field: the server may add fields of its own when it returns a rule.
    private fun JsonObject.matchesReactionsTo(userId: String): Boolean = singleCondition()?.let {
        it.string("kind") == RELATED_EVENT_MATCH && it.string("rel_type") == "m.annotation" &&
            it.string("key") == "sender" && it.string("pattern") == userId
    } ?: false

    private fun JsonObject.isOthersRule(): Boolean {
        val condition = singleCondition() ?: return false
        return condition.string("kind") == "event_property_is" && condition.string("key") == "content.m\\.relates_to.rel_type" &&
            condition.string("value") == "m.annotation" && (this["actions"] as? JsonArray)?.isEmpty() == true
    }

    private fun JsonObject.singleCondition(): JsonObject? = (this["conditions"] as? JsonArray)?.singleOrNull() as? JsonObject

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
