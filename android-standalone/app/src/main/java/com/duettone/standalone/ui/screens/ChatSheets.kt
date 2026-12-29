package com.duettone.standalone.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.duettone.standalone.data.ChatPart
import com.duettone.standalone.ui.components.DiffViewMode
import com.duettone.standalone.ui.components.OpenCodeDiffView
import com.duettone.standalone.ui.theme.AmberWarn
import com.duettone.standalone.ui.theme.CoralError
import com.duettone.standalone.ui.theme.EmeraldOk
import com.duettone.standalone.ui.theme.MonoFontFamily
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json

private fun toolFullTitle(tool: ChatPart.ToolCall): String {
    val description = tool.inputFields
        .firstOrNull { it.key == "description" }
        ?.value
        ?.trim()
        ?.takeIf { it.isNotBlank() }
    if (description != null) return description
    val preview = extractToolPreview(tool.name, tool.inputSummary)
    return preview?.takeIf { it.isNotBlank() } ?: tool.name
}

internal fun toolSummaryTitle(tool: ChatPart.ToolCall): String {
    val full = toolFullTitle(tool)
    return if (full.length > 120) full.take(117).trimEnd() + "…" else full
}

private fun toolIcon(tool: ChatPart.ToolCall): ImageVector {
    val lower = tool.name.lowercase()
    return if ("bash" in lower || "shell" in lower || "exec" in lower) {
        Icons.Rounded.Terminal
    } else {
        Icons.Rounded.Build
    }
}

private fun toolIsRunning(tool: ChatPart.ToolCall): Boolean =
    tool.status == "running" || tool.status == "streaming"

private fun toolStatusColor(tool: ChatPart.ToolCall): Color = when (tool.status) {
    "completed" -> EmeraldOk
    "error" -> CoralError
    else -> AmberWarn
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SummaryBottomSheet(
    steps: List<ChatPart>,
    onDismiss: () -> Unit,
    onOpenSubagentSession: ((String) -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selectedTool by remember(steps) { mutableStateOf<ChatPart.ToolCall?>(null) }
    var expandedReasoningIndex by remember(steps) { mutableIntStateOf(-1) }
    val visibleSteps = remember(steps) {
        steps.filter { part ->
            part is ChatPart.ToolCall || (part is ChatPart.Reasoning && part.text.isNotBlank())
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.surface,
        contentColor = colors.onSurface,
        shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp),
        dragHandle = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp, bottom = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .width(40.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(99.dp))
                        .background(colors.outline.copy(alpha = 0.55f)),
                )
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                if (selectedTool == null) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .size(40.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Close summary",
                            tint = colors.onSurface,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .size(40.dp)
                            .clip(CircleShape)
                            .clickable { selectedTool = null },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back to summary",
                            tint = colors.onSurface,
                            modifier = Modifier.size(21.dp),
                        )
                    }
                }
                Text(
                    text = if (selectedTool == null) "Summary" else "Tool details",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = colors.onSurface,
                    modifier = Modifier.align(Alignment.Center),
                )
                if (selectedTool != null) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .size(40.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Close details",
                            tint = colors.onSurface,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }

            val tool = selectedTool
            if (tool == null) {
                if (visibleSteps.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 36.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "No steps recorded for this turn.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 580.dp),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 24.dp),
                    ) {
                        itemsIndexed(visibleSteps) { idx, step ->
                            SummaryTimelineItem(
                                step = step,
                                isLast = idx == visibleSteps.lastIndex,
                                expanded = expandedReasoningIndex == idx,
                                onToggleReasoning = {
                                    expandedReasoningIndex = if (expandedReasoningIndex == idx) -1 else idx
                                },
                                onOpenTool = { selectedTool = step as ChatPart.ToolCall },
                            )
                        }
                    }
                }
            } else {
                ToolDetailContent(
                    tool = tool,
                    onOpenSubagentSession = onOpenSubagentSession,
                )
            }
        }
    }
}

