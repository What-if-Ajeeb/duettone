package com.duettone.standalone.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Android facade around the pure [ProactiveEngine] + [ProactiveStore].
 * Every state mutation is persisted immediately to a private local JSON file so dedupe/TTL,
 * cooldown, mute/snooze, daily budget, feedback and failure metrics survive restarts.
 */
object ProactiveManager {

    const val TRIGGER_HEARTBEAT = "heartbeat"

    const val ACTION_SNOOZE = "com.duettone.standalone.proactive.SNOOZE"
    const val ACTION_MUTE = "com.duettone.standalone.proactive.MUTE"
    const val ACTION_DISMISS = "com.duettone.standalone.proactive.DISMISS"
    const val ACTION_APPROVE = "com.duettone.standalone.proactive.APPROVE"
    const val ACTION_DENY = "com.duettone.standalone.proactive.DENY"

    const val EXTRA_TRIGGER_KEY = "duettone.proactive.trigger_key"
    const val EXTRA_WHY = "duettone.proactive.why"
    const val EXTRA_NOTIF_ID = "duettone.proactive.notif_id"
    const val EXTRA_APPROVAL_ID = "duettone.proactive.approval_id"

    private const val STATE_DIR = "opencode_proactive"
    private const val STATE_FILE = "proactive_state.json"

    private val lock = Any()
    @Volatile private var initialized = false
    private var store: ProactiveStore? = null

    private val _state = MutableStateFlow(ProactiveState())
    val state: StateFlow<ProactiveState> = _state.asStateFlow()

