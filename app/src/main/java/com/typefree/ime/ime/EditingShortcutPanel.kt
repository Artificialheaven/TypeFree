package com.typefree.ime.ime

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.typefree.ime.i18n.tr
import com.typefree.ime.ui.components.TypeFreeIcons
import com.typefree.ime.ui.theme.LocalTypeFreeKeyboardPalette
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 编辑快捷键 (Editing Shortcut) page — replaces the keyboard body while
 * [ImeUiState.isEditingPanelOpen] is true, mirroring the Sogou-style edit sheet:
 *
 * ```
 * ┌ (⌄ 收起) ──────────────────────────────  (收起 ⌄)
 * │ Tab │ 复制  │  ↑  │ 粘贴  │ ⌫  (长按连发)
 * │ 开头 │  ←   │ 选择 │  →   │ Del (长按连发)
 * │ 末尾 │ 全选  │  ↓  │ 剪切  │ 返回
 * └           空格                │ ↵ │ 收起
 * ```
 *
 * The caret arrows (←/→/↑/↓) repeat while held; 选择 toggles a local selection mode in which
 * ←/→ extend the selection instead of moving the caret. Every other key is dispatched as an
 * [ImeUiAction.RunEditCommand] (or the existing Backspace / InsertSpace / EnterOrNewline
 * actions) so the page stays a dumb view and the actual editor manipulation lives in
 * `TypingController` + `core`'s `EditorSelectionPlanner`.
 */
@Composable
fun EditingShortcutPanel(
    onClose: () -> Unit,
    onHideKeyboard: () -> Unit,
    onAction: (ImeUiAction) -> Unit,
    modifier: Modifier = Modifier
) {
    val metrics = LocalKeyboardMetrics.current
    val palette = LocalTypeFreeKeyboardPalette.current
    val haptics = LocalHapticFeedback.current
    val s = metrics.elementScale
    var selectionMode by remember { mutableStateOf(false) }

    fun fire(command: EditCommand) {
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onAction(ImeUiAction.RunEditCommand(command))
    }

    fun tap(action: ImeUiAction) {
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onAction(action)
    }

    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy((5f * s).dp)
    ) {
        // ---------- Header: title + 选择中 badge + 收起 ----------
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height((26f * s).dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .height((22f * s).dp)
                    .clip(RoundedCornerShape(11f * s))
                    .background(palette.keyCapSecondaryBg)
                    .clickable {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onClose()
                    }
                    .padding(horizontal = (8f * s).dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy((2f * s).dp)
            ) {
                Icon(
                    imageVector = TypeFreeIcons.ChevronDown,
                    contentDescription = null,
                    tint = palette.keyTextMuted,
                    modifier = Modifier.size((11f * s).dp)
                )
                Text(
                    text = tr("收起", "Close", "收起"),
                    color = palette.keyTextMuted,
                    fontSize = (10f * s).sp,
                    maxLines = 1
                )
            }
            Spacer(modifier = Modifier.size((6f * s).dp))
            if (selectionMode) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(palette.capsuleSelectedBg)
                        .padding(horizontal = (7f * s).dp, vertical = (1f * s).dp)
                ) {
                    Text(
                        text = tr("选择中", "Selecting", "選擇中"),
                        color = palette.keyTextMuted,
                        fontSize = (9.5f * s).sp,
                        maxLines = 1
                    )
                }
            }
            Spacer(modifier = Modifier.weight(1f))
            Row(
                modifier = Modifier
                    .height((22f * s).dp)
                    .clip(RoundedCornerShape(11f * s))
                    .background(palette.keyCapSecondaryBg)
                    .clickable {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onClose()
                    }
                    .padding(horizontal = (8f * s).dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy((2f * s).dp)
            ) {
                Text(
                    text = tr("收起", "Close", "收起"),
                    color = palette.keyTextMuted,
                    fontSize = (10f * s).sp,
                    maxLines = 1
                )
                Icon(
                    imageVector = TypeFreeIcons.ChevronDown,
                    contentDescription = null,
                    tint = palette.keyTextMuted,
                    modifier = Modifier.size((11f * s).dp)
                )
            }
        }

        // ---------- 15-key grid (5 columns x 3 rows) ----------
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            verticalArrangement = Arrangement.spacedBy((5f * s).dp)
        ) {
            ShortcutKeyRow {
                EditingShortcutKey(
                    label = "Tab",
                    modifier = Modifier.weight(1f).fillMaxHeight()
                ) { fire(EditCommand.TAB) }
                EditingShortcutKey(
                    label = tr("复制", "Copy", "複製"),
                    modifier = Modifier.weight(1f).fillMaxHeight()
                ) { fire(EditCommand.COPY) }
                EditingShortcutKey(
                    label = "↑",
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    repeatable = true
                ) { fire(EditCommand.MOVE_LINE_UP) }
                EditingShortcutKey(
                    label = tr("粘贴", "Paste", "粘貼"),
                    modifier = Modifier.weight(1f).fillMaxHeight()
                ) { fire(EditCommand.PASTE) }
                EditingShortcutKey(
                    label = "⌫",
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    repeatable = true
                ) { tap(ImeUiAction.Backspace) }
            }

            ShortcutKeyRow {
                EditingShortcutKey(
                    label = tr("开头", "Start", "開頭"),
                    modifier = Modifier.weight(1f).fillMaxHeight()
                ) { fire(EditCommand.MOVE_TO_START) }
                EditingShortcutKey(
                    label = "←",
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    repeatable = true
                ) {
                    if (selectionMode) {
                        fire(EditCommand.EXTEND_SELECTION_LEFT)
                    } else {
                        tap(ImeUiAction.MoveCursorByChars(-1))
                    }
                }
                EditingShortcutKey(
                    label = tr("选择", "Select", "選擇"),
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    isActive = selectionMode
                ) {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    selectionMode = !selectionMode
                }
                EditingShortcutKey(
                    label = "→",
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    repeatable = true
                ) {
                    if (selectionMode) {
                        fire(EditCommand.EXTEND_SELECTION_RIGHT)
                    } else {
                        tap(ImeUiAction.MoveCursorByChars(1))
                    }
                }
                EditingShortcutKey(
                    label = "Del",
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    repeatable = true
                ) { fire(EditCommand.DELETE_FORWARD) }
            }

            ShortcutKeyRow {
                EditingShortcutKey(
                    label = tr("末尾", "End", "末尾"),
                    modifier = Modifier.weight(1f).fillMaxHeight()
                ) { fire(EditCommand.MOVE_TO_END) }
                EditingShortcutKey(
                    label = tr("全选", "All", "全選"),
                    modifier = Modifier.weight(1f).fillMaxHeight()
                ) { fire(EditCommand.SELECT_ALL) }
                EditingShortcutKey(
                    label = "↓",
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    repeatable = true
                ) { fire(EditCommand.MOVE_LINE_DOWN) }
                EditingShortcutKey(
                    label = tr("剪切", "Cut", "剪切"),
                    modifier = Modifier.weight(1f).fillMaxHeight()
                ) { fire(EditCommand.CUT) }
                EditingShortcutKey(
                    label = tr("返回", "Back", "返回"),
                    modifier = Modifier.weight(1f).fillMaxHeight()
                ) { onClose() }
            }
        }

        // ---------- Bottom utility row: 空格 / ↵ / 收起 ----------
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height((36f * s).dp),
            horizontalArrangement = Arrangement.spacedBy((5f * s).dp)
        ) {
            EditingShortcutKey(
                label = tr("空格", "Space", "空格"),
                modifier = Modifier.weight(2.4f).fillMaxHeight()
            ) { tap(ImeUiAction.InsertSpace) }
            EditingShortcutKey(
                label = "↵",
                modifier = Modifier.weight(1.2f).fillMaxHeight()
            ) { tap(ImeUiAction.EnterOrNewline) }
            EditingShortcutKey(
                label = tr("收起", "Hide", "收起"),
                modifier = Modifier.weight(1.2f).fillMaxHeight()
            ) { onHideKeyboard() }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.ShortcutKeyRow(
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit
) {
    val s = LocalKeyboardMetrics.current.elementScale
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f),
        horizontalArrangement = Arrangement.spacedBy((5f * s).dp),
        content = content
    )
}

