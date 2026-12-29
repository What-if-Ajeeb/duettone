package com.duettone.standalone.data

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Handles inline actions on proactive alert notifications:
 *  - Snooze: persist a per-trigger snooze window
 *  - Mute this trigger: persist a per-trigger mute
 *  - Dismissed: record feedback metric when the user swipes the notification away
 */
class ProactiveActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val appCtx = context.applicationContext
        val triggerKey = intent.getStringExtra(ProactiveManager.EXTRA_TRIGGER_KEY).orEmpty()
        val notifId = intent.getIntExtra(ProactiveManager.EXTRA_NOTIF_ID, 0)

        ProactiveManager.init(appCtx)
        when (action) {
            ProactiveManager.ACTION_SNOOZE -> {
                ProactiveManager.snooze(appCtx, triggerKey)
                cancelNotification(appCtx, notifId)
            }
            ProactiveManager.ACTION_MUTE -> {
                ProactiveManager.mute(appCtx, triggerKey)
                cancelNotification(appCtx, notifId)
            }
            ProactiveManager.ACTION_DISMISS -> {
                ProactiveManager.recordDismissed(appCtx)
            }
            ProactiveManager.ACTION_APPROVE -> {
                val approvalId = intent.getStringExtra(ProactiveManager.EXTRA_APPROVAL_ID).orEmpty()
                if (approvalId.isNotBlank()) {
                    runCatching { ProactiveManager.approveApproval(appCtx, approvalId) }
                }
                cancelNotification(appCtx, notifId)
            }
            ProactiveManager.ACTION_DENY -> {
                val approvalId = intent.getStringExtra(ProactiveManager.EXTRA_APPROVAL_ID).orEmpty()
                if (approvalId.isNotBlank()) {
                    runCatching { ProactiveManager.denyApproval(appCtx, approvalId) }
                }
                cancelNotification(appCtx, notifId)
            }
        }
    }

    private fun cancelNotification(context: Context, notifId: Int) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.cancel(notifId) }
    }
}
