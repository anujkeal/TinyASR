package com.tinyasr.flow.service

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class KeyboardUiState(
    val accessibilityConnected: Boolean = false,
    val isKeyboardOpen: Boolean = false,
    val imeTopY: Int = -1,
    val isPasswordField: Boolean = false
) {
    val shouldShowBubble: Boolean
        get() = !accessibilityConnected || (isKeyboardOpen && !isPasswordField)
}

class FlowAccessibilityService : AccessibilityService() {
    companion object {
        private const val TAG = "FlowAccessibility"

        @Volatile
        var instance: FlowAccessibilityService? = null
            private set

        @Volatile
        var currentPackageName: String? = null
            private set

        private val _keyboardState = MutableStateFlow(KeyboardUiState())
        val keyboardState: StateFlow<KeyboardUiState> = _keyboardState.asStateFlow()
    }

    private data class LiveSession(
        var targetNode: AccessibilityNodeInfo?,
        val prefix: String,
        val suffix: String,
        var setTextSupported: Boolean = true,
        var wrotePartial: Boolean = false
    )

    private var activeLiveSession: LiveSession? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        evaluateKeyboardAndFieldState()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank() && pkg != packageName) {
            currentPackageName = pkg
        }
        evaluateKeyboardAndFieldState()
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        activeLiveSession = null
        _keyboardState.value = KeyboardUiState()
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun evaluateKeyboardAndFieldState() {
        var imeOpen = false
        var imeTop = -1
        val rect = Rect()

        val windowList = windows
        if (windowList != null) {
            for (win in windowList) {
                if (win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    imeOpen = true
                    win.getBoundsInScreen(rect)
                    if (rect.top > 0) {
                        imeTop = rect.top
                    }
                    break
                }
            }
        }

        val focused = findFocusedEditableNode()
        val isPwd = focused != null && isPasswordNode(focused)

        val next = KeyboardUiState(
            accessibilityConnected = true,
            isKeyboardOpen = imeOpen,
            imeTopY = imeTop,
            isPasswordField = isPwd
        )
        if (_keyboardState.value != next) {
            _keyboardState.value = next
        }
    }

    fun beginLiveSession() {
        activeLiveSession = null
        val node = findFocusedEditableNode()
        if (node == null || !node.isEditable) {
            Log.d(TAG, "beginLiveSession: no editable focused node")
            return
        }
        if (isPasswordNode(node)) {
            Log.d(TAG, "beginLiveSession: skipped password field")
            return
        }

        val actualExisting = readNonHintText(node)
        val selStart = node.textSelectionStart.takeIf { it in 0..actualExisting.length }
            ?: actualExisting.length
        val selEnd = node.textSelectionEnd.takeIf { it in selStart..actualExisting.length }
            ?: selStart

        val prefix = actualExisting.substring(0, selStart)
        val suffix = actualExisting.substring(selEnd)
        Log.d(
            TAG,
            "beginLiveSession: pkg=$currentPackageName text='$actualExisting' len=${actualExisting.length} sel=[$selStart,$selEnd] prefix='$prefix' suffix='$suffix'"
        )

        activeLiveSession = LiveSession(
            targetNode = node,
            prefix = prefix,
            suffix = suffix,
            setTextSupported = true,
            wrotePartial = false
        )
    }

    fun updatePartialText(transcript: String) {
        val session = activeLiveSession ?: return
        if (!session.setTextSupported) return
        val clean = transcript.trim()
        if (clean.isEmpty()) return

        val node = resolveLiveNode(session) ?: return
        val formatted = formatInsertion(session.prefix, clean, session.suffix)
        val newText = session.prefix + formatted + session.suffix
        val cursorPos = session.prefix.length + formatted.length

        val ok = performSetTextAndCursor(node, newText, cursorPos)
        if (ok) {
            session.wrotePartial = true
        } else {
            // Do not paste during partial updates; fall back to pasting only final text.
            session.setTextSupported = false
        }
    }

    fun commitFinalText(finalText: String): Boolean {
        val session = activeLiveSession
        activeLiveSession = null

        val clean = finalText.trim()
        if (session == null) {
            return if (clean.isNotEmpty()) injectText(clean) else false
        }

        val node = resolveLiveNode(session)
        if (clean.isEmpty()) {
            if (session.wrotePartial && session.setTextSupported && node != null) {
                performSetTextAndCursor(
                    node,
                    session.prefix + session.suffix,
                    session.prefix.length
                )
            }
            return false
        }

        val formatted = formatInsertion(session.prefix, clean, session.suffix)
        if (node != null && node.isEditable) {
            if (session.setTextSupported) {
                val newText = session.prefix + formatted + session.suffix
                val cursorPos = session.prefix.length + formatted.length
                if (performSetTextAndCursor(node, newText, cursorPos)) {
                    return true
                }
            }
            // ACTION_SET_TEXT failed: paste only the final text.
            if (tryPaste(node, formatted)) {
                return true
            }
        }

        copyToClipboard(formatted)
        Toast.makeText(this, "Copied dictation to clipboard", Toast.LENGTH_SHORT).show()
        return false
    }

    fun cancelLiveSession() {
        val session = activeLiveSession
        activeLiveSession = null
        if (session != null && session.wrotePartial && session.setTextSupported) {
            val node = resolveLiveNode(session) ?: return
            performSetTextAndCursor(
                node,
                session.prefix + session.suffix,
                session.prefix.length
            )
        }
    }

    fun injectText(text: String): Boolean {
        if (text.isBlank()) return false
        val focused = findFocusedEditableNode()
        if (focused != null && focused.isEditable && !isPasswordNode(focused)) {
            val actualExisting = readNonHintText(focused)
            val selStart = focused.textSelectionStart.takeIf { it in 0..actualExisting.length }
                ?: actualExisting.length
            val selEnd = focused.textSelectionEnd.takeIf { it in selStart..actualExisting.length }
                ?: selStart
            val prefix = actualExisting.substring(0, selStart)
            val suffix = actualExisting.substring(selEnd)
            val formatted = formatInsertion(prefix, text, suffix)
            val newText = prefix + formatted + suffix
            if (performSetTextAndCursor(focused, newText, prefix.length + formatted.length)) {
                return true
            }
            if (tryPaste(focused, formatted)) {
                return true
            }
        }

        copyToClipboard(text)
        Toast.makeText(this, "Copied dictation to clipboard", Toast.LENGTH_SHORT).show()
        return false
    }

    private fun resolveLiveNode(session: LiveSession): AccessibilityNodeInfo? {
        val saved = session.targetNode
        if (saved != null && saved.refresh() && saved.isEditable && !isPasswordNode(saved)) {
            return saved
        }
        val current = findFocusedEditableNode()
        if (current != null && current.isEditable && !isPasswordNode(current)) {
            session.targetNode = current
            return current
        }
        return null
    }

    private fun findFocusedEditableNode(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        root.refresh()
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null) {
            focused.refresh()
            if (focused.isEditable) return focused
        }
        return findFirstEditable(root)
    }

    private fun readNonHintText(node: AccessibilityNodeInfo): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText) {
            return ""
        }
        val existing = node.text?.toString() ?: ""
        val hint = node.hintText?.toString()
        return if (hint != null && existing == hint) "" else existing
    }

    private fun isPasswordNode(node: AccessibilityNodeInfo): Boolean {
        if (node.isPassword) return true
        val variation = node.inputType and InputType.TYPE_MASK_VARIATION
        val inputClass = node.inputType and InputType.TYPE_MASK_CLASS
        return when (inputClass) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    private fun formatInsertion(prefix: String, insertText: String, suffix: String): String {
        val trimmed = insertText.trim()
        if (trimmed.isEmpty()) return ""
        val needsLeadingSpace = prefix.isNotEmpty() &&
            !prefix.last().isWhitespace() &&
            !trimmed.first().let { it in ".,!?;:\n" }
        val needsTrailingSpace = suffix.isNotEmpty() &&
            !suffix.first().isWhitespace() &&
            !trimmed.last().isWhitespace()
        return buildString {
            if (needsLeadingSpace) append(' ')
            append(trimmed)
            if (needsTrailingSpace) append(' ')
        }
    }

    private fun performSetTextAndCursor(
        node: AccessibilityNodeInfo,
        newText: String,
        cursorPos: Int
    ): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok) {
            val clamped = cursorPos.coerceIn(0, newText.length)
            val selArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, clamped)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, clamped)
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
        node.refresh()
        if (node.isEditable && node.isFocused) return node
        for (i in 0 until node.childCount) {
            val found = findFirstEditable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }
}
