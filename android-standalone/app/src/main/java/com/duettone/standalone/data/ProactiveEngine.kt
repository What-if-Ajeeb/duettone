package com.duettone.standalone.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId

@Serializable
data class ProactiveDedupeEntry(
    val expiresAtMs: Long,
)

@Serializable
data class ProactiveMetrics(
    val shown: Int = 0,
    val accepted: Int = 0,
    val dismissed: Int = 0,
    val snoozed: Int = 0,
    val muted: Int = 0,
    val suppressed: Int = 0,
    val noOps: Int = 0,
    val digestQueued: Int = 0,
    val safeToolProposals: Int = 0,
    val parseFailures: Int = 0,
    val schemaFailures: Int = 0,
    val lastFailureReason: String = "",
)

@Serializable
data class ProactiveState(
    val version: Int = 1,
    val dedupe: Map<String, ProactiveDedupeEntry> = emptyMap(),
    val mutedTriggers: Set<String> = emptySet(),
    val snoozedUntilMs: Map<String, Long> = emptyMap(),
    val lastNotifiedAtMs: Long = 0L,
    val lastStateHash: String = "",
    val lastStateHashAtMs: Long = 0L,
    val dailyDate: String = "",
    val dailyInterrupts: Int = 0,
    val maxInterruptsPerDay: Int = 4,
    val cooldownMinutes: Int = 45,
    val dedupeTtlMinutes: Int = 360,
    val snoozeMinutes: Int = 60,
    val metrics: ProactiveMetrics = ProactiveMetrics(),
    val lastDecision: String = "",
    val lastDecisionAtMs: Long = 0L,
    val lastSuppressedReason: String = "",
)

enum class ProactiveAction {
    NO_OP,
    QUEUE_DIGEST,
    INTERRUPT,
    EXECUTE_SAFE_TOOL,
}

data class ProposedAction(
    val tool: String,
    val summary: String,
)

data class ProactiveDecision(
    val action: ProactiveAction,
    val confidence: Double,
    val reason: String,
    val message: String,
    val dedupeKey: String,
    val proposedActions: List<ProposedAction> = emptyList(),
)

enum class DecisionFailureKind {
    JSON_PARSE,
    SCHEMA,
}

data class DecisionParseResult(
    val decision: ProactiveDecision,
    val failureKind: DecisionFailureKind? = null,
    val failureReason: String? = null,
) {
    val isFallback: Boolean get() = failureKind != null
}

enum class SuppressReason(val code: String) {
    DISABLED("disabled"),
    MUTED_TRIGGER("muted_trigger"),
    SNOOZED("snoozed"),
    QUIET_HOURS("quiet_hours"),
    DEDUPE_TTL("dedupe_ttl"),
    UNCHANGED_STATE("unchanged_state"),
    COOLDOWN("cooldown"),
    DAILY_BUDGET("daily_budget"),
    LOW_CONFIDENCE("low_confidence"),
}

data class GateInput(
    val triggerKey: String,
    val enabled: Boolean,
    val force: Boolean = false,
    val dedupeKey: String? = null,
    val stateHash: String? = null,
    val quietHoursEnabled: Boolean = true,
    val quietStartHour: Int = 23,
    val quietEndHour: Int = 7,
    val nowMs: Long,
    val zoneId: ZoneId = ZoneId.systemDefault(),
)

sealed class GateResult {
    data class Allow(val localDate: String) : GateResult()
    data class Suppress(val reason: SuppressReason, val message: String) : GateResult()
}

sealed class InterruptGateResult {
    data class Show(val dedupeKey: String) : InterruptGateResult()
    data class Suppress(val reason: SuppressReason, val message: String) : InterruptGateResult()
}

/**
 * Pure Phase 1 proactive decision logic:
 *  - deterministic pre-LLM gate (quiet hours, mute/snooze, dedupe/TTL, cooldown,
 *    daily fatigue budget, unchanged-state skip)
 *  - strict JSON decision contract with safe NO_OP fallback
 *  - persistent-state transforms (serialized by ProactiveStore / ProactiveManager)
 *
 * This file intentionally contains no Android imports so the rules can be unit tested
 * on the JVM and reused by the background engine tick.
 */
object ProactiveEngine {