    fun init(context: Context) {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            val appCtx = context.applicationContext
            val file = File(File(appCtx.filesDir, STATE_DIR), STATE_FILE)
            val loadedStore = ProactiveStore(file)
            store = loadedStore
            val raw = loadedStore.load()
            val loaded = ProactiveEngine.normalizeOnLoad(raw, System.currentTimeMillis())
            if (loaded != raw) {
                runCatching { loadedStore.save(loaded) }
            }
            _state.value = loaded
            initialized = true
        }
    }

    private fun updateState(
        context: Context,
        transform: (ProactiveState) -> ProactiveState,
    ): ProactiveState {
        init(context)
        synchronized(lock) {
            val next = transform(_state.value)
            _state.value = next
            persistLocked(next)
            return next
        }
    }

    private fun persistLocked(next: ProactiveState) {
        runCatching { store?.save(next) }
    }

    fun evaluateGate(context: Context, input: GateInput): GateResult {
        init(context)
        val snapshot = _state.value
        return ProactiveEngine.evaluateGate(snapshot, input)
    }

    fun recordSuppressed(context: Context, reason: SuppressReason) {
        updateState(context) { ProactiveEngine.recordSuppressed(it, reason) }
    }

    fun recordParseFailure(
        context: Context,
        kind: DecisionFailureKind,
        reason: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        updateState(context) { ProactiveEngine.recordParseFailure(it, kind, reason, nowMs) }
    }

    fun applyNonInterruptDecision(
        context: Context,
        decision: ProactiveDecision,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        updateState(context) { ProactiveEngine.applyNonInterruptDecision(it, decision, nowMs) }
    }

    /** Atomically checks post-LLM interrupt gates and records a shown alert. */
    fun claimInterrupt(
        context: Context,
        triggerKey: String,
        decision: ProactiveDecision,
        nowMs: Long = System.currentTimeMillis(),
    ): InterruptGateResult {
        init(context)
        synchronized(lock) {
            val current = _state.value
            val gate = ProactiveEngine.evaluateInterrupt(current, decision, triggerKey, nowMs)
            val next = when (gate) {
                is InterruptGateResult.Show -> ProactiveEngine.recordInterruptShown(
                    state = current,
                    dedupeKey = gate.dedupeKey,
                    nowMs = nowMs,
                )
                is InterruptGateResult.Suppress -> ProactiveEngine.applySuppressed(current, gate.reason)
            }
            _state.value = next
            persistLocked(next)
            return gate
        }
    }

    fun recordStateHash(context: Context, stateHash: String, nowMs: Long) {
        updateState(context) { ProactiveEngine.recordStateHash(it, stateHash, nowMs) }
    }

    fun snooze(
        context: Context,
        triggerKey: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        updateState(context) { ProactiveEngine.snooze(it, triggerKey, nowMs) }
    }

    fun mute(context: Context, triggerKey: String) {
        updateState(context) { ProactiveEngine.mute(it, triggerKey) }
    }

    fun unmute(context: Context, triggerKey: String) {
        updateState(context) { ProactiveEngine.unmute(it, triggerKey) }
    }

    fun clearMuted(context: Context) {
        updateState(context) { ProactiveEngine.clearMuted(it) }
    }

    fun recordAccepted(context: Context) {
        updateState(context) { ProactiveEngine.recordAccepted(it) }
    }

    fun recordDismissed(context: Context) {
        updateState(context) { ProactiveEngine.recordDismissed(it) }
    }

    fun setMaxInterruptsPerDay(context: Context, value: Int) {
        val clamped = value.coerceIn(1, 24)
        updateState(context) { it.copy(maxInterruptsPerDay = clamped) }
    }

    fun setCooldownMinutes(context: Context, value: Int) {
        val clamped = value.coerceIn(0, 1440)
        updateState(context) { it.copy(cooldownMinutes = clamped) }
    }

    // ── Phase 2: signals, digest queue, approval cards ───────────────────────

    fun isNotificationIngestionEnabled(context: Context): Boolean {
        init(context)
        return _state.value.notificationIngestionEnabled
    }

    fun setNotificationIngestionEnabled(context: Context, enabled: Boolean) {
        updateState(context) { ProactiveEngine.setNotificationIngestionEnabled(it, enabled) }
    }

    fun ingestSignal(
        context: Context,
        source: String,
        appPackage: String = "",
        title: String = "",
        text: String = "",
        dedupeKey: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): ProactiveState {
        return updateState(context) {
            ProactiveEngine.ingestSignal(
                state = it,
                source = source,
                appPackage = appPackage,
                title = title,
                text = text,
                dedupeKey = dedupeKey,
                nowMs = nowMs,
            )
        }
    }

    fun clearSignals(context: Context) {
        updateState(context) { ProactiveEngine.clearSignals(it) }
    }

    fun hasRecentCliSignal(context: Context, sinceMs: Long): Boolean {
        init(context)
        return ProactiveEngine.hasRecentCliSignal(_state.value, sinceMs)
    }

    fun queueDigest(
        context: Context,
        decision: ProactiveDecision,
        triggerKey: String = TRIGGER_HEARTBEAT,
        nowMs: Long = System.currentTimeMillis(),
    ): ProactiveState {
        return updateState(context) {
            ProactiveEngine.queueDigest(it, decision, triggerKey, nowMs)
        }
    }

    fun removeDigestItem(context: Context, id: String) {
        updateState(context) { ProactiveEngine.removeDigestItem(it, id) }
    }

    fun clearDigest(context: Context) {
        updateState(context) { ProactiveEngine.clearDigest(it) }
    }

    fun sendDigestNow(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        init(context)
        val items = synchronized(lock) { _state.value.digestQueue }
        if (items.isEmpty()) return false
        ProactiveNotifier.postDigest(context.applicationContext, items)
        updateState(context) { ProactiveEngine.markDigestSent(it, nowMs) }
        return true
    }

    fun requestApproval(
        context: Context,
        decision: ProactiveDecision,
        triggerKey: String = TRIGGER_HEARTBEAT,
        nowMs: Long = System.currentTimeMillis(),
    ): ApprovalRequestResult {
        init(context)
        synchronized(lock) {
            val current = _state.value
            val result = ProactiveEngine.requestApproval(current, decision, triggerKey, nowMs)
            if (result.state != current) {
                _state.value = result.state
                persistLocked(result.state)
            }
            return result
        }
    }

    fun approveApproval(
        context: Context,
        approvalId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        init(context)
        val appCtx = context.applicationContext
        val message = synchronized(lock) {
            val current = _state.value
            val approval = current.approvals.firstOrNull {
                it.id == approvalId && it.status == ProactiveApprovalStatus.PENDING
            } ?: return "Approval not found or already decided"
            val execution = SafeToolExecutor.execute(appCtx, approval)
            val next = ProactiveEngine.approveApproval(
                state = current,
                approvalId = approvalId,
                result = execution.output,
                nowMs = nowMs,
                toolExecutions = execution.executedCount,
            )
            _state.value = next
            persistLocked(next)
            execution.output
        }
        ProactiveNotifier.cancelApproval(appCtx, approvalId)
        return message
    }

    fun denyApproval(
        context: Context,
        approvalId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        init(context)
        val appCtx = context.applicationContext
        val done = synchronized(lock) {
            val current = _state.value
            val next = ProactiveEngine.denyApproval(current, approvalId, nowMs)
            if (next == current) return "Approval not found or already decided"
            _state.value = next
            persistLocked(next)
            true
        }
        if (done) ProactiveNotifier.cancelApproval(appCtx, approvalId)
        return "Denied approval $approvalId"
    }

    fun clearDecidedApprovals(context: Context) {
        updateState(context) { ProactiveEngine.clearDecidedApprovals(it) }
    }
}
