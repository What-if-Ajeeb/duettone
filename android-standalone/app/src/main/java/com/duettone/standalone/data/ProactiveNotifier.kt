package com.duettone.standalone.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.duettone.standalone.MainActivity
import com.duettone.standalone.R

/**
 * Posts user-facing proactive notifications that require an explicit decision:
 *  - approval cards with Approve / Deny actions for allowlisted safe tools
 *  - digest summary notifications for queued non-urgent items
 *
 * No tool ever runs from a notification unless the user taps Approve (or approves
 * in Settings); everything else lives in persisted [ProactiveState].
 */
object ProactiveNotifier {

    private const val CHANNEL_ID = "opencode_automation_v1"
    private val DIGEST_NOTIF_ID = "proactive_digest".hashCode()

    fun approvalNotificationId(approvalId: String): Int =
        "proactive_approval_$approvalId".hashCode()

    private fun ensureChannel(nm: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Reminders & Automations",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "Scheduled tasks, reminders, heartbeat alerts, approvals, and digests"
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun openAppIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            "proactive_open_app".hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun postApprovalNeeded(context: Context, approval: ProactiveApproval) {
        val appCtx = context.applicationContext
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureChannel(nm)
        val notifId = approvalNotificationId(approval.id)
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        val approveIntent = Intent(appCtx, ProactiveActionReceiver::class.java).apply {
            action = ProactiveManager.ACTION_APPROVE
            putExtra(ProactiveManager.EXTRA_APPROVAL_ID, approval.id)
            putExtra(ProactiveManager.EXTRA_NOTIF_ID, notifId)
        }
        val denyIntent = Intent(appCtx, ProactiveActionReceiver::class.java).apply {
            action = ProactiveManager.ACTION_DENY
            putExtra(ProactiveManager.EXTRA_APPROVAL_ID, approval.id)
            putExtra(ProactiveManager.EXTRA_NOTIF_ID, notifId)
        }
        val approvePi = PendingIntent.getBroadcast(
            appCtx,
            notifId * 31 + 11,
            approveIntent,
            piFlags,
        )
        val denyPi = PendingIntent.getBroadcast(
            appCtx,
            notifId * 31 + 12,
            denyIntent,
            piFlags,
        )

        val actionsText = approval.actions.joinToString("\n") { action ->
            "• ${action.tool}: ${action.summary}"
        }
        val body = buildString {
            appendLine(approval.summary)
            if (approval.reason.isNotBlank()) {
                appendLine("Reason: ${approval.reason.take(200)}")
            }
            if (actionsText.isNotBlank()) append(actionsText)
        }.trim().take(1500)

        val notif = NotificationCompat.Builder(appCtx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_duettone)
            .setContentTitle("Approval needed")
            .setContentText(approval.summary.take(140))
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openAppIntent(appCtx))
            .addAction(0, "Approve", approvePi)
            .addAction(0, "Deny", denyPi)
            .build()
        runCatching { nm.notify(notifId, notif) }
    }

    fun cancelApproval(context: Context, approvalId: String) {
        val nm = context.applicationContext
            .getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.cancel(approvalNotificationId(approvalId)) }
    }

    fun postDigest(context: Context, items: List<ProactiveDigestItem>) {
        if (items.isEmpty()) return
        val appCtx = context.applicationContext
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureChannel(nm)
        val shown = items.takeLast(8)
        val body = buildString {
            shown.forEach { item ->
                val msg = item.message.replace('\n', ' ').trim().take(220)
                if (msg.isNotBlank() && msg != item.title) {
                    appendLine("• ${item.title}: $msg")
                } else {
                    appendLine("• ${item.title}")
                }
            }
            if (items.size > shown.size) {
                append("…and ${items.size - shown.size} more")
            }
        }.trim().take(3000)
        val notif = NotificationCompat.Builder(appCtx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_duettone)
            .setContentTitle("DuetTone Digest (${items.size})")
            .setContentText(shown.firstOrNull()?.title?.take(140).orEmpty())
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openAppIntent(appCtx))
            .build()
        runCatching { nm.notify(DIGEST_NOTIF_ID, notif) }
    }
}
