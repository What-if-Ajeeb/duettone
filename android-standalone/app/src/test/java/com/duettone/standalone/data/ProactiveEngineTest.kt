package com.duettone.standalone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

class ProactiveEngineTest {

    private val zone: ZoneId = ZoneOffset.UTC

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(year, month, day, hour, minute)
            .toInstant(ZoneOffset.UTC)
            .toEpochMilli()

    private fun gateInput(
        nowMs: Long,
        triggerKey: String = ProactiveManager.TRIGGER_HEARTBEAT,
        enabled: Boolean = true,
        force: Boolean = false,
        dedupeKey: String? = null,
        stateHash: String? = null,
        quietHoursEnabled: Boolean = false,
    ) = GateInput(
        triggerKey = triggerKey,
        enabled = enabled,
        force = force,
        dedupeKey = dedupeKey,
        stateHash = stateHash,
        quietHoursEnabled = quietHoursEnabled,
        quietStartHour = 23,
        quietEndHour = 7,
        nowMs = nowMs,
        zoneId = zone,
    )

    private fun jsonDecision(
        action: String = "NO_OP",
        confidence: String = "0.1",
        reason: String = "nothing to report",
        message: String = "",
        dedupeKey: String = "",
        proposedActions: String = "[]",
    ): String = """
        {"action":"$action","confidence":$confidence,"reason":"$reason","message":"$message","dedupe_key":"$dedupeKey","proposed_actions":$proposedActions}
    """.trimIndent()

    @Test
    fun quietHoursWrapMidnightAndHonorEnabledFlag() {
        assertTrue(ProactiveEngine.isQuietHours(at(2026, 12, 27, 23, 30), zone, true, 23, 7))
        assertTrue(ProactiveEngine.isQuietHours(at(2026, 12, 28, 6, 59), zone, true, 23, 7))
        assertFalse(ProactiveEngine.isQuietHours(at(2026, 12, 28, 7, 0), zone, true, 23, 7))
        assertFalse(ProactiveEngine.isQuietHours(at(2026, 12, 27, 22, 59), zone, true, 23, 7))
        assertFalse(ProactiveEngine.isQuietHours(at(2026, 12, 28, 2, 0), zone, false, 23, 7))
    }

    @Test
    fun gateBlocksDisabledAndHonorsForce() {
        val now = at(2026, 12, 27, 10)
        val state = ProactiveState()
        val disabled = ProactiveEngine.evaluateGate(
            state,
            gateInput(now = now, enabled = false),
        )
        assertTrue(disabled is GateResult.Suppress)
        assertEquals(
            SuppressReason.DISABLED,
            (disabled as GateResult.Suppress).reason,
        )
        assertTrue(
            ProactiveEngine.evaluateGate(state, gateInput(now = now, enabled = false, force = true))
                is GateResult.Allow,
        )
    }

    @Test
    fun gateBlocksMutedAndSnoozedTriggers() {
        val now = at(2026, 12, 27, 10)
        val muted = ProactiveState(mutedTriggers = setOf(ProactiveManager.TRIGGER_HEARTBEAT))
        val mutedResult = ProactiveEngine.evaluateGate(muted, gateInput(now = now))
        assertEquals(
            SuppressReason.MUTED_TRIGGER,
            (mutedResult as GateResult.Suppress).reason,
        )

        val snoozed = ProactiveState(
            snoozedUntilMs = mapOf(ProactiveManager.TRIGGER_HEARTBEAT to now + 60_000L),
        )
        val snoozedResult = ProactiveEngine.evaluateGate(snoozed, gateInput(now = now))
        assertEquals(
            SuppressReason.SNOOZED,
            (snoozedResult as GateResult.Suppress).reason,
        )
        assertTrue(ProactiveEngine.evaluateGate(snoozed, gateInput(now = now + 61_000L)) is GateResult.Allow)
    }

