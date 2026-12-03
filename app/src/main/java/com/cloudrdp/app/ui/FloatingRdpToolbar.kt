package com.cloudrdp.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cloudrdp.input.InteractionMode
import com.cloudrdp.input.RdpMacro
import com.cloudrdp.input.RdpScancodes
import com.cloudrdp.input.StickyModifierKey
import com.cloudrdp.input.StickyModifierState
import com.cloudrdp.input.XtScancode
import kotlin.math.roundToInt

/**
 * Collapsible, edge-docking floating scancode & quick-action toolbar.
 *
 * - Collapsed: semi-transparent draggable pill snapped to the nearest screen edge.
 * - Expanded: sleek 1-row bar with Sticky Modifiers (`OFF -> ARMED -> LOCKED`),
 *   Essential Keys, Mode toggle, Keyboard, Clipboard toggle, Macros, and Disconnect.
 */
@Composable
fun FloatingRdpToolbar(
    modifierStates: Map<StickyModifierKey, StickyModifierState>,
    interactionMode: InteractionMode,
    clipboardSyncEnabled: Boolean,
    magnifierEnabled: Boolean,
    showLatencyHud: Boolean,
    isZoomed: Boolean,
    onModifierTap: (StickyModifierKey) -> Unit,
    onEssentialKeyTap: (XtScancode) -> Unit,
    onToggleInteractionMode: () -> Unit,
    onToggleKeyboard: () -> Unit,
    onToggleClipboardSync: () -> Unit,
    onToggleMagnifier: () -> Unit,
    onToggleLatencyHud: () -> Unit,
    onResetZoom: () -> Unit,
    onTriggerMacro: (RdpMacro) -> Unit,
    onDisconnect: () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var dockedRight by rememberSaveable { mutableStateOf(true) }
    var verticalFraction by rememberSaveable { mutableFloatStateOf(0.16f) }
    var macrosMenuOpen by remember { mutableStateOf(false) }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding(),
    ) {
        val density = LocalDensity.current
        val maxWidthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val maxHeightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
        val pillHeightPx = with(density) { 46.dp.toPx() }
        val usableHeightPx = (maxHeightPx - pillHeightPx).coerceAtLeast(1f)
        val yOffsetPx = (verticalFraction.coerceIn(0.02f, 0.92f) * usableHeightPx).roundToInt()

        if (!expanded) {
            val pillWidthDp = 42.dp
            val pillWidthPx = with(density) { pillWidthDp.toPx() }
            val xOffsetPx = if (dockedRight) {
                (maxWidthPx - pillWidthPx - with(density) { 6.dp.toPx() }).roundToInt()
            } else {
                with(density) { 6.dp.toPx() }.roundToInt()
            }

            var dragAccumX by remember { mutableFloatStateOf(xOffsetPx.toFloat()) }

            Surface(
                modifier = Modifier
                    .offset { IntOffset(xOffsetPx, yOffsetPx) }
                    .width(pillWidthDp)
                    .height(44.dp)
                    .pointerInput(maxWidthPx, usableHeightPx) {
                        detectDragGestures(
                            onDragStart = {
                                dragAccumX = xOffsetPx.toFloat()
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                dragAccumX += dragAmount.x
                                verticalFraction =
                                    ((verticalFraction * usableHeightPx + dragAmount.y) / usableHeightPx)
                                        .coerceIn(0.02f, 0.92f)
                            },
                            onDragEnd = {
                                dockedRight = (dragAccumX + pillWidthPx * 0.5f) >= (maxWidthPx * 0.5f)
                            },
                        )
                    }
                    .clickable { expanded = true },
                shape = CircleShape,
                color = Color(0xBF0F172A),
                border = BorderStroke(1.dp, Color(0x6638BDF8)),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    val activeMods = modifierStates.values.count { it.isActive }
                    Text(
                        text = if (activeMods > 0) "•$activeMods" else "⌘",
                        color = if (activeMods > 0) Color(0xFFFBBF24) else Color(0xFF38BDF8),
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                    )
                }
            }
        } else {
            Surface(
                modifier = Modifier
                    .offset { IntOffset(0, yOffsetPx) }
                    .padding(horizontal = 8.dp)
                    .pointerInput(usableHeightPx) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            verticalFraction =
                                ((verticalFraction * usableHeightPx + dragAmount.y) / usableHeightPx)
                                    .coerceIn(0.02f, 0.92f)
                        }
                    },
                shape = RoundedCornerShape(22.dp),
                color = Color(0xD90B1220),
                border = BorderStroke(1.dp, Color(0x4D38BDF8)),
            ) {
                Row(
                    modifier = Modifier
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ToolbarChip(
                        label = "✕",
                        textColor = Color(0xFF94A3B8),
                        onClick = { expanded = false },
                    )

                    // 1. Sticky Modifiers: Ctrl, Alt, Win, Shift (OFF -> ARMED -> LOCKED)
                    StickyModifierKey.entries.forEach { mod ->
                        val state = modifierStates[mod] ?: StickyModifierState.OFF
                        StickyModifierChip(
                            label = mod.label,
                            state = state,
                            onClick = { onModifierTap(mod) },
                        )
                    }

                    ToolbarDivider()

                    // 2. Essential Keys: Esc, Tab, Arrows (Left/Up/Down/Right), Del
                    ToolbarChip("Esc", onClick = { onEssentialKeyTap(RdpScancodes.ESC) })
                    ToolbarChip("Tab", onClick = { onEssentialKeyTap(RdpScancodes.TAB) })
                    ToolbarChip("←", onClick = { onEssentialKeyTap(RdpScancodes.LEFT) })
                    ToolbarChip("↑", onClick = { onEssentialKeyTap(RdpScancodes.UP) })
                    ToolbarChip("↓", onClick = { onEssentialKeyTap(RdpScancodes.DOWN) })
                    ToolbarChip("→", onClick = { onEssentialKeyTap(RdpScancodes.RIGHT) })
                    ToolbarChip("Del", onClick = { onEssentialKeyTap(RdpScancodes.DELETE) })

                    ToolbarDivider()

                    // 3. Quick Actions
                    ToolbarChip(
                        label = if (interactionMode == InteractionMode.TRACKPAD) "Pad" else "Touch",
                        textColor = Color(0xFF38BDF8),
                        active = interactionMode == InteractionMode.DIRECT_TOUCH,
                        onClick = onToggleInteractionMode,
                    )
                    ToolbarChip(
                        label = "Kbd",
                        textColor = Color(0xFF38BDF8),
                        onClick = onToggleKeyboard,
                    )
                    ToolbarChip(
                        label = if (clipboardSyncEnabled) "Clip:ON" else "Clip:OFF",
                        textColor = if (clipboardSyncEnabled) Color(0xFF22D3EE) else Color(0xFF94A3B8),
                        active = clipboardSyncEnabled,
                        onClick = onToggleClipboardSync,
                    )

                    if (isZoomed) {
                        ToolbarChip(
                            label = "1.0x",
                            textColor = Color(0xFFFBBF24),
                            onClick = onResetZoom,
                        )
                    }

                    // Macros menu button
                    Box {
                        ToolbarChip(
                            label = "Macros ▾",
                            textColor = Color(0xFFA78BFA),
                            onClick = { macrosMenuOpen = true },
                        )
                        DropdownMenu(
                            expanded = macrosMenuOpen,
                            onDismissRequest = { macrosMenuOpen = false },
                        ) {
                            RdpMacro.entries.forEach { macro ->
                                DropdownMenuItem(
                                    text = { Text(macro.label, fontFamily = FontFamily.Monospace) },
                                    onClick = {
                                        macrosMenuOpen = false
                                        onTriggerMacro(macro)
                                    },
                                )
                            }
                        }
                    }

                    ToolbarChip(
                        label = "Loupe",
                        textColor = if (magnifierEnabled) Color(0xFF4ADE80) else Color(0xFF94A3B8),
                        active = magnifierEnabled,
                        onClick = onToggleMagnifier,
                    )
                    ToolbarChip(
                        label = "HUD",
                        textColor = if (showLatencyHud) Color(0xFF4ADE80) else Color(0xFF94A3B8),
                        active = showLatencyHud,
                        onClick = onToggleLatencyHud,
                    )
                    ToolbarChip(
                        label = "Disconnect",
                        textColor = Color(0xFFF87171),
                        onClick = onDisconnect,
                    )
                }
            }
        }
    }
}

