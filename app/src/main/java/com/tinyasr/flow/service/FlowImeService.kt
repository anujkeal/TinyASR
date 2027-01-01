package com.tinyasr.flow.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.tinyasr.flow.asr.AsrEngine
import com.tinyasr.flow.engine.FlowPreferences
import com.tinyasr.flow.engine.FlowProcessor
import com.tinyasr.flow.engine.FlowTone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class FlowImeService : InputMethodService() {
    private lateinit var prefs: FlowPreferences
    private lateinit var asrEngine: AsrEngine
    private val imeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var previewText: TextView? = null
    private var micButton: Button? = null
    private var toneLabel: TextView? = null

    private var isListening = false
    private var sessionStartMs = 0L
    private var lastCommittedLength = 0
    private var currentPackage: String? = null

    override fun onCreate() {
        super.onCreate()
        prefs = FlowPreferences(this)
        asrEngine = AsrEngine.get(this)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        currentPackage = info?.packageName
        updateToneLabel()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreateInputView(): View {
        val d = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F1117"))
            setPadding((14 * d).toInt(), (10 * d).toInt(), (14 * d).toInt(), (14 * d).toInt())
        }

        // Top bar: Tone cycle + Undo + Switch keyboard
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val toneBtn = TextView(this).apply {
            setTextColor(Color.parseColor("#B8A9FF"))
            textSize = 12f
            setPadding((10 * d).toInt(), (6 * d).toInt(), (10 * d).toInt(), (6 * d).toInt())
            background = pillDrawable("#1E2230", d)
            setOnClickListener {
                val tones = FlowTone.entries
                val next = tones[(prefs.tone.ordinal + 1) % tones.size]
                prefs.tone = next
                updateToneLabel()
            }
        }
        toneLabel = toneBtn
        updateToneLabel()

        val undoBtn = TextView(this).apply {
            text = "Undo"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
            setPadding((10 * d).toInt(), (6 * d).toInt(), (10 * d).toInt(), (6 * d).toInt())
            background = pillDrawable("#1E2230", d)
            setOnClickListener {
                if (lastCommittedLength > 0) {
                    currentInputConnection?.deleteSurroundingText(lastCommittedLength, 0)
                    lastCommittedLength = 0
                }
            }
        }

        val switchBtn = TextView(this).apply {
            text = "Keyboard"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
            setPadding((10 * d).toInt(), (6 * d).toInt(), (10 * d).toInt(), (6 * d).toInt())
            background = pillDrawable("#1E2230", d)
            setOnClickListener {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showInputMethodPicker()
            }
        }

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        val gap = { View(this).apply { layoutParams = LinearLayout.LayoutParams((8 * d).toInt(), 1) } }

        topBar.addView(toneBtn)
        topBar.addView(spacer)
        topBar.addView(undoBtn)
        topBar.addView(gap())
        topBar.addView(switchBtn)

        // Live preview area
        val preview = TextView(this).apply {
            text = "Tap mic to dictate with TinyASR Flow"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 14f
            gravity = Gravity.CENTER
            minHeight = (54 * d).toInt()
            maxLines = 3
            setPadding((8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt())
        }
        previewText = preview

        // Central Mic Button
        val mic = Button(this).apply {
            text = "Tap to Speak"
            setTextColor(Color.WHITE)
            textSize = 15f
            isAllCaps = false
            background = pillDrawable("#7C5CFF", d)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (56 * d).toInt()
            ).apply {
                topMargin = (4 * d).toInt()
                bottomMargin = (10 * d).toInt()
            }
            setOnTouchListener { _, ev ->
                if (prefs.holdToTalk) {
                    when (ev.action) {
                        MotionEvent.ACTION_DOWN -> {
                            if (!isListening) startDictation()
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            if (isListening) finishDictation()
                            true
                        }
                        else -> false
                    }
                } else {
                    if (ev.action == MotionEvent.ACTION_UP) {
                        if (isListening) finishDictation() else startDictation()
                    }
                    true
                }
            }
        }
        micButton = mic

        // Bottom action bar: Space, Backspace, Enter
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        fun actionKey(label: String, weight: Float, onClick: () -> Unit) = TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            background = pillDrawable("#1E2230", d)
            layoutParams = LinearLayout.LayoutParams(0, (40 * d).toInt(), weight).apply {
                marginStart = (4 * d).toInt()
                marginEnd = (4 * d).toInt()
            }
            setOnClickListener { onClick() }
        }

        bottomBar.addView(actionKey("Space", 2f) {
            currentInputConnection?.commitText(" ", 1)
        })
        bottomBar.addView(actionKey("⌫", 1f) {
            currentInputConnection?.deleteSurroundingText(1, 0)
        })
        bottomBar.addView(actionKey("↵ Enter", 1.3f) {
            currentInputConnection?.sendKeyEvent(
                android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ENTER)
            )
            currentInputConnection?.sendKeyEvent(
                android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_ENTER)
            )
        })

        root.addView(topBar)
        root.addView(preview)
        root.addView(mic)
        root.addView(bottomBar)
        return root
    }

    private fun updateToneLabel() {
        val resolved = FlowProcessor.resolveTone(prefs.tone, currentPackage)
        toneLabel?.text = if (prefs.tone == FlowTone.AUTO) {
            "Tone: Auto (${resolved.label})"
        } else {
            "Tone: ${prefs.tone.label}"
        }
    }

    private fun startDictation() {
        isListening = true
        sessionStartMs = System.currentTimeMillis()
        val d = resources.displayMetrics.density
        micButton?.text = if (prefs.holdToTalk) "Listening... Release to Insert" else "Listening... Tap to Stop"
        micButton?.background = pillDrawable("#FF4D6D", d)
        previewText?.setTextColor(Color.WHITE)
        previewText?.text = "Listening..."

        val hints = prefs.getDictionary().map { it.word }
        imeScope.launch {
            asrEngine.startLiveDictation(
                contextHints = hints,
                appTitle = currentPackage,
                onAmplitude = { amp ->
                    imeScope.launch {
                        micButton?.alpha = 0.78f + amp * 0.22f
                    }
                },
                onState = { state ->
                    imeScope.launch {
                        if (isListening && state.fullPreview.isNotBlank()) {
                            previewText?.text = state.fullPreview
                        }
                    }
                },
                onError = { err ->
                    imeScope.launch {
                        isListening = false
                        resetMicUi()
                        previewText?.text = err.message ?: "Error starting TinyASR"
                    }
                }
            )
        }
    }

    private fun finishDictation() {
        isListening = false
        micButton?.text = "Polishing..."
        val duration = System.currentTimeMillis() - sessionStartMs
        val pkg = currentPackage

        imeScope.launch {
            val raw = asrEngine.finishLiveDictation()
            val cleaned = FlowProcessor.process(raw, prefs, pkg)
            resetMicUi()

            if (cleaned.isNotBlank()) {
                val ic = currentInputConnection
                val before = ic?.getTextBeforeCursor(1, 0)?.toString().orEmpty()
                val needsSpace = before.isNotEmpty() &&
                    !before.last().isWhitespace() &&
                    !cleaned.first().let { it in ".,!?;:\n" }
                val toCommit = if (needsSpace) " $cleaned" else cleaned

                ic?.commitText(toCommit, 1)
                lastCommittedLength = toCommit.length
                previewText?.text = cleaned
                prefs.recordDictation(
                    rawText = raw,
                    cleanedText = cleaned,
                    targetApp = pkg?.substringAfterLast('.') ?: "Keyboard",
                    tone = FlowProcessor.resolveTone(prefs.tone, pkg),
                    durationMs = duration
                )
            } else {
                previewText?.text = "No speech detected"
            }
        }
    }

    private fun resetMicUi() {
        val d = resources.displayMetrics.density
        micButton?.alpha = 1f
        micButton?.text = if (prefs.holdToTalk) "Hold to Speak" else "Tap to Speak"
        micButton?.background = pillDrawable("#7C5CFF", d)
    }

    private fun pillDrawable(hex: String, density: Float) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 14 * density
        setColor(Color.parseColor(hex))
    }

    override fun onDestroy() {
        imeScope.launch { asrEngine.stopAndCancelInternal() }
        imeScope.cancel()
        super.onDestroy()
    }
}
