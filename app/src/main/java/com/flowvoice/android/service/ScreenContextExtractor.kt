package com.flowvoice.android.service

import android.accessibilityservice.AccessibilityService
import android.content.pm.PackageManager
import android.view.accessibility.AccessibilityNodeInfo

data class ExtractedScreenContext(
    val packageName: String,
    val appName: String,
    val fieldText: String,
    val selectedText: String,
    val selectionStart: Int,
    val selectionEnd: Int,
    val screenText: String,
    val hasFocusedEditable: Boolean
)

object ScreenContextExtractor {
    private const val MAX_SCREEN_CHARS = 1500
    private const val MAX_NODES = 120

    fun extract(
        service: AccessibilityService,
        includeScreenText: Boolean
    ): ExtractedScreenContext {
        val root = service.rootInActiveWindow
        val packageName = root?.packageName?.toString().orEmpty()
        val appName = resolveAppName(service, packageName)

        val focusedNode = findFocusedEditableNode(service)
        var fieldText = ""
        var selectedText = ""
        var selStart = -1
        var selEnd = -1

        if (focusedNode != null) {
            if (!focusedNode.isPassword && !focusedNode.isShowingHintText) {
                fieldText = focusedNode.text?.toString().orEmpty()
                selStart = focusedNode.textSelectionStart
                selEnd = focusedNode.textSelectionEnd
                if (selStart >= 0 && selEnd > selStart && selEnd <= fieldText.length) {
                    selectedText = fieldText.substring(selStart, selEnd)
                }
            }
        }

        val screenText = if (includeScreenText && root != null) {
            collectVisibleText(root)
        } else {
            ""
        }

        return ExtractedScreenContext(
            packageName = packageName,
            appName = appName,
            fieldText = fieldText,
            selectedText = selectedText,
            selectionStart = selStart,
            selectionEnd = selEnd,
            screenText = screenText,
            hasFocusedEditable = focusedNode != null
        )
    }

    fun findFocusedEditableNode(service: AccessibilityService): AccessibilityNodeInfo? {
        val focused = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            return focused
        }
        val root = service.rootInActiveWindow ?: return null
        val rootFocused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (rootFocused != null && rootFocused.isEditable) {
            return rootFocused
        }
        return null
    }

    private fun resolveAppName(service: AccessibilityService, packageName: String): String {
        if (packageName.isBlank()) return ""
        return try {
            val pm = service.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            packageName
        } catch (_: Exception) {
            packageName
        }
    }

    private fun collectVisibleText(root: AccessibilityNodeInfo): String {
        val sb = StringBuilder()
        var visited = 0
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)

        while (queue.isNotEmpty() && visited < MAX_NODES && sb.length < MAX_SCREEN_CHARS) {
            val node = queue.removeFirst()
            visited++

            if (node.isPassword) continue

            if (!node.isShowingHintText) {
                val text = node.text?.toString()?.trim()
                if (!text.isNullOrEmpty()) {
                    if (sb.isNotEmpty()) sb.append(" | ")
                    sb.append(text.take(240))
                }
            }

            val childCount = node.childCount
            for (i in 0 until childCount) {
                val child = node.getChild(i)
                if (child != null) {
                    queue.add(child)
                }
            }
        }
        return sb.toString().take(MAX_SCREEN_CHARS)
    }
}