    @Test
    fun gateBlocksQuietDedupeAndUnchangedState() {
        val quietNow = at(2026, 12, 27, 23, 30)
        val quietResult = ProactiveEngine.evaluateGate(
            ProactiveState(),
            gateInput(now = quietNow, quietHoursEnabled = true),
        )
        assertEquals(SuppressReason.QUIET_HOURS, (quietResult as GateResult.Suppress).reason)

        val now = at(2026, 12, 27, 10)
        val deduped = ProactiveState(
            dedupe = mapOf("task:1" to ProactiveDedupeEntry(expiresAtMs = now + 60_000L)),
        )
        val dedupeResult = ProactiveEngine.evaluateGate(
            deduped,
            gateInput(now = now, dedupeKey = "task:1"),
        )
        assertEquals(SuppressReason.DEDUPE_TTL, (dedupeResult as GateResult.Suppress).reason)
        assertTrue(
            ProactiveEngine.evaluateGate(
                deduped,
                gateInput(now = now + 61_000L, dedupeKey = "task:1"),
            ) is GateResult.Allow,
        )

        val unchanged = ProactiveState(lastStateHash = "hash-a")
        val unchangedResult = ProactiveEngine.evaluateGate(
            unchanged,
            gateInput(now = now, stateHash = "hash-a"),
        )
        assertEquals(SuppressReason.UNCHANGED_STATE, (unchangedResult as GateResult.Suppress).reason)
        assertTrue(
            ProactiveEngine.evaluateGate(
                unchanged,
                gateInput(now = now, stateHash = "hash-b"),
            ) is GateResult.Allow,
        )
    }

    @Test
    fun gateCooldownExpiresAndDailyBudgetRollsOverAtLocalMidnight() {
        val now = at(2026, 12, 27, 23, 50)
        val cooling = ProactiveState(
            lastNotifiedAtMs = now - 10 * 60_000L,
            cooldownMinutes = 45,
        )
        val cooldownResult = ProactiveEngine.evaluateGate(cooling, gateInput(now = now))
        assertEquals(SuppressReason.COOLDOWN, (cooldownResult as GateResult.Suppress).reason)
        assertTrue(
            ProactiveEngine.evaluateGate(
                cooling,
                gateInput(now = now + 36 * 60_000L),
            ) is GateResult.Allow,
        )

        val budgeted = ProactiveState(
            dailyDate = ProactiveEngine.localDateKey(now, zone),
            dailyInterrupts = 4,
            maxInterruptsPerDay = 4,
        )
        val budgetResult = ProactiveEngine.evaluateGate(budgeted, gateInput(now = now))
        assertEquals(SuppressReason.DAILY_BUDGET, (budgetResult as GateResult.Suppress).reason)
        val nextDay = at(2026, 12, 28, 0, 1)
        assertTrue(ProactiveEngine.evaluateGate(budgeted, gateInput(now = nextDay)) is GateResult.Allow)
    }

    @Test
    fun parserAcceptsAllFourActionsAndFencedJson() {
        val noOp = ProactiveEngine.parseDecision(jsonDecision(action = "NO_OP"))
        assertFalse(noOp.isFallback)
        assertEquals(ProactiveAction.NO_OP, noOp.decision.action)

        val digest = ProactiveEngine.parseDecision(
            jsonDecision(action = "QUEUE_DIGEST", reason = "useful later", message = "digest item", dedupeKey = "digest:1"),
        )
        assertFalse(digest.isFallback)
        assertEquals(ProactiveAction.QUEUE_DIGEST, digest.decision.action)

        val fenced = ProactiveEngine.parseDecision(
            "```json\n" + jsonDecision(
                action = "INTERRUPT",
                confidence = "0.9",
                reason = "urgent item",
                message = "Please check the deadline",
                dedupeKey = "deadline:1",
            ) + "\n```",
        )
        assertFalse(fenced.isFallback)
        assertEquals(ProactiveAction.INTERRUPT, fenced.decision.action)
        assertEquals("deadline:1", fenced.decision.dedupeKey)

        val tool = ProactiveEngine.parseDecision(
            jsonDecision(
                action = "EXECUTE_SAFE_TOOL",
                confidence = "0.8",
                reason = "need task list",
                proposedActions = """[{"tool":"get_tasks","summary":"Read scheduled tasks"}]""",
            ),
        )
        assertFalse(tool.isFallback)
        assertEquals(ProactiveAction.EXECUTE_SAFE_TOOL, tool.decision.action)
        assertEquals(1, tool.decision.proposedActions.size)
        assertEquals("get_tasks", tool.decision.proposedActions.first().tool)
    }

