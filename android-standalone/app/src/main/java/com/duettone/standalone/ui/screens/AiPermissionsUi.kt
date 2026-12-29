package com.duettone.standalone.ui.screens

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.duettone.standalone.data.AiPermissionManager
import com.duettone.standalone.data.AndroidPermKind
import com.duettone.standalone.data.ApprovalDecision
import com.duettone.standalone.data.BridgeApprovalRequest
import com.duettone.standalone.data.PermissionRisk
import com.duettone.standalone.data.StandaloneRuntime
import com.duettone.standalone.shizuku.ShizukuBridge
import com.duettone.standalone.ui.theme.AmberWarn
import com.duettone.standalone.ui.theme.CoralError
import com.duettone.standalone.ui.theme.EmeraldOk
import com.duettone.standalone.ui.theme.MonoFontFamily

private fun riskColor(risk: PermissionRisk): Color = when (risk) {
    PermissionRisk.SAFE -> EmeraldOk
    PermissionRisk.MEDIUM -> AmberWarn
    PermissionRisk.HIGH -> CoralError
}

/**
 * Live two-option approval card shown only when the AI actually requests an Android
 * Bridge capability. "Allow" approves the action for the current chat session and,
 * when needed, triggers the required Android OS permission prompt/settings screen.
 * "Not now" denies this request.
 */