    const val MAX_MESSAGE_CHARS = 500
    const val MAX_REASON_CHARS = 300
    const val MAX_DEDUPE_KEY_CHARS = 80
    const val MIN_INTERRUPT_CONFIDENCE = 0.6
    const val MAX_PROPOSED_ACTIONS = 5

    val SAFE_TOOL_ALLOWLIST: Set<String> = setOf(
        "read_file",
        "list_files",
        "search_files",
        "get_tasks",
        "read_memory",
    )

    private val decisionJson = Json {
        ignoreUnknownKeys = false
        isLenient = false
    }

    private val requiredKeys = setOf(
        "action",
        "confidence",
        "reason",
        "message",
        "dedupe_key",
    )
    private val allowedKeys = requiredKeys + "proposed_actions"
    private val dedupeKeyRegex = Regex("^[A-Za-z0-9_.:-]+$")
    private val failureReasonSanitizer = Regex("[^A-Za-z0-9_.:-]+")

    // ── Time helpers ─────────────────────────────────────────────────────────

    fun localDateKey(nowMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate().toString()

    fun isWithinQuietHours(hourOfDay: Int, startHour: Int, endHour: Int): Boolean {
        val start = normalizeHour(startHour)
        val end = normalizeHour(endHour)
        if (start == end) return false
        return if (start < end) {
            hourOfDay in start until end
        } else {
            hourOfDay >= start || hourOfDay < end
        }
    }

    fun isQuietHours(
        nowMs: Long,
        zoneId: ZoneId,
        enabled: Boolean,
        startHour: Int,
        endHour: Int,
    ): Boolean {
        if (!enabled) return false
        val hour = Instant.ofEpochMilli(nowMs).atZone(zoneId).hour
        return isWithinQuietHours(hour, startHour, endHour)
    }

    fun dailyInterruptCount(
        state: ProactiveState,
        nowMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Int {
        val today = localDateKey(nowMs, zoneId)
        return if (state.dailyDate == today) state.dailyInterrupts else 0
    }

    private fun normalizeHour(hour: Int): Int = ((hour % 24) + 24) % 24

    // ── Deterministic gate (runs before any LLM call) ───────────────────────

    fun evaluateGate(state: ProactiveState, input: GateInput): GateResult {
        val now = input.nowMs
        val localDate = localDateKey(now, input.zoneId)

        if (input.force) return GateResult.Allow(localDate)

        if (!input.enabled) {
            return GateResult.Suppress(SuppressReason.DISABLED, "Proactive engine disabled")
        }
        if (input.triggerKey in state.mutedTriggers) {
            return GateResult.Suppress(SuppressReason.MUTED_TRIGGER, "Trigger is muted")
        }
        val snoozedUntil = state.snoozedUntilMs[input.triggerKey] ?: 0L
        if (snoozedUntil > now) {
            return GateResult.Suppress(SuppressReason.SNOOZED, "Trigger is snoozed")
        }
        if (isQuietHours(
                nowMs = now,
                zoneId = input.zoneId,
                enabled = input.quietHoursEnabled,
                startHour = input.quietStartHour,
                endHour = input.quietEndHour,
            )
        ) {
            return GateResult.Suppress(SuppressReason.QUIET_HOURS, "Quiet hours active")
        }
        val dedupeKey = input.dedupeKey?.trim().orEmpty()
        if (dedupeKey.isNotEmpty()) {
            val expiresAt = state.dedupe[dedupeKey]?.expiresAtMs ?: 0L
            if (expiresAt > now) {
                return GateResult.Suppress(SuppressReason.DEDUPE_TTL, "Duplicate within TTL")
            }
        }
        val stateHash = input.stateHash?.trim().orEmpty()
        if (stateHash.isNotEmpty() && state.lastStateHash == stateHash) {
            return GateResult.Suppress(SuppressReason.UNCHANGED_STATE, "State unchanged")
        }
        val cooldownMs = state.cooldownMinutes.coerceAtLeast(0) * 60_000L
        if (cooldownMs > 0L && state.lastNotifiedAtMs > 0L &&
            now >= state.lastNotifiedAtMs && now - state.lastNotifiedAtMs < cooldownMs
        ) {
            return GateResult.Suppress(SuppressReason.COOLDOWN, "Cooldown active")
        }
        val todayCount = if (state.dailyDate == localDate) state.dailyInterrupts else 0
        if (todayCount >= state.maxInterruptsPerDay.coerceAtLeast(1)) {
            return GateResult.Suppress(SuppressReason.DAILY_BUDGET, "Daily interrupt budget reached")
        }
        return GateResult.Allow(localDate)
    }

    // ── Strict JSON decision parser ─────────────────────────────────────────

    fun parseDecision(raw: String): DecisionParseResult {
        val cleaned = stripCodeFence(raw.trim())
        if (cleaned.isBlank()) {
            return parseFallback(DecisionFailureKind.JSON_PARSE, "parse:empty_response")
        }
        val element: JsonElement = try {
            decisionJson.parseToJsonElement(cleaned)
        } catch (_: Exception) {
            // Never surface exception messages: some parsers include response excerpts (PII).
            return parseFallback(DecisionFailureKind.JSON_PARSE, "parse:json_syntax")
        }
        val obj = element as? JsonObject
            ?: return parseFallback(DecisionFailureKind.SCHEMA, "schema:root_not_object")

        if ((obj.keys - allowedKeys).isNotEmpty()) {
            return parseFallback(DecisionFailureKind.SCHEMA, "schema:unknown_field")
        }
        if (!obj.keys.containsAll(requiredKeys)) {
            return parseFallback(DecisionFailureKind.SCHEMA, "schema:missing_required_field")
        }

        val actionName = obj.strictString("action")
            ?: return parseFallback(DecisionFailureKind.SCHEMA, "schema:invalid_action")
        val action = ProactiveAction.entries.firstOrNull { it.name == actionName }
            ?: return parseFallback(DecisionFailureKind.SCHEMA, "schema:invalid_action")

        val confidence = obj.strictDouble("confidence")
            ?: return parseFallback(DecisionFailureKind.SCHEMA, "schema:invalid_confidence")
        if (confidence.isNaN() || confidence.isInfinite() || confidence < 0.0 || confidence > 1.0) {
            return parseFallback(DecisionFailureKind.SCHEMA, "schema:invalid_confidence")
        }

        val reason = obj.strictString("reason")
            ?: return parseFallback(DecisionFailureKind.SCHEMA, "schema:invalid_reason")
        if (reason.isBlank() || reason.length > MAX_REASON_CHARS) {
            return parseFallback(DecisionFailureKind.SCHEMA, "schema:invalid_reason")
        }

        val message = obj.strictString("message")
            ?: return parseFallback(DecisionFailureKind.SCHEMA, "schema:invalid_message")
        if (message.length > MAX_MESSAGE_CHARS) {
            return parseFallback(DecisionFailureKind.SCHEMA, "schema:invalid_message")
        }
        if (action == ProactiveAction.INTERRUPT && message.isBlank()) {
            return parseFallback(DecisionFailureKind.SCHEMA, "schema:empty_interrupt_message")
        }

        val dedupeKey = obj.strictString("dedupe_key")
            ?: return parseFallback(DecisionFailureKind.SCHEMA, "schema:invalid_dedupe_key")
        if (dedupeKey.length > MAX_DEDUPE_KEY_CHARS ||
            (dedupeKey.isNotEmpty() && !dedupeKeyRegex.matches(dedupeKey))
        ) {
            return parseFallback(DecisionFailureKind.SCHEMA, "schema:invalid_dedupe_key")
        }
        if (action == ProactiveAction.INTERRUPT && dedupeKey.isBlank()) {
            return parseFallback(DecisionFailureKind.SCHEMA, "schema:empty_dedupe_key")
        }

        val proposedActions = mutableListOf<ProposedAction>()
        val proposedElement = obj["proposed_actions"]
        if (proposedElement != null) {
            val arr = proposedElement as? JsonArray
                ?: return parseFallback(DecisionFailureKind.SCHEMA, "schema:invalid_proposed_actions")
            if (arr.size > MAX_PROPOSED_ACTIONS) {
                return parseFallback(DecisionFailureKind.SCHEMA, "schema:too_many_proposed_actions")
            }
            for (item in arr) {
                val itemObj = item as? JsonObject
                    ?: return parseFallback(DecisionFailureKind.SCHEMA, "schema:invalid_proposed_action")
                if ((itemObj.keys - setOf("tool", "summary")).isNotEmpty()) {
                    return parseFallback(DecisionFailureKind.SCHEMA, "schema:unknown_proposed_action_field")
                }
                val tool = itemObj.strictString("tool")
                    ?: return parseFallback(DecisionFailureKind.SCHEMA, "schema:invalid_tool")
                if (tool !in SAFE_TOOL_ALLOWLIST) {
                    return parseFallback(DecisionFailureKind.SCHEMA, "schema:tool_not_allowed")
                }
                val summary = itemObj.strictString("summary")
                    ?: return parseFallback(DecisionFailureKind.SCHEMA, "schema:invalid_action_summary")
                if (summary.isBlank() || summary.length > 200) {
                    return parseFallback(DecisionFailureKind.SCHEMA, "schema:invalid_action_summary")
                }
                proposedActions.add(ProposedAction(tool = tool, summary = summary.trim()))
            }
        }

        if (action == ProactiveAction.EXECUTE_SAFE_TOOL && proposedActions.isEmpty()) {
            return parseFallback(DecisionFailureKind.SCHEMA, "schema:missing_proposed_actions")
        }
        if (action != ProactiveAction.EXECUTE_SAFE_TOOL && proposedActions.isNotEmpty()) {
            return parseFallback(DecisionFailureKind.SCHEMA, "schema:unexpected_proposed_actions")
        }

        return DecisionParseResult(
            decision = ProactiveDecision(
                action = action,
                confidence = confidence,
                reason = reason.trim(),
                message = message.trim(),
                dedupeKey = dedupeKey.trim(),
                proposedActions = proposedActions,
            ),
        )
    }

    private fun parseFallback(kind: DecisionFailureKind, reason: String): DecisionParseResult {
        val safeReason = sanitizeFailureReason(reason)
        return DecisionParseResult(
            decision = ProactiveDecision(
                action = ProactiveAction.NO_OP,
                confidence = 0.0,
                reason = "Safe fallback NO_OP ($safeReason)",
                message = "",
                dedupeKey = "",
                proposedActions = emptyList(),
            ),
            failureKind = kind,
            failureReason = safeReason,
        )
    }

    private fun stripCodeFence(raw: String): String {
        if (!raw.startsWith("```")) return raw
        val firstNewline = raw.indexOf('\n')
        if (firstNewline < 0) {
            return raw.removePrefix("```").removeSuffix("```").trim()
        }
        val body = raw.substring(firstNewline + 1)
        val closing = body.lastIndexOf("```")
        return (if (closing >= 0) body.substring(0, closing) else body).trim()
    }

    private fun JsonObject.strictString(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.content
    }

    private fun JsonObject.strictDouble(key: String): Double? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.doubleOrNull
    }

    fun sanitizeFailureReason(reason: String): String {
        val cleaned = reason.trim().replace(failureReasonSanitizer, "_").trim('_').take(120)
        return cleaned.ifBlank { "unknown" }
    }

    // ── State transforms ─────────────────────────────────────────────────────

    fun normalizeOnLoad(state: ProactiveState, nowMs: Long): ProactiveState {
        val liveDedupe = state.dedupe.filterValues { it.expiresAtMs > nowMs }
        val liveSnoozes = state.snoozedUntilMs.filterValues { it > nowMs }
        val maxInterrupts = state.maxInterruptsPerDay.coerceIn(1, 24)
        if (liveDedupe.size == state.dedupe.size &&
            liveSnoozes.size == state.snoozedUntilMs.size &&
            maxInterrupts == state.maxInterruptsPerDay
        ) {
            return state
        }
        return state.copy(
            dedupe = liveDedupe,
            snoozedUntilMs = liveSnoozes,
            maxInterruptsPerDay = maxInterrupts,
        )
    }

    fun applySuppressed(state: ProactiveState, reason: SuppressReason): ProactiveState =
        state.copy(
            metrics = state.metrics.copy(suppressed = state.metrics.suppressed + 1),
            lastSuppressedReason = reason.code,
        )

    fun recordParseFailure(
        state: ProactiveState,
        kind: DecisionFailureKind,
        reason: String,
        nowMs: Long,
    ): ProactiveState {
        val safeReason = sanitizeFailureReason(reason)
        val metrics = state.metrics
        val updatedMetrics = when (kind) {
            DecisionFailureKind.JSON_PARSE -> metrics.copy(
                parseFailures = metrics.parseFailures + 1,
                noOps = metrics.noOps + 1,
                lastFailureReason = safeReason,
            )
            DecisionFailureKind.SCHEMA -> metrics.copy(
                schemaFailures = metrics.schemaFailures + 1,
                noOps = metrics.noOps + 1,
                lastFailureReason = safeReason,
            )
        }
        return state.copy(
            metrics = updatedMetrics,
            lastDecision = "NO_OP(fallback)",
            lastDecisionAtMs = nowMs,
        )
    }

    fun applyNonInterruptDecision(
        state: ProactiveState,
        decision: ProactiveDecision,
        nowMs: Long,
    ): ProactiveState {
        val metrics = state.metrics
        val updatedMetrics = when (decision.action) {
            ProactiveAction.NO_OP -> metrics.copy(noOps = metrics.noOps + 1)
            ProactiveAction.QUEUE_DIGEST -> metrics.copy(digestQueued = metrics.digestQueued + 1)
            ProactiveAction.EXECUTE_SAFE_TOOL -> metrics.copy(
                safeToolProposals = metrics.safeToolProposals + 1,
            )
            ProactiveAction.INTERRUPT -> metrics
        }
        val label = if (decision.action == ProactiveAction.INTERRUPT) {
            "INTERRUPT(suppressed)"
        } else {
            decision.action.name
        }
        return state.copy(
            metrics = updatedMetrics,
            lastDecision = label,
            lastDecisionAtMs = nowMs,
        )
    }

    fun evaluateInterrupt(
        state: ProactiveState,
        decision: ProactiveDecision,
        triggerKey: String,
        nowMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): InterruptGateResult {
        if (triggerKey in state.mutedTriggers) {
            return InterruptGateResult.Suppress(SuppressReason.MUTED_TRIGGER, "Trigger is muted")
        }
        val snoozedUntil = state.snoozedUntilMs[triggerKey] ?: 0L
        if (snoozedUntil > nowMs) {
            return InterruptGateResult.Suppress(SuppressReason.SNOOZED, "Trigger is snoozed")
        }
        if (decision.action != ProactiveAction.INTERRUPT) {
            return InterruptGateResult.Suppress(SuppressReason.LOW_CONFIDENCE, "Not an interrupt")
        }
        if (decision.confidence < MIN_INTERRUPT_CONFIDENCE) {
            return InterruptGateResult.Suppress(SuppressReason.LOW_CONFIDENCE, "Low confidence")
        }
        if (decision.message.isBlank()) {
            return InterruptGateResult.Suppress(SuppressReason.LOW_CONFIDENCE, "Empty message")
        }
        val dedupeKey = decision.dedupeKey.ifBlank { triggerKey }
        val expiresAt = state.dedupe[dedupeKey]?.expiresAtMs ?: 0L
        if (expiresAt > nowMs) {
            return InterruptGateResult.Suppress(SuppressReason.DEDUPE_TTL, "Duplicate within TTL")
        }
        val cooldownMs = state.cooldownMinutes.coerceAtLeast(0) * 60_000L
        if (cooldownMs > 0L && state.lastNotifiedAtMs > 0L &&
            nowMs >= state.lastNotifiedAtMs && nowMs - state.lastNotifiedAtMs < cooldownMs
        ) {
            return InterruptGateResult.Suppress(SuppressReason.COOLDOWN, "Cooldown active")
        }
        val todayCount = dailyInterruptCount(state, nowMs, zoneId)
        if (todayCount >= state.maxInterruptsPerDay.coerceAtLeast(1)) {
            return InterruptGateResult.Suppress(SuppressReason.DAILY_BUDGET, "Daily interrupt budget reached")
        }
        return InterruptGateResult.Show(dedupeKey)
    }

    fun recordInterruptShown(
        state: ProactiveState,
        dedupeKey: String,
        nowMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): ProactiveState {
        val localDate = localDateKey(nowMs, zoneId)
        val todayCount = if (state.dailyDate == localDate) state.dailyInterrupts else 0
        val ttlMs = state.dedupeTtlMinutes.coerceAtLeast(1) * 60_000L
        val nextDedupe = state.dedupe
            .filterValues { it.expiresAtMs > nowMs }
            .toMutableMap()
        nextDedupe[dedupeKey] = ProactiveDedupeEntry(expiresAtMs = nowMs + ttlMs)
        return state.copy(
            dedupe = nextDedupe,
            lastNotifiedAtMs = nowMs,
            dailyDate = localDate,
            dailyInterrupts = todayCount + 1,
            metrics = state.metrics.copy(shown = state.metrics.shown + 1),
            lastDecision = "INTERRUPT",
            lastDecisionAtMs = nowMs,
        )
    }

    fun recordSuppressed(state: ProactiveState, reason: SuppressReason): ProactiveState =
        applySuppressed(state, reason)

    fun snooze(state: ProactiveState, triggerKey: String, nowMs: Long): ProactiveState {
        if (triggerKey.isBlank()) return state
        val until = nowMs + state.snoozeMinutes.coerceAtLeast(1) * 60_000L
        val nextSnoozes = state.snoozedUntilMs.toMutableMap()
        nextSnoozes[triggerKey] = until
        return state.copy(
            snoozedUntilMs = nextSnoozes,
            metrics = state.metrics.copy(snoozed = state.metrics.snoozed + 1),
        )
    }

    fun mute(state: ProactiveState, triggerKey: String): ProactiveState {
        if (triggerKey.isBlank()) return state
        return state.copy(
            mutedTriggers = state.mutedTriggers + triggerKey,
            metrics = state.metrics.copy(muted = state.metrics.muted + 1),
        )
    }

    fun unmute(state: ProactiveState, triggerKey: String): ProactiveState =
        state.copy(mutedTriggers = state.mutedTriggers - triggerKey)

    fun clearMuted(state: ProactiveState): ProactiveState =
        state.copy(mutedTriggers = emptySet())

    fun recordAccepted(state: ProactiveState): ProactiveState =
        state.copy(metrics = state.metrics.copy(accepted = state.metrics.accepted + 1))

    fun recordDismissed(state: ProactiveState): ProactiveState =
        state.copy(metrics = state.metrics.copy(dismissed = state.metrics.dismissed + 1))

    fun recordStateHash(state: ProactiveState, stateHash: String, nowMs: Long): ProactiveState =
        state.copy(lastStateHash = stateHash, lastStateHashAtMs = nowMs)

    fun stateFingerprint(parts: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in parts) {
            digest.update(part.toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        return digest.digest().joinToString("") { byte ->
            (byte.toInt() and 0xff).toString(16).padStart(2, '0')
        }.take(32)
    }

    // ── Strict background engine prompt (separate from @proactive chat prompt) ─

    fun buildDecisionPrompt(checklist: String, boundedContext: String): String {
        val boundedChecklist = checklist.trim().take(1200)
        val bounded = boundedContext.trim().take(1200)
        return """
            You are the background Proactive decision engine. Work silently and decide whether the user needs to be interrupted.
            Return ONLY one valid JSON object and nothing else (no markdown fences, no prose).

            JSON contract:
            {"action":"NO_OP|QUEUE_DIGEST|INTERRUPT|EXECUTE_SAFE_TOOL","confidence":0.0,"reason":"short reason","message":"user-facing text or empty","dedupe_key":"stable_key_1","proposed_actions":[]}

            Rules:
            - Required fields: action, confidence (0.0-1.0), reason (<=300 chars), message (<=500 chars), dedupe_key (<=80 chars, letters/numbers/._:-), proposed_actions.
            - NO_OP: nothing actionable, uncertain, or no meaningful change. This is the safe default.
            - QUEUE_DIGEST: useful but non-urgent item; leave message empty or short; Phase 1 queues it only.
            - INTERRUPT: urgent/actionable item needing immediate attention; message must be non-empty, <=500 chars, and confidence must be >= 0.60. Use a stable dedupe_key for the same item.
            - EXECUTE_SAFE_TOOL: only propose read-only tools from allowlist ${SAFE_TOOL_ALLOWLIST.joinToString(", ")}; proposed_actions must contain {"tool":"...","summary":"..."}; Phase 1 validates only and does not execute tools.
            - For NO_OP, QUEUE_DIGEST, and INTERRUPT, proposed_actions MUST be an empty array.
            - Only report changes/new items; do not repeat an alert already reported.
            - Never include secrets, tokens, passwords, or sensitive personal data in any field.

            Heartbeat checklist (bounded):
            $boundedChecklist

            Bounded context snapshot:
            $bounded
        """.trimIndent()
    }
}