    @Test
    fun parserFallsBackSafelyAndNeverLeaksRawResponseInFailureReason() {
        val syntax = ProactiveEngine.parseDecision("{not json secret@example.com")
        assertEquals(DecisionFailureKind.JSON_PARSE, syntax.failureKind)
        assertEquals(ProactiveAction.NO_OP, syntax.decision.action)
        assertEquals("parse:json_syntax", syntax.failureReason)
        assertFalse(syntax.failureReason!!.contains("secret"))
        assertFalse(syntax.failureReason!!.contains("@"))

        val unknownField = ProactiveEngine.parseDecision(
            """{"action":"NO_OP","confidence":0.2,"reason":"ok","message":"","dedupe_key":"","proposed_actions":[],"secret":"secret@example.com"}""",
        )
        assertEquals(DecisionFailureKind.SCHEMA, unknownField.failureKind)
        assertEquals(ProactiveAction.NO_OP, unknownField.decision.action)
        assertEquals("schema:unknown_field", unknownField.failureReason)
        assertFalse(unknownField.failureReason!!.contains("secret"))

        val badConfidence = ProactiveEngine.parseDecision(jsonDecision(confidence = "1.7"))
        assertEquals(DecisionFailureKind.SCHEMA, badConfidence.failureKind)
        assertEquals(ProactiveAction.NO_OP, badConfidence.decision.action)

        val hugeMessage = ProactiveEngine.parseDecision(
            jsonDecision(action = "INTERRUPT", confidence = "0.9", message = "x".repeat(501), dedupeKey = "k"),
        )
        assertEquals(DecisionFailureKind.SCHEMA, hugeMessage.failureKind)

        val disallowedTool = ProactiveEngine.parseDecision(
            jsonDecision(
                action = "EXECUTE_SAFE_TOOL",
                confidence = "0.8",
                proposedActions = """[{"tool":"shell_exec","summary":"Run command"}]""",
            ),
        )
        assertEquals(DecisionFailureKind.SCHEMA, disallowedTool.failureKind)
        assertEquals("schema:tool_not_allowed", disallowedTool.failureReason)
    }

    @Test
    fun parseFailuresIncrementSeparateMetricsAndSafeFallbackNoOp() {
        val now = at(2026, 12, 27, 10)
        val state = ProactiveState()
        val afterSyntax = ProactiveEngine.recordParseFailure(
            state,
            DecisionFailureKind.JSON_PARSE,
            "parse:json_syntax",
            now,
        )
        assertEquals(1, afterSyntax.metrics.parseFailures)
        assertEquals(0, afterSyntax.metrics.schemaFailures)
        assertEquals(1, afterSyntax.metrics.noOps)
        assertEquals("parse:json_syntax", afterSyntax.metrics.lastFailureReason)

        val afterSchema = ProactiveEngine.recordParseFailure(
            afterSyntax,
            DecisionFailureKind.SCHEMA,
            "schema:tool_not_allowed",
            now + 1,
        )
        assertEquals(1, afterSchema.metrics.parseFailures)
        assertEquals(1, afterSchema.metrics.schemaFailures)
        assertEquals(2, afterSchema.metrics.noOps)
        assertEquals("schema:tool_not_allowed", afterSchema.metrics.lastFailureReason)
    }

    @Test
    fun nonInterruptDecisionsTrackMetricsWithoutExecutingTools() {
        val now = at(2026, 12, 27, 10)
        val state = ProactiveState()
        val noOp = ProactiveDecision(ProactiveAction.NO_OP, 0.1, "none", "", "")
        val afterNoOp = ProactiveEngine.applyNonInterruptDecision(state, noOp, now)
        assertEquals(1, afterNoOp.metrics.noOps)

        val digest = ProactiveDecision(ProactiveAction.QUEUE_DIGEST, 0.5, "later", "item", "digest:1")
        val afterDigest = ProactiveEngine.applyNonInterruptDecision(afterNoOp, digest, now)
        assertEquals(1, afterDigest.metrics.digestQueued)

        val tool = ProactiveDecision(
            ProactiveAction.EXECUTE_SAFE_TOOL,
            0.8,
            "read",
            "",
            "",
            listOf(ProposedAction("read_file", "Read file")),
        )
        val afterTool = ProactiveEngine.applyNonInterruptDecision(afterDigest, tool, now)
        assertEquals(1, afterTool.metrics.safeToolProposals)
        assertEquals(1, afterTool.metrics.noOps)
    }