@Composable
private fun SummaryTimelineItem(
    step: ChatPart,
    isLast: Boolean,
    expanded: Boolean,
    onToggleReasoning: () -> Unit,
    onOpenTool: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
    ) {
        Column(
            modifier = Modifier
                .width(32.dp)
                .fillMaxHeight(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val iconBg = when {
                step is ChatPart.ToolCall && step.status == "error" -> CoralError.copy(alpha = 0.12f)
                step is ChatPart.ToolCall && toolIsRunning(step) -> AmberWarn.copy(alpha = 0.14f)
                else -> colors.secondaryContainer
            }
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(iconBg),
                contentAlignment = Alignment.Center,
            ) {
                when (step) {
                    is ChatPart.ToolCall -> {
                        if (toolIsRunning(step)) {
                            ClaudeWaveDots(
                                color = AmberWarn,
                                dotSize = 3.5.dp,
                                spacing = 2.dp,
                                travelDistance = 1.5.dp,
                            )
                        } else {
                            Icon(
                                imageVector = if (step.status == "error") Icons.Rounded.Error else toolIcon(step),
                                contentDescription = null,
                                tint = toolStatusColor(step),
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                    is ChatPart.Reasoning -> {
                        Icon(
                            imageVector = Icons.Rounded.Schedule,
                            contentDescription = null,
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                    else -> Unit
                }
            }
            if (!isLast) {
                Box(
                    modifier = Modifier
                        .width(1.5.dp)
                        .weight(1f)
                        .padding(vertical = 3.dp)
                        .background(colors.outline.copy(alpha = 0.6f)),
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(bottom = 16.dp),
        ) {
            when (step) {
                is ChatPart.Reasoning -> {
                    val headline = remember(step.text) {
                        extractReasoningHeadline(step.text) ?: "Thinking"
                    }
                    val preview = remember(step.text) {
                        step.text.trim().replace(Regex("\\s+"), " ").take(110)
                    }
                    val chevDeg by androidx.compose.animation.core.animateFloatAsState(
                        targetValue = if (expanded) 180f else 0f,
                        animationSpec = androidx.compose.animation.core.tween(180),
                        label = "summary_reasoning_chev",
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(onClick = onToggleReasoning)
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = headline,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = colors.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!expanded && preview.isNotBlank()) {
                                Text(
                                    text = preview,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        Icon(
                            imageVector = Icons.Rounded.ExpandMore,
                            contentDescription = if (expanded) "Collapse thought" else "Expand thought",
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier
                                .size(18.dp)
                                .rotate(chevDeg),
                        )
                    }
                    if (expanded) {
                        Text(
                            text = step.text.trim(),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp, bottom = 4.dp),
                        )
                    }
                }
                is ChatPart.ToolCall -> {
                    val title = remember(step) { toolSummaryTitle(step) }
                    val duration = remember(step.durationMs) { formatToolDurationCompact(step.durationMs) }
                    val subtitle = remember(step, duration) {
                        buildList {
                            add(step.name)
                            if (!duration.isNullOrBlank()) add(duration)
                            when {
                                toolIsRunning(step) -> add("running")
                                step.status == "error" -> add("failed")
                            }
                        }.joinToString(" · ")
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(onClick = onOpenTool)
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = title,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (step.status == "error") CoralError else colors.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (subtitle.isNotBlank()) {
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (step.status == "error") CoralError.copy(alpha = 0.82f) else colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = "Open tool details",
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                else -> Unit
            }
        }
    }
}

@Composable
private fun ToolDetailContent(
    tool: ChatPart.ToolCall,
    onOpenSubagentSession: ((String) -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val requestText = remember(tool) { formatToolRequest(tool) }
    val duration = remember(tool.durationMs) { formatToolDurationCompact(tool.durationMs) }
    val isRunning = toolIsRunning(tool)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 600.dp)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(top = 8.dp, bottom = 26.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = toolFullTitle(tool),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = if (tool.status == "error") CoralError else colors.onSurface,
                modifier = Modifier.fillMaxWidth(),
            )
            val meta = buildList {
                add(tool.name)
                add(
                    when {
                        toolIsRunning(tool) -> "Running"
                        tool.status == "error" -> "Failed"
                        tool.status == "completed" -> "Completed"
                        else -> tool.status.replaceFirstChar { it.uppercase() }
                    }
                )
                if (!duration.isNullOrBlank()) add(duration)
                if (tool.fileDiffs.isNotEmpty()) {
                    val add = tool.fileDiffs.sumOf { it.additions }
                    val del = tool.fileDiffs.sumOf { it.deletions }
                    add("+$add -$del")
                }
            }.joinToString(" · ")
            Text(
                text = meta,
                style = MaterialTheme.typography.labelSmall,
                color = if (tool.status == "error") CoralError else colors.onSurfaceVariant,
            )
        }

        if (tool.fileDiffs.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Changes",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurfaceVariant,
                )
                tool.fileDiffs.forEach { fileDiff ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .border(1.dp, colors.outline.copy(alpha = 0.7f), RoundedCornerShape(12.dp)),
                    ) {
                        if (tool.fileDiffs.size > 1 || !fileDiff.displayPath.isNullOrBlank()) {
                            Text(
                                text = fileDiff.displayPath,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(colors.surfaceVariant)
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                        OpenCodeDiffView(
                            diff = fileDiff,
                            viewMode = DiffViewMode.UNIFIED,
                            initialMaxRows = 140,
                        )
                    }
                }
            }
        }

        if (requestText.isNotBlank()) {
            ToolCodeSection(
                title = "Request",
                text = requestText,
                isError = false,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!tool.error.isNullOrBlank()) {
                ToolCodeSection(
                    title = "Error",
                    text = tool.error,
                    isError = true,
                )
            }
            if (tool.outputSummary.isNotBlank()) {
                ToolCodeSection(
                    title = "Response",
                    text = tool.outputSummary,
                    isError = false,
                )
            }
            if (tool.error.isNullOrBlank() && tool.outputSummary.isBlank()) {
                Text(
                    text = if (isRunning) "Waiting for response..." else "No response output.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }

        val childSid = tool.childSessionId
        if (!childSid.isNullOrBlank() && onOpenSubagentSession != null) {
            Surface(
                color = colors.primaryContainer.copy(alpha = 0.65f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .border(1.dp, colors.primary.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                    .clickable {
                        onOpenSubagentSession(childSid)
                    },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Icon(Icons.Rounded.AutoAwesome, null, tint = colors.primary, modifier = Modifier.size(15.dp))
                    Text(
                        text = "Open subagent",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.primary,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(Icons.Rounded.ChevronRight, null, tint = colors.primary, modifier = Modifier.size(17.dp))
                }
            }
        }
    }
}

@Composable
private fun ToolCodeSection(
    title: String,
    text: String,
    isError: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (isError) CoralError else colors.onSurfaceVariant,
            )
            SheetCopyButton(text = text)
        }
        Surface(
            color = if (isError) CoralError.copy(alpha = 0.08f) else colors.surfaceVariant,
            shape = shape,
            modifier = Modifier
                .fillMaxWidth()
                .border(
                    1.dp,
                    if (isError) CoralError.copy(alpha = 0.45f) else colors.outline.copy(alpha = 0.65f),
                    shape,
                ),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                SelectionContainer {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
                        color = if (isError) CoralError else colors.onSurface,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun SheetCopyButton(text: String) {
    val clipboard = LocalClipboardManager.current
    val colors = MaterialTheme.colorScheme
    var copied by remember(text) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1500L)
            copied = false
        }
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable {
                clipboard.setText(AnnotatedString(text))
                copied = true
            }
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
            contentDescription = if (copied) "Copied" else "Copy",
            tint = if (copied) EmeraldOk else colors.onSurfaceVariant,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = if (copied) "Copied" else "Copy",
            style = MaterialTheme.typography.labelSmall,
            color = if (copied) EmeraldOk else colors.onSurfaceVariant,
        )
    }
}

private fun formatToolRequest(tool: ChatPart.ToolCall): String {
    val lower = tool.name.lowercase()
    val isShell = "bash" in lower || "shell" in lower || "exec" in lower
    if (isShell) {
        val command = tool.inputFields
            .firstOrNull { it.key == "command" || it.key == "cmd" }
            ?.value
        if (!command.isNullOrBlank()) return command
    }
    val raw = tool.inputSummary.trim()
    if (raw.startsWith("{") || raw.startsWith("[")) {
        val pretty = runCatching {
            Json { prettyPrint = true }.parseToJsonElement(raw).toString()
        }.getOrNull()
        if (!pretty.isNullOrBlank()) return pretty
    }
    if (tool.inputFields.isNotEmpty()) {
        return buildString {
            append("{\n")
            tool.inputFields.forEachIndexed { index, field ->
                append("  \"")
                append(jsonEscape(field.key))
                append("\": \"")
                append(jsonEscape(field.value))
                append("\"")
                if (index != tool.inputFields.lastIndex) append(",")
                append("\n")
            }
            append("}")
        }
    }
    return raw
}

private fun jsonEscape(value: String): String = buildString(value.length + 8) {
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(ch)
        }
    }
}
