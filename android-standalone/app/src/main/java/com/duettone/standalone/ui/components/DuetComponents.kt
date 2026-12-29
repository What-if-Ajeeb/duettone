package com.duettone.standalone.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Shared layout constants for the warm DuetTone visual system. */
val DuetSidebarWidth: Dp = 300.dp
val DuetPageMaxWidth: Dp = 900.dp
val DuetChatMaxWidth: Dp = 920.dp
val ExpandedLayoutMinWidth: Int = 840

/** True on tablets / large foldables in landscape (Material expanded breakpoint). */
@Composable
fun rememberDuetExpandedLayout(): Boolean =
    LocalConfiguration.current.screenWidthDp >= ExpandedLayoutMinWidth

/**
 * Centers page content on wide screens (tablets / landscape) while keeping the
 * same full-bleed background and insets on phones. Content stays a normal
 * ColumnScope, so existing weight()/fillMaxSize() layouts keep working.
 */
@Composable
fun DuetCenteredPage(
    modifier: Modifier = Modifier,
    maxWidth: Dp = DuetPageMaxWidth,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .then(modifier),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .widthIn(max = maxWidth)
                .fillMaxWidth(),
            content = content,
        )
    }
}
