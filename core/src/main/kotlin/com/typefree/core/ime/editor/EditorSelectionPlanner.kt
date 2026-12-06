package com.typefree.core.ime.editor

/**
 * Pure (JVM-testable) selection arithmetic behind the 编辑快捷键 (Editing Shortcut) page.
 *
 * The Android host only lets the IME mutate an editor through
 * `InputConnection.setSelection(start, end)`, so every button on the editing page funnels its
 * intent through these helpers first. Keeping the math here (instead of inside
 * `TypingController`) makes the tricky clamping / anchor / extension cases unit-testable in
 * `:core:test` without an emulator, and keeps the controller a thin Android adapter.
 *
 * All offsets are character offsets in the host editor text, clamped into `0..editorLength`.
 * A collapsed selection means `anchor == caret`.
 */
object EditorSelectionPlanner {

    /** Normalized selection snapshot: [start] <= [end]. */
    data class EditorSelection(val anchor: Int, val caret: Int) {
        val start: Int get() = minOf(anchor, caret)
        val end: Int get() = maxOf(anchor, caret)
        val isCollapsed: Boolean get() = anchor == caret
        val length: Int get() = end - start

        /** Range that keeps a valid (start <= end) ordering for [android.view.inputmethod.InputConnection.setSelection]. */
        fun normalized(): EditorSelection = EditorSelection(start, end)
    }

    /** Clamp an offset into the editor bounds. */
    fun clamp(offset: Int, editorLength: Int): Int = offset.coerceIn(0, editorLength.coerceAtLeast(0))

    /**
     * Build a snapshot from the host's `getSelectionStart()/getSelectionEnd()` pair (-1 when the
     * host provides no selection info, in which case the caret falls back to the end of the text).
     */
    fun fromSelection(selectionStart: Int, selectionEnd: Int, editorLength: Int): EditorSelection {
        if (selectionStart < 0 || selectionEnd < 0) {
            val end = clamp(editorLength, editorLength)
            return EditorSelection(end, end)
        }
        return EditorSelection(clamp(selectionStart, editorLength), clamp(selectionEnd, editorLength))
    }

    /** Caret position for a host selection pair. */
    fun caretOf(selectionStart: Int, selectionEnd: Int, editorLength: Int): Int =
        fromSelection(selectionStart, selectionEnd, editorLength).caret

    /**
     * Anchor captured when entering 选择 (selection) mode: the collapsed caret, or the selection
     * start when the host already reports an active selection.
     */
    fun anchorOf(selectionStart: Int, selectionEnd: Int, editorLength: Int): Int {
        val selection = fromSelection(selectionStart, selectionEnd, editorLength)
        return if (selection.isCollapsed) selection.caret else selection.start
    }

    /** 开头 / 末尾 — a collapsed caret at the boundary. */
    fun moveCaretTo(editorLength: Int, toEnd: Boolean): EditorSelection {
        val target = if (toEnd) clamp(editorLength, editorLength) else 0
        return EditorSelection(target, target)
    }

    /** 全选 — full-range selection. */
    fun selectAll(editorLength: Int): EditorSelection = EditorSelection(0, clamp(editorLength, editorLength))

    /**
     * 选择模式 ←/→ — move the caret by [delta] while pinning the anchor, extending the selection.
     * When [current] is collapsed the anchor becomes the old caret.
     */
    fun extendSelection(current: EditorSelection, delta: Int, editorLength: Int): EditorSelection {
        val anchor = if (current.isCollapsed) current.caret else current.anchor
        val nextCaret = clamp(current.caret + delta, editorLength)
        return EditorSelection(anchor, nextCaret)
    }

    /** Plain ←/→ — collapse to a single caret moved by [delta]. */
    fun moveCaret(current: EditorSelection, delta: Int, editorLength: Int): EditorSelection {
        val target = clamp(current.caret + delta, editorLength)
        return EditorSelection(target, target)
    }

    /**
     * 删除 Del — delete the character right after the caret. Returns the text range that the
     * controller should remove with `deleteSurroundingText(0, length)`, or `null` when the caret
     * already sits at the end of the editor.
     */
    fun forwardDeleteLength(current: EditorSelection, editorLength: Int): Int? {
        if (!current.isCollapsed) return current.length.takeIf { it > 0 }
        return if (current.caret >= clamp(editorLength, editorLength)) null else 1
    }
}