/**
 * One editing key cap. When [repeatable] is true the key fires on press and keeps firing while
 * held (initial 360ms delay, then every 55ms) — used by ⌫, ←, →, ↑, ↓ and Del.
 */
@Composable
private fun EditingShortcutKey(
    label: String,
    modifier: Modifier = Modifier,
    isActive: Boolean = false,
    repeatable: Boolean = false,
    onPress: () -> Unit
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val metrics = LocalKeyboardMetrics.current
    val haptics = LocalHapticFeedback.current
    val s = metrics.elementScale
    val shape = RoundedCornerShape((9f * s).dp)
    val background = if (isActive) palette.primaryMicSolid else palette.keyCapBg
    val contentColor = if (isActive) palette.onPrimaryMic else palette.keyTextPrimary

    val interactionModifier = if (repeatable) {
        Modifier.pointerInput(onPress) {
            coroutineScope {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onPress()
                    val repeater = launch {
                        delay(REPEAT_INITIAL_DELAY_MS)
                        while (this.isActive) {
                            onPress()
                            delay(REPEAT_INTERVAL_MS)
                        }
                    }
                    try {
                        var pressed = true
                        while (pressed) {
                            pressed = awaitPointerEvent().changes.any { it.pressed }
                        }
                    } finally {
                        repeater.cancel()
                    }
                }
            }
        }
    } else {
        Modifier.clickable(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onPress()
            }
        )
    }

    Box(
        modifier = modifier
            .clip(shape)
            .background(background)
            .border(1.dp, if (isActive) Color.Transparent else palette.keyBorder, shape)
            .then(interactionModifier),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = contentColor,
            fontSize = (12.5f * s).sp,
            fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
            textAlign = TextAlign.Center,
            maxLines = 1
        )
    }
}

private const val REPEAT_INITIAL_DELAY_MS = 360L
private const val REPEAT_INTERVAL_MS = 55L