@Composable
private fun StickyModifierChip(
    label: String,
    state: StickyModifierState,
    onClick: () -> Unit,
) {
    val bgColor = when (state) {
        StickyModifierState.OFF -> Color(0xFF1E293B)
        StickyModifierState.ARMED -> Color(0xFF0284C7)
        StickyModifierState.LOCKED -> Color(0xFFD97706)
    }
    val borderColor = when (state) {
        StickyModifierState.OFF -> Color(0x3394A3B8)
        StickyModifierState.ARMED -> Color(0xFF38BDF8)
        StickyModifierState.LOCKED -> Color(0xFFFBBF24)
    }
    val displayText = when (state) {
        StickyModifierState.OFF -> label
        StickyModifierState.ARMED -> "$label•"
        StickyModifierState.LOCKED -> "$label🔒"
    }

    Box(
        modifier = Modifier
            .height(34.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bgColor)
            .border(1.dp, borderColor, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = displayText,
            color = Color.White,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = if (state.isActive) FontWeight.Bold else FontWeight.Medium,
        )
    }
}

@Composable
private fun ToolbarChip(
    label: String,
    textColor: Color = Color(0xFFE2E8F0),
    active: Boolean = false,
    onClick: () -> Unit,
) {
    val bg = if (active) Color(0x3338BDF8) else Color(0xFF1E293B)
    Box(
        modifier = Modifier
            .height(34.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(PaddingValues(horizontal = 10.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = textColor,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun ToolbarDivider() {
    Box(
        modifier = Modifier
            .width(1.dp)
            .height(22.dp)
            .background(Color(0x4094A3B8)),
    )
}