    @Test
    fun interruptGateDedupesWithinTtlAndCountsShownAndDailyBudget() {
        val now = at(2026, 12, 27, 10)
        val decision = ProactiveDecision(
            action = ProactiveAction.INTERRUPT,
            confidence = 0.9,
            reason = "urgent",
            message = "Check the urgent item",
            dedupeKey = "task:1",
        )
        val initial = ProactiveState(
            dailyDate = "2026-12-27",
            dailyInterrupts = 0,
            maxInterruptsPerDay = 2,
            cooldownMinutes = 45,
            dedupeTtlMinutes = 60,
        )
        val firstGate = ProactiveEngine.evaluateInterrupt(initial, decision, "heartbeat", now, zone)
        assertTrue(firstGate is InterruptGateResult.Show)

        val shown = ProactiveEngine.recordInterruptShown(initial, "task:1", now, zone)
        assertEquals(1, shown.metrics.shown)
        assertEquals(1, shown.dailyInterrupts)
        assertEquals(now, shown.lastNotifiedAtMs)
        assertTrue(shown.dedupe.containsKey("task:1"))

        val duplicate = ProactiveEngine.evaluateInterrupt(
            shown,
            decision,
            "heartbeat",
            now + 60_000L,
            zone,
        )
        assertEquals(SuppressReason.DEDUPE_TTL, (duplicate as InterruptGateResult.Suppress).reason)

        val afterTtl = ProactiveEngine.evaluateInterrupt(
            shown,
            decision,
            "heartbeat",
            now + 61 * 60_000L,
            zone,
        )
        assertTrue(afterTtl is InterruptGateResult.Show)

        val lowConfidence = decision.copy(confidence = 0.4)
        val lowGate = ProactiveEngine.evaluateInterrupt(shown, lowConfidence, "heartbeat", now + 61 * 60_000L, zone)
        assertEquals(SuppressReason.LOW_CONFIDENCE, (lowGate as InterruptGateResult.Suppress).reason)

        val budgeted = ProactiveState(
            dailyDate = "2026-12-27",
            dailyInterrupts = 2,
            maxInterruptsPerDay = 2,
            lastNotifiedAtMs = now - 120 * 60_000L,
        )
        val budgetGate = ProactiveEngine.evaluateInterrupt(budgeted, decision, "heartbeat", now, zone)
        assertEquals(SuppressReason.DAILY_BUDGET, (budgetGate as InterruptGateResult.Suppress).reason)

        val nextDay = at(2026, 12, 28, 0, 5)
        val rolloverGate = ProactiveEngine.evaluateInterrupt(budgeted, decision, "heartbeat", nextDay, zone)
        assertTrue(rolloverGate is InterruptGateResult.Show)
    }

    @Test
    fun storeRoundTripSurvivesProcessRestartAndCorruptFileFallsBack() {
        val dir = Files.createTempDirectory("proactive-store-test").toFile()
        try {
            val file = java.io.File(dir, "opencode_proactive/proactive_state.json")
            val now = at(2026, 12, 27, 10)
            val state = ProactiveState(
                dedupe = mapOf("task:1" to ProactiveDedupeEntry(now + 3_600_000L)),
                mutedTriggers = setOf("heartbeat"),
                snoozedUntilMs = mapOf("heartbeat" to now + 1_800_000L),
                lastNotifiedAtMs = now - 5_000L,
                lastStateHash = "hash-a",
                lastStateHashAtMs = now,
                dailyDate = "2026-12-27",
                dailyInterrupts = 2,
                maxInterruptsPerDay = 7,
                cooldownMinutes = 30,
                dedupeTtlMinutes = 90,
                snoozeMinutes = 120,
                metrics = ProactiveMetrics(
                    shown = 3,
                    accepted = 2,
                    dismissed = 1,
                    snoozed = 1,
                    muted = 1,
                    suppressed = 4,
                    noOps = 5,
                    digestQueued = 2,
                    safeToolProposals = 1,
                    parseFailures = 2,
                    schemaFailures = 1,
                    lastFailureReason = "schema:tool_not_allowed",
                ),
                lastDecision = "INTERRUPT",
                lastDecisionAtMs = now,
                lastSuppressedReason = "cooldown",
            )
            ProactiveStore(file).save(state)

            // Fresh store instance simulates a cold process restart.
            val reloaded = ProactiveStore(file).load()
            assertEquals(state, reloaded)
            val normalized = ProactiveEngine.normalizeOnLoad(reloaded, now)
            assertEquals(state, normalized)

            file.writeText("corrupt secret@example.com")
            val corruptFallback = ProactiveStore(file).load()
            assertEquals(ProactiveState(), corruptFallback)
        } finally {
            dir.deleteRecursively()
        }
    }
}
