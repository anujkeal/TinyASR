package com.tinyasr.flow.service

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast

class FlowAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile
        var instance: FlowAccessibilityService? = null
            private set

        @Volatile
        var currentPackageName: String? = null
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank() && pkg != packageName) {
            currentPackageName = pkg
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun injectText(text: String): Boolean {
        if (text.isBlank()) return false
        val root = rootInActiveWindow
        val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)

        if (focused != null && focused.isEditable) {
            val inserted = trySetTextAtCursor(focused, text) || tryPaste(focused, text)
            if (inserted) return true
        }

        copyToClipboard(text)
        Toast.makeText(this, "Copied dictation to clipboard", Toast.LENGTH_SHORT).show()
        return false
    }

    private fun trySetTextAtCursor(node: AccessibilityNodeInfo, insertText: String): Boolean {
        val existing = node.text?.toString() ?: ""
        val hint = node.hintText?.toString()
        val actualExisting = if (hint != null && existing == hint) "" else existing

        val selStart = node.textSelectionStart.takeIf { it in 0..actualExisting.length }
            ?: actualExisting.length
        val selEnd = node.textSelectionEnd.takeIf { it in selStart..actualExisting.length }
            ?: selStart

        val needsLeadingSpace = selStart > 0 &&
            !actualExisting[selStart - 1].isWhitespace() &&
            !insertText.first().let { it in ".,!?;:\n" }
        val toInsert = if (needsLeadingSpace) " $insertText" else insertText

        val newText = StringBuilder(actualExisting)
            .replace(selStart, selEnd, toInsert)
            .toString()

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok) {
            val cursorPos = selStart + toInsert.length
            val selArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursorPos)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursorPos)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
        }
        return ok
    }

    private fun tryPaste(node: AccessibilityNodeInfo, text: String): Boolean {
        copyToClipboard(text)
        return node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("TinyASR Flow", text))
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isFocused) return node
        for (i in 0 until node.childCount) {
            val found = findFirstEditable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }
}