@Composable
fun BridgeApprovalModal(
    req: BridgeApprovalRequest,
    onDecide: (ApprovalDecision) -> Unit,
) {
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnDecide by rememberUpdatedState(onDecide)
    val cap = req.capability
    val accent = riskColor(cap.risk)

    var osGranted by remember(req.id) {
        mutableStateOf(AiPermissionManager.hasSystemPermission(ctx, cap))
    }
    var waitingForOs by remember(req.id) { mutableStateOf(false) }
    var launchedSettings by remember(req.id) { mutableStateOf(false) }
    var osDeniedHint by remember(req.id) { mutableStateOf(false) }
    val needsOsPermission = cap.androidPermKind != AndroidPermKind.NONE && !osGranted

    val runtimePermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        waitingForOs = false
        osGranted = granted
        if (granted) {
            currentOnDecide(ApprovalDecision.ALLOW_SESSION)
        } else {
            osDeniedHint = true
            currentOnDecide(ApprovalDecision.DENY)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val granted = AiPermissionManager.hasSystemPermission(ctx, cap)
                osGranted = granted
                if (launchedSettings) {
                    launchedSettings = false
                    waitingForOs = false
                    if (granted) {
                        currentOnDecide(ApprovalDecision.ALLOW_SESSION)
                    } else {
                        osDeniedHint = true
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val onAllow: () -> Unit = {
        if (!waitingForOs) {
            when {
                osGranted || cap.androidPermKind == AndroidPermKind.NONE -> {
                    currentOnDecide(ApprovalDecision.ALLOW_SESSION)
                }
                cap.androidPermKind == AndroidPermKind.RUNTIME -> {
                    val perm = cap.androidPermName
                    if (perm == null) {
                        currentOnDecide(ApprovalDecision.ALLOW_SESSION)
                    } else {
                        osDeniedHint = false
                        waitingForOs = true
                        runtimePermLauncher.launch(perm)
                    }
                }
                cap.androidPermKind == AndroidPermKind.SHIZUKU -> {
                    if (ShizukuBridge.isBinderAlive()) {
                        osDeniedHint = false
                        waitingForOs = true
                        ShizukuBridge.requestPermission { granted ->
                            waitingForOs = false
                            osGranted = granted
                            if (granted) {
                                currentOnDecide(ApprovalDecision.ALLOW_SESSION)
                            } else {
                                osDeniedHint = true
                                currentOnDecide(ApprovalDecision.DENY)
                            }
                        }
                    } else {
                        val opened = ShizukuBridge.openManagerApp(ctx)
                        Toast.makeText(
                            ctx,
                            if (opened) "Start Shizuku, then ask again" else "Install Shizuku or Shizuku+ first",
                            Toast.LENGTH_LONG,
                        ).show()
                        currentOnDecide(ApprovalDecision.DENY)
                    }
                }
                else -> {
                    osDeniedHint = false
                    launchedSettings = true
                    waitingForOs = true
                    val opened = runCatching {
                        ctx.startActivity(AiPermissionManager.buildSpecialSettingsIntent(ctx, cap))
                        true
                    }.getOrDefault(false)
                    if (!opened) {
                        launchedSettings = false
                        waitingForOs = false
                        osDeniedHint = true
                        Toast.makeText(ctx, "Unable to open Android Settings", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    PickerModalDialog(
        title = "Approval Required",
        badge = cap.risk.label,
        dismissOnClickOutside = false,
        onDismiss = { if (!waitingForOs) currentOnDecide(ApprovalDecision.DENY) },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    color = accent.copy(alpha = 0.16f),
                    shape = CircleShape,
                    modifier = Modifier.size(34.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Shield, null, tint = accent, modifier = Modifier.size(18.dp))
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = req.actionTitle,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                    )
                    Text(
                        text = cap.title,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.primary,
                    )
                }
            }

            if (req.targetDetail.isNotBlank()) {
                Text(
                    text = req.targetDetail,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
                    color = colors.onSurface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.background)
                        .border(1.dp, colors.outline, RoundedCornerShape(12.dp))
                        .padding(12.dp),
                )
            }

            if (needsOsPermission) {
                Surface(
                    color = AmberWarn.copy(alpha = 0.12f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, AmberWarn.copy(alpha = 0.4f), RoundedCornerShape(12.dp)),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = cap.onboardingMessage.ifBlank {
                                "Android needs your permission before AI can do this."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurface,
                        )
                        Text(
                            text = if (osDeniedHint) {
                                "Permission not granted yet. Tap Allow to try again."
                            } else {
                                "Tap Allow to continue to the Android permission prompt."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = if (osDeniedHint) CoralError else AmberWarn,
                        )
                    }
                }
            }

            Text(
                text = "You approve sensitive actions before AI can act. Allowing applies to this chat session.",
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = { if (!waitingForOs) currentOnDecide(ApprovalDecision.DENY) },
                enabled = !waitingForOs,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(20.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = CoralError),
            ) { Text("Not now", maxLines = 1) }

            Button(
                onClick = onAllow,
                enabled = !waitingForOs,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(20.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.primary,
                    contentColor = Color.White,
                ),
            ) { Text("Allow", maxLines = 1) }
        }
    }
}

/**
 * Editable modal for the user's custom AI instructions in /root/.config/opencode/AGENTS.md,
 * plus a collapsible read-only preview of the auto-synced environment & permissions block.
 */
@Composable
fun AiPromptEditorModal(
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val runtime = remember { StandaloneRuntime(ctx.applicationContext) }

    var customPrompt by remember { mutableStateOf(runtime.readUserCustomInstructions()) }
    val managedPreview = remember { runtime.getManagedAgentsBlock() }
    var showManagedPreview by remember { mutableStateOf(false) }

    PickerModalDialog(
        title = "AI Instructions (AGENTS.md)",
        badge = "Global Prompt",
        onDismiss = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "Loaded automatically by OpenCode at the start of every chat session. Your custom instructions stay preserved across app updates.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )

            OutlinedTextField(
                value = customPrompt,
                onValueChange = { customPrompt = it },
                label = { Text("Custom Instructions") },
                placeholder = { Text("e.g., Always reply in Banglish, prefer concise explanations, ask before running destructive commands...") },
                minLines = 6,
                maxLines = 12,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            )

            Surface(
                color = colors.surfaceVariant,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, colors.outline, RoundedCornerShape(12.dp))
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { showManagedPreview = !showManagedPreview },
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Auto-Synced Environment & Permissions",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onSurface,
                        )
                        Icon(
                            imageVector = if (showManagedPreview) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null,
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    if (showManagedPreview) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = managedPreview,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
                            color = colors.onSurfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 220.dp)
                                .verticalScroll(rememberScrollState())
                                .clip(RoundedCornerShape(8.dp))
                                .background(colors.background)
                                .padding(10.dp),
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = { customPrompt = "" },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(18.dp),
            ) { Text("Reset Custom") }

            Button(
                onClick = {
                    runtime.writeUserCustomInstructions(customPrompt)
                    onSaved("Saved AGENTS.md instructions")
                    onDismiss()
                },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(18.dp),
            ) { Text("Save") }
        }
    }
}
