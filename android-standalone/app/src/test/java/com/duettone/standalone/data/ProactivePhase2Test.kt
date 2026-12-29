package com.duettone.standalone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ProactivePhase2Test {

    private fun digestDecision(
        message: String = "Non-urgent item",
        reason: String = "useful later",
        dedupeKey: String = "digest:1",
    ) = ProactiveDecision(
        action = ProactiveAction.QUEUE_DIGEST,
        confidence = 0.7,
        reason = reason,
        message = message,
        dedupeKey = dedupeKey,
    )

    private fun toolDecision(
        tool: String = "read_file",
        summary: String = "Read HEARTBEAT.md",
        message: String = "Review the heartbeat checklist",
        reason: String = "checklist changed",
    ) = ProactiveDecision(
        action = ProactiveAction.EXECUTE_SAFE_TOOL,
        confidence = 0.8,
        reason = reason,
        message = message,
        dedupeKey = "",
        proposedActions = listOf(ProposedAction(tool = tool, summary = summary)),
    )

    @Test
    fun ingestSignalSanitizesDedupesCapsAndCounts() {
        val now = 1_000_000L
        val first = ProactiveEngine.ingestSignal(
            state = ProactiveState(),
            source = "notification",
            appPackage = "com.whatsapp",
            title = " Hello\nWorld ",
            text = "  Msg\tbody  ",
            nowMs = now,
        )
        assertEquals(1, first.signalInbox.size)
        assertEquals(1, first.metrics.signalsIngested)
        assertEquals("Hello World", first.signalInbox.first().title)
        assertEquals("Msg body", first.signalInbox.first().text)
        assertEquals("notification", first.signalInbox.first().source)

        val duplicate = ProactiveEngine.ingestSignal(
            state = first,
            source = "notification",
            appPackage = "com.whatsapp",
            title = "Hello\nWorld",
            text = "Msg\tbody",
            nowMs = now + 1_000L,
        )
        assertEquals(1, duplicate.signalInbox.size)
        assertEquals(1, duplicate.metrics.signalsIngested)

        val blank = ProactiveEngine.ingestSignal(
            state = duplicate,
            source = "cli",
            title = "   ",
            text = "\n\t",
            nowMs = now + 2_000L,
        )
        assertEquals(duplicate, blank)

        val cli = ProactiveEngine.ingestSignal(
            state = duplicate,
            source = "cli",
            appPackage = "cli",
            title = "Deploy finished",
            text = "All checks green",
            nowMs = now + 3_000L,
        )
        assertEquals(2, cli.metrics.signalsIngested)
        assertTrue(ProactiveEngine.hasRecentCliSignal(cli, sinceMs = now + 2_000L))
        assertFalse(ProactiveEngine.hasRecentCliSignal(cli, sinceMs = now + 3_000L))

        var capped = ProactiveState()
        for (i in 0 until 25) {
            capped = ProactiveEngine.ingestSignal(
                state = capped,
                source = "notification",
                appPackage = "com.example",
                title = "sig $i",
                text = "",
                nowMs = now + i,
            )
        }
        assertEquals(ProactiveEngine.MAX_SIGNAL_INBOX, capped.signalInbox.size)
        assertEquals("sig 5", capped.signalInbox.first().title)
        assertEquals("sig 24", capped.signalInbox.last().title)

        val cleared = ProactiveEngine.clearSignals(capped)
        assertTrue(cleared.signalInbox.isEmpty())
        assertEquals(25, cleared.metrics.signalsIngested)
    }

    @Test
    fun queueDigestDedupeCapRemoveAndSentMetrics() {
        val now = 2_000_000L
        val queued = ProactiveEngine.queueDigest(
            state = ProactiveState(),
            decision = digestDecision(message = "Line one\nLine two"),
            triggerKey = "heartbeat",
            nowMs = now,
        )
        assertEquals(1, queued.digestQueue.size)
        assertEquals(1, queued.metrics.digestQueued)
        assertEquals("Line one", queued.digestQueue.first().title)
        assertEquals("Line one\nLine two", queued.digestQueue.first().message)
        assertEquals("heartbeat", queued.digestQueue.first().triggerKey)
        assertEquals("QUEUE_DIGEST", queued.lastDecision)

        val duplicate = ProactiveEngine.queueDigest(
            state = queued,
            decision = digestDecision(message = "Line one\nLine two"),
            triggerKey = "heartbeat",
            nowMs = now + 500L,
        )
        assertEquals(queued, duplicate)

        val ignoredWrongAction = ProactiveEngine.queueDigest(
            state = queued,
            decision = ProactiveDecision(ProactiveAction.INTERRUPT, 0.9, "x", "msg", "k"),
            triggerKey = "heartbeat",
            nowMs = now + 600L,
        )
        assertEquals(queued, ignoredWrongAction)

        val sent = ProactiveEngine.markDigestSent(queued, now + 1_000L)
        assertTrue(sent.digestQueue.isEmpty())
        assertEquals(1, sent.metrics.digestSent)
        assertEquals(now + 1_000L, sent.lastDigestSentAtMs)
        assertEquals("DIGEST_SENT", sent.lastDecision)
        assertEquals(sent, ProactiveEngine.markDigestSent(sent, now + 2_000L))

        var capped = ProactiveState()
        for (i in 0 until 35) {
            capped = ProactiveEngine.queueDigest(
                state = capped,
                decision = digestDecision(message = "item $i", dedupeKey = "dig:$i"),
                triggerKey = "heartbeat",
                nowMs = now + i,
            )
        }
        assertEquals(ProactiveEngine.MAX_DIGEST_ITEMS, capped.digestQueue.size)
        assertEquals("item 5", capped.digestQueue.first().message)
        assertEquals("item 34", capped.digestQueue.last().message)

        val removed = ProactiveEngine.removeDigestItem(capped, capped.digestQueue.first().id)
        assertEquals(ProactiveEngine.MAX_DIGEST_ITEMS - 1, removed.digestQueue.size)
        assertTrue(ProactiveEngine.clearDigest(removed).digestQueue.isEmpty())
    }

    @Test
    fun requestApprovalCreatesPendingCardDedupesAndCaps() {
        val now = 3_000_000L
        val first = ProactiveEngine.requestApproval(
            state = ProactiveState(),
            decision = toolDecision(),
            triggerKey = "heartbeat",
            nowMs = now,
        )
        assertTrue(first.created)
        assertNotNull(first.approval)
        assertEquals(1, first.state.approvals.size)
        assertEquals(1, first.state.metrics.safeToolProposals)
        assertEquals("apr-$now-1", first.approval!!.id)
        assertEquals(ProactiveApprovalStatus.PENDING, first.approval!!.status)
        assertEquals("read_file", first.approval!!.actions.first().tool)
        assertEquals("EXECUTE_SAFE_TOOL(pending_approval)", first.state.lastDecision)

        val duplicate = ProactiveEngine.requestApproval(
            state = first.state,
            decision = toolDecision(),
            triggerKey = "heartbeat",
            nowMs = now + 1_000L,
        )
        assertFalse(duplicate.created)
        assertEquals(first.approval!!.id, duplicate.approval!!.id)
        assertEquals(first.state, duplicate.state)

        val disallowed = ProactiveEngine.requestApproval(
            state = first.state,
            decision = toolDecision(tool = "shell_exec", summary = "Run rm -rf"),
            triggerKey = "heartbeat",
            nowMs = now + 2_000L,
        )
        assertFalse(disallowed.created)
        assertNull(disallowed.approval)
        assertEquals(first.state, disallowed.state)

        var state = ProactiveState()
        for (i in 0 until 7) {
            state = ProactiveEngine.requestApproval(
                state = state,
                decision = toolDecision(summary = "Read file $i", message = "Approval $i"),
                triggerKey = "heartbeat",
                nowMs = now + 10_000L + i,
            ).state
        }
        assertEquals(7, state.metrics.safeToolProposals)
        assertEquals(7, state.approvals.size)
        assertEquals(
            ProactiveEngine.MAX_PENDING_APPROVALS,
            state.approvals.count { it.status == ProactiveApprovalStatus.PENDING },
        )
        assertEquals(2, state.approvals.count { it.status == ProactiveApprovalStatus.EXPIRED })
    }

    @Test
    fun approveDenyClearAndExpireApprovals() {
        val now = 4_000_000L
        val created = ProactiveEngine.requestApproval(
            state = ProactiveState(),
            decision = toolDecision(),
            triggerKey = "heartbeat",
            nowMs = now,
        )
        val approvalId = created.approval!!.id
        val approved = ProactiveEngine.approveApproval(
            state = created.state,
            approvalId = approvalId,
            result = "HEARTBEAT.md contents",
            nowMs = now + 1_000L,
            toolExecutions = 1,
        )
        assertEquals(ProactiveApprovalStatus.APPROVED, approved.approvals.first().status)
        assertEquals("HEARTBEAT.md contents", approved.approvals.first().result)
        assertEquals(now + 1_000L, approved.approvals.first().decidedAtMs)
        assertEquals(1, approved.metrics.approvalsApproved)
        assertEquals(1, approved.metrics.toolExecutions)
        assertEquals("APPROVAL_APPROVED", approved.lastDecision)
        assertEquals(approved, ProactiveEngine.approveApproval(approved, approvalId, "again", now + 2_000L))

        val second = ProactiveEngine.requestApproval(
            state = approved,
            decision = toolDecision(summary = "List files", message = "List managed files"),
            triggerKey = "heartbeat",
            nowMs = now + 3_000L,
        )
        val denied = ProactiveEngine.denyApproval(second.state, second.approval!!.id, now + 4_000L)
        assertEquals(ProactiveApprovalStatus.DENIED, denied.approvals.last().status)
        assertEquals("Denied by user", denied.approvals.last().result)
        assertEquals(1, denied.metrics.approvalsDenied)
        assertEquals("APPROVAL_DENIED", denied.lastDecision)
        assertEquals(denied, ProactiveEngine.denyApproval(denied, "missing-id", now + 5_000L))

        assertTrue(ProactiveEngine.clearDecidedApprovals(denied).approvals.isEmpty())

        val pending = ProactiveEngine.requestApproval(
            state = ProactiveState(),
            decision = toolDecision(),
            triggerKey = "heartbeat",
            nowMs = now,
        )
        val justBeforeExpiry = ProactiveEngine.expirePendingApprovals(
            pending.state,
            now + ProactiveEngine.APPROVAL_TTL_MS - 1L,
        )
        assertEquals(pending.state, justBeforeExpiry)
        val expired = ProactiveEngine.expirePendingApprovals(
            pending.state,
            now + ProactiveEngine.APPROVAL_TTL_MS,
        )
        assertEquals(ProactiveApprovalStatus.EXPIRED, expired.approvals.first().status)
        assertEquals("Expired without decision", expired.approvals.first().result)
    }

    @Test
    fun normalizeOnLoadPrunesAndMigratesPhase2State() {
        val now = 1_800_000_000_000L
        val oldSignal = ProactiveSignal(
            id = "old-sig",
            source = "notification",
            title = "Old",
            receivedAtMs = now - ProactiveEngine.SIGNAL_TTL_MS - 1L,
        )
        val freshSignal = ProactiveSignal(
            id = "fresh-sig",
            source = "cli",
            title = "Fresh",
            receivedAtMs = now - 1_000L,
        )
        val oldDigest = ProactiveDigestItem(
            id = "old-dig",
            triggerKey = "heartbeat",
            title = "Old digest",
            message = "Old digest",
            reason = "old",
            createdAtMs = now - ProactiveEngine.DIGEST_TTL_MS - 1L,
        )
        val freshDigest = ProactiveDigestItem(
            id = "fresh-dig",
            triggerKey = "heartbeat",
            title = "Fresh digest",
            message = "Fresh digest",
            reason = "fresh",
            createdAtMs = now - 1_000L,
        )
        val oldPending = ProactiveApproval(
            id = "old-approval",
            triggerKey = "heartbeat",
            summary = "Old approval",
            reason = "old",
            actions = listOf(ProposedAction("read_file", "Read HEARTBEAT.md")),
            createdAtMs = now - ProactiveEngine.APPROVAL_TTL_MS - 1L,
        )
        val freshPending = ProactiveApproval(
            id = "fresh-approval",
            triggerKey = "heartbeat",
            summary = "Fresh approval",
            reason = "fresh",
            actions = listOf(ProposedAction("list_files", "List managed files")),
            createdAtMs = now - 1_000L,
        )
        val state = ProactiveState(
            version = 1,
            signalInbox = listOf(oldSignal, freshSignal),
            digestQueue = listOf(oldDigest, freshDigest),
            approvals = listOf(oldPending, freshPending),
            notificationIngestionEnabled = true,
        )
        val normalized = ProactiveEngine.normalizeOnLoad(state, now)
        assertEquals(2, normalized.version)
        assertEquals(listOf(freshSignal), normalized.signalInbox)
        assertEquals(listOf(freshDigest), normalized.digestQueue)
        assertEquals(ProactiveApprovalStatus.EXPIRED, normalized.approvals.first().status)
        assertEquals(ProactiveApprovalStatus.PENDING, normalized.approvals.last().status)
        assertTrue(normalized.notificationIngestionEnabled)
        assertEquals(normalized, ProactiveEngine.normalizeOnLoad(normalized, now))
    }

    @Test
    fun safeToolHelpersResolveOnlyAllowlistedTargetsAndQueries() {
        assertTrue(ProactiveEngine.isSafeTool("read_file"))
        assertTrue(ProactiveEngine.isSafeTool("get_tasks"))
        assertFalse(ProactiveEngine.isSafeTool("shell_exec"))
        assertFalse(ProactiveEngine.isSafeTool("write_file"))

        assertEquals("USER.md", ProactiveEngine.resolveSafeFileKey("please read user.md now"))
        assertEquals("HEARTBEAT.md", ProactiveEngine.resolveSafeFileKey("read my notes"))
        assertEquals("project alpha", ProactiveEngine.extractSearchQuery("search files for project alpha"))
        assertEquals("project alpha", ProactiveEngine.extractSearchQuery("find \"project alpha\""))
        assertEquals("", ProactiveEngine.extractSearchQuery("search for   "))
    }

    @Test
    fun phase2StatePersistsThroughStoreRoundTrip() {
        val dir = Files.createTempDirectory("proactive-phase2-store").toFile()
        try {
            val file = File(dir, "opencode_proactive/proactive_state.json")
            val now = 6_000_000L
            val approval = ProactiveApproval(
                id = "apr-roundtrip",
                triggerKey = "heartbeat",
                summary = "Review tasks",
                reason = "tasks changed",
                actions = listOf(ProposedAction("get_tasks", "Read scheduled tasks")),
                status = ProactiveApprovalStatus.PENDING,
                createdAtMs = now,
            )
            val state = ProactiveState(
                notificationIngestionEnabled = true,
                signalInbox = listOf(
                    ProactiveSignal(
                        id = "sig-1",
                        source = "notification",
                        appPackage = "com.whatsapp",
                        title = "Ping",
                        text = "Hello",
                        dedupeKey = "sig-key",
                        receivedAtMs = now,
                    )
                ),
                digestQueue = listOf(
                    ProactiveDigestItem(
                        id = "dig-1",
                        triggerKey = "heartbeat",
                        title = "Digest title",
                        message = "Digest message",
                        reason = "later",
                        dedupeKey = "dig-key",
                        createdAtMs = now,
                    )
                ),
                approvals = listOf(approval),
                metrics = ProactiveMetrics(
                    digestSent = 2,
                    approvalsApproved = 1,
                    approvalsDenied = 1,
                    toolExecutions = 3,
                    signalsIngested = 4,
                ),
            )
            ProactiveStore(file).save(state)
            val reloaded = ProactiveStore(file).load()
            assertEquals(state, reloaded)
            val normalized = ProactiveEngine.normalizeOnLoad(reloaded, now)
            assertEquals(state, normalized)
        } finally {
            dir.deleteRecursively()
        }
    }
}
