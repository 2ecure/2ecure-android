/*
 * Copyright (c) 2026 2ecure.
 *
 * SPDX-License-Identifier: AGPL-3.0-only.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.matrix.impl.notificationsettings

import com.google.common.truth.Truth.assertThat
import io.element.android.libraries.matrix.impl.notificationsettings.ReactionPushRule.Operation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

class ReactionPushRuleTest {
    private val me = "@alice:server.org"
    private val mute = "!muted:server.org"
    private val rule = ReactionPushRule.RULE_ID
    private val others = ReactionPushRule.OTHERS_RULE_ID

    @Test
    fun `the switch's rule matches reactions to the account's messages, with sound when on`() {
        val on = Json.parseToJsonElement(ReactionPushRule.ruleBody(me, enabled = true)).jsonObject
        val condition = on["conditions"]!!.jsonArray.single().jsonObject
        assertThat(condition["kind"]!!.jsonPrimitive.content).isEqualTo("im.nheko.msc3664.related_event_match")
        assertThat(condition["rel_type"]!!.jsonPrimitive.content).isEqualTo("m.annotation")
        assertThat(condition["key"]!!.jsonPrimitive.content).isEqualTo("sender")
        assertThat(condition["pattern"]!!.jsonPrimitive.content).isEqualTo(me)
        assertThat(on["actions"].toString()).isEqualTo("""["notify",{"set_tweak":"sound","value":"default"}]""")
        assertThat(ReactionPushRule.actionsBody(enabled = false)).isEqualTo("""{"actions":[]}""")
    }

    @Test
    fun `the rule for other reactions silences every reaction, also encrypted ones`() {
        assertThat(ReactionPushRule.othersRuleBody()).isEqualTo(
            """{"conditions":[{"kind":"event_property_is","key":"content.m\\.relates_to.rel_type","value":"m.annotation"}],"actions":[]}"""
        )
    }

    @Test
    fun `on only when the switch's rule exists, is enabled and notifies`() {
        assertThat(ReactionPushRule.isEnabled(null)).isFalse()
        assertThat(ReactionPushRule.isEnabled("not json")).isFalse()
        assertThat(ReactionPushRule.isEnabled(pushRules())).isFalse()
        assertThat(ReactionPushRule.isEnabled(pushRules(switchRule(on = true), othersRule()))).isTrue()
        assertThat(ReactionPushRule.isEnabled(pushRules(switchRule(on = false), othersRule()))).isFalse()
        assertThat(ReactionPushRule.isEnabled(pushRules(switchRule(on = true, enabled = false), othersRule()))).isFalse()
        // The first version's rule (type == m.reaction) still counts until it is repaired.
        assertThat(ReactionPushRule.isEnabled(pushRules(oldRule()))).isTrue()
    }

    @Test
    fun `repair - an account that never used the switch gets only the others rule, after its own rules`() {
        assertThat(ReactionPushRule.plan(pushRules(), me, switchOn = null))
            .containsExactly(Operation.PutRule(others, ReactionPushRule.othersRuleBody(), after = null))
        assertThat(ReactionPushRule.plan(pushRules(muteRule()), me, switchOn = null))
            .containsExactly(Operation.PutRule(others, ReactionPushRule.othersRuleBody(), after = mute))
    }

    @Test
    fun `repair - nothing when the rules are in shape`() {
        assertThat(ReactionPushRule.plan(pushRules(muteRule(), othersRule()), me, switchOn = null)).isEmpty()
        assertThat(ReactionPushRule.plan(pushRules(muteRule(), switchRule(on = true), othersRule()), me, switchOn = null)).isEmpty()
        assertThat(ReactionPushRule.plan(pushRules(switchRule(on = false), othersRule()), me, switchOn = null)).isEmpty()
        assertThat(ReactionPushRule.plan("not json", me, switchOn = null)).isEmpty()
    }

    @Test
    fun `repair - the first version's rule is rewritten after the mute rules, keeping on, then the others rule after it`() {
        assertThat(ReactionPushRule.plan(pushRules(oldRule(), muteRule()), me, switchOn = null)).containsExactly(
            Operation.PutRule(rule, ReactionPushRule.ruleBody(me, enabled = true), after = mute),
            Operation.PutRule(others, ReactionPushRule.othersRuleBody(), after = rule),
        ).inOrder()
    }

    @Test
    fun `repair - a pair in the wrong order or a broken or disabled others rule is put right`() {
        assertThat(ReactionPushRule.plan(pushRules(othersRule(), switchRule(on = true)), me, switchOn = null)).containsExactly(
            Operation.PutRule(rule, ReactionPushRule.ruleBody(me, enabled = true), after = null),
            Operation.PutRule(others, ReactionPushRule.othersRuleBody(), after = rule),
        ).inOrder()
        assertThat(ReactionPushRule.plan(pushRules(switchRule(on = true), othersRule(actions = """["notify"]""")), me, switchOn = null))
            .containsExactly(Operation.PutRule(others, ReactionPushRule.othersRuleBody(), after = rule))
        assertThat(ReactionPushRule.plan(pushRules(switchRule(on = true), othersRule(enabled = false)), me, switchOn = null))
            .containsExactly(Operation.Enable(others))
    }

    @Test
    fun `the switch on a fresh account writes its rule first, then the others rule right after it`() {
        assertThat(ReactionPushRule.plan(pushRules(muteRule()), me, switchOn = true)).containsExactly(
            Operation.PutRule(rule, ReactionPushRule.ruleBody(me, enabled = true), after = mute),
            Operation.PutRule(others, ReactionPushRule.othersRuleBody(), after = rule),
        ).inOrder()
    }

    @Test
    fun `the switch on rules in shape only changes the actions, so nothing moves`() {
        assertThat(ReactionPushRule.plan(pushRules(muteRule(), switchRule(on = true), othersRule()), me, switchOn = false))
            .containsExactly(Operation.SetActions(rule, ReactionPushRule.actionsBody(enabled = false)))
        assertThat(ReactionPushRule.plan(pushRules(muteRule(), switchRule(on = false), othersRule()), me, switchOn = true))
            .containsExactly(Operation.SetActions(rule, ReactionPushRule.actionsBody(enabled = true)))
        assertThat(ReactionPushRule.plan(pushRules(muteRule(), switchRule(on = true), othersRule()), me, switchOn = true)).isEmpty()
    }

    @Test
    fun `turning the switch on enables a disabled rule`() {
        assertThat(ReactionPushRule.plan(pushRules(switchRule(on = false, enabled = false), othersRule()), me, switchOn = true)).containsExactly(
            Operation.SetActions(rule, ReactionPushRule.actionsBody(enabled = true)),
            Operation.Enable(rule),
        ).inOrder()
    }

    private fun userRule(ruleId: String, body: String, enabled: Boolean = true): String {
        return """{"rule_id": "$ruleId", "default": false, "enabled": $enabled, ${body.removePrefix("{").removeSuffix("}")}}"""
    }

    private fun switchRule(on: Boolean, enabled: Boolean = true) = userRule(rule, ReactionPushRule.ruleBody(me, on), enabled)

    private fun othersRule(enabled: Boolean = true, actions: String = "[]"): String {
        val body = ReactionPushRule.othersRuleBody().replace(""""actions":[]""", """"actions":$actions""")
        return userRule(others, body, enabled)
    }

    private fun muteRule() = userRule(mute, """{"conditions": [{"kind": "event_match", "key": "room_id", "pattern": "$mute"}], "actions": []}""")

    private fun oldRule() = userRule(rule, """{"conditions": [{"kind": "event_match", "key": "type", "pattern": "m.reaction"}], "actions": ["notify"]}""")

    private fun pushRules(vararg userRules: String): String {
        val master = """{"rule_id": ".m.rule.master", "default": true, "enabled": false, "actions": [], "conditions": []}"""
        val reaction = """{"rule_id": ".m.rule.reaction", "default": true, "enabled": true, "actions": [],
            "conditions": [{"kind": "event_match", "key": "type", "pattern": "m.reaction"}]}"""
        val overrides = (listOf(master) + userRules + reaction).joinToString(", ")
        return """{"global": {"content": [], "underride": [], "room": [], "sender": [], "override": [$overrides]}}"""
    }
}
