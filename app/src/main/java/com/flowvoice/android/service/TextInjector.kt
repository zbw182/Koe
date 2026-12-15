package com.flowvoice.android.service

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import com.flowvoice.android.ai.FlowAction
import com.flowvoice.android.ai.FlowResult

object TextInjector {
    private val mainHandler = Handler(Looper.getMainLooper())

    fun inject(
        service: AccessibilityService,
        result: FlowResult,
        fallbackNode: AccessibilityNodeInfo?
    ): Boolean {
        if (result.action == FlowAction.NOOP || result.text.isEmpty()) {
            return false
        }

        val target = ScreenContextExtractor.findFocusedEditableNode(service)
            ?: fallbackNode?.takeIf { it.refresh() && it.isEditable }
            ?: return copyToClipboardOnly(service, result.text)

        val currentText = if (target.isShowingHintText) "" else target.text?.toString().orEmpty()
        val selStart = target.textSelectionStart
        val selEnd = target.textSelectionEnd

        val (newFullText, newCursorPos) = when (result.action) {
            FlowAction.REPLACE_ALL -> {
                result.text to result.text.length
            }
            FlowAction.REPLACE_SELECTION -> {
                if (selStart >= 0 && selEnd >= selStart && selEnd <= currentText.length) {
                    val before = currentText.substring(0, selStart)
                    val after = currentText.substring(selEnd)
                    val combined = before + result.text + after
                    combined to (before.length + result.text.length)
                } else {
                    result.text to result.text.length
                }
            }
            FlowAction.APPEND -> {
                val insertStart = if (selStart in 0..currentText.length) selStart else currentText.length
                val insertEnd = if (selEnd in insertStart..currentText.length) selEnd else insertStart
                val before = currentText.substring(0, insertStart)
                val after = currentText.substring(insertEnd)
                val needsLeadingSpace = before.isNotEmpty() &&
                    !before.last().isWhitespace() &&
                    before.last() !in setOf('(', '[', '{', '"', '\'', '\n') &&
                    result.text.first() !in setOf('.', ',', '!', '?', ';', ':', ')', ']', '}', '\n')
                val prefix = if (needsLeadingSpace) " " else ""
                val needsTrailingSpace = after.isNotEmpty() &&
                    !after.first().isWhitespace() &&
                    !result.text.last().isWhitespace() &&
                    after.first() !in setOf('.', ',', '!', '?', ';', ':', ')', ']', '}')
                val suffix = if (needsTrailingSpace) " " else ""
                val combined = before + prefix + result.text + suffix + after
                combined to (before.length + prefix.length + result.text.length)
            }
            FlowAction.NOOP -> return false
        }

        val setArgs = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newFullText)
        }
        val setSuccess = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
        if (setSuccess) {
            val clampedCursor = newCursorPos.coerceIn(0, newFullText.length)
            val selArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, clampedCursor)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, clampedCursor)
            }
            target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
            return true
        }

        // Fallback for WebViews / rich editors where ACTION_SET_TEXT is unsupported
        return pasteViaClipboard(service, target, result.text, result.action == FlowAction.REPLACE_ALL)
    }

    private fun pasteViaClipboard(
        service: Context,
        target: AccessibilityNodeInfo,
        textToPaste: String,
        selectAllFirst: Boolean
    ): Boolean {
        val clipboard = service.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        val previousClip = clipboard.primaryClip

        clipboard.setPrimaryClip(ClipData.newPlainText("Koe", textToPaste))

        if (selectAllFirst) {
            val len = if (target.isShowingHintText) 0 else target.text?.length ?: 0
            if (len > 0) {
                val selArgs = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
                }
                target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
            }
        }

        val pasted = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        if (pasted && previousClip != null) {
            mainHandler.postDelayed({
                try {
                    clipboard.setPrimaryClip(previousClip)
                } catch (_: Exception) {
                }
            }, 600)
        }
        return pasted
    }

    private fun copyToClipboardOnly(service: Context, text: String): Boolean {
        val clipboard = service.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        clipboard.setPrimaryClip(ClipData.newPlainText("Koe", text))
        return false
    }
}
