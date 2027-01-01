package com.tinyasr.flow.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.tinyasr.flow.MainActivity
import com.tinyasr.flow.asr.AsrEngine
import com.tinyasr.flow.engine.FlowPreferences
import com.tinyasr.flow.engine.FlowProcessor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs

class FlowOverlayService : Service() {
    companion object {
        private const val CHANNEL_ID = "tinyasr_flow_overlay"
        private const val NOTIF_ID = 1001
        private const val PARTIAL_THROTTLE_MS = 200L
        private const val HOLD_ACTIVATION_DELAY_MS = 180L
        const val ACTION_STOP = "com.tinyasr.flow.STOP_OVERLAY"

        @Volatile
        var isRunning = false
            private set

        fun start(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) return
            val intent = Intent(context, FlowOverlayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FlowOverlayService::class.java))
        }
    }

    private enum class DictationState {
        IDLE,
        STARTING,
        LISTENING,
        FINISHING
    }

    private lateinit var windowManager: WindowManager
    private lateinit var prefs: FlowPreferences
    private lateinit var asrEngine: AsrEngine
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var pillContainer: LinearLayout? = null
    private var statusDot: View? = null
    private var pillLabel: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var dictationState = DictationState.IDLE
    private var startDictationJob: Job? = null
    private var holdTriggerJob: Job? = null
    private var sessionStartMs = 0L
    private var lastPartialInjectMs = 0L
    private var userDraggedHorizontally = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        prefs = FlowPreferences(this)
        asrEngine = AsrEngine.get(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        if (!startAsForeground()) {
            stopSelf()
            return
        }
        createFloatingPill()
        observeKeyboardState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            prefs.floatingPillEnabled = false
            stopSelf()
            return START_NOT_STICKY
        }
        // START_NOT_STICKY prevents Android 14+ background restart crashes for microphone FGS.
        return START_NOT_STICKY
    }

    private fun startAsForeground(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }

        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "TinyASR Flow Pill",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the floating Wispr Flow mic bubble ready when a keyboard is open"
            }
            nm.createNotificationChannel(ch)
        }

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, FlowOverlayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )

        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("TinyASR Flow Ready")
            .setContentText("Mic bubble appears automatically above your keyboard")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Hide Pill", stopIntent)
            .setOngoing(true)
            .build()

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        } catch (_: SecurityException) {
            false
        }
    }

    private fun observeKeyboardState() {
        serviceScope.launch {
            FlowAccessibilityService.keyboardState.collectLatest { state ->
                val container = pillContainer ?: return@collectLatest
                val params = layoutParams ?: return@collectLatest

                if (state.shouldShowBubble) {
                    if (state.accessibilityConnected) {
                        positionAboveKeyboard(container, params, state.imeTopY)
                    }
                    if (container.visibility != View.VISIBLE) {
                        container.visibility = View.VISIBLE
                    }
                } else {
                    // Keyboard closed or password field focused while recording -> finish & insert.
                    if (dictationState == DictationState.STARTING || dictationState == DictationState.LISTENING) {
                        finishDictation()
                    }
                    if (container.visibility != View.GONE) {
                        container.visibility = View.GONE
                    }
                }
            }
        }
    }

    private fun positionAboveKeyboard(
        container: LinearLayout,
        params: WindowManager.LayoutParams,
        imeTopY: Int
    ) {
        val d = resources.displayMetrics.density
        val margin = (10 * d).toInt()
        val pillHeight = container.height.takeIf { it > 0 } ?: (42 * d).toInt()
        val targetY = if (imeTopY > 0) {
            (imeTopY - pillHeight - margin).coerceAtLeast((24 * d).toInt())
        } else {
            (resources.displayMetrics.heightPixels * 0.52f).toInt()
        }

        if (!userDraggedHorizontally) {
            val pillWidth = container.width.takeIf { it > 0 } ?: (92 * d).toInt()
            params.x = ((resources.displayMetrics.widthPixels - pillWidth) / 2).coerceAtLeast(0)
        }
        if (params.y != targetY) {
            params.y = targetY
            runCatching { windowManager.updateViewLayout(container, params) }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createFloatingPill() {
        val density = resources.displayMetrics.density
        val padH = (14 * density).toInt()
        val padV = (10 * density).toInt()
        val dotSize = (10 * density).toInt()

        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999 * density
            setColor(Color.parseColor("#E614161D"))
            setStroke((1.5f * density).toInt(), Color.parseColor("#4D7C5CFF"))
        }

        val dotBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#7C5CFF"))
        }

        val dot = View(this).apply {
            background = dotBg
            layoutParams = LinearLayout.LayoutParams(dotSize, dotSize).apply {
                marginEnd = (8 * density).toInt()
            }
        }

        val label = TextView(this).apply {
            text = "Flow"
            setTextColor(Color.WHITE)
            textSize = 13f
            maxWidth = (220 * density).toInt()
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg
            elevation = 10 * density
            setPadding(padH, padV, padH, padV)
            addView(dot)
            addView(label)
            visibility = if (FlowAccessibilityService.keyboardState.value.shouldShowBubble) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (24 * density).toInt()
            y = (resources.displayMetrics.heightPixels * 0.45f).toInt()
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var isDragging = false
        var holdActivated = false

        container.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startX = params.x
                    startY = params.y
                    isDragging = false
                    holdActivated = false

                    if (prefs.holdToTalk && dictationState == DictationState.IDLE) {
                        holdTriggerJob?.cancel()
                        holdTriggerJob = serviceScope.launch {
                            delay(HOLD_ACTIVATION_DELAY_MS)
                            if (!isDragging && dictationState == DictationState.IDLE) {
                                holdActivated = true
                                startDictation()
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (!isDragging && (abs(dx) > 12 || abs(dy) > 12)) {
                        isDragging = true
                        // Cancel hold-to-talk trigger if user started dragging.
                        holdTriggerJob?.cancel()
                        holdTriggerJob = null
                    }
                    if (isDragging) {
                        userDraggedHorizontally = true
                        params.x = (startX + dx).toInt()
                        params.y = (startY + dy).toInt()
                        runCatching { windowManager.updateViewLayout(container, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    holdTriggerJob?.cancel()
                    holdTriggerJob = null

                    if (prefs.holdToTalk) {
                        if (holdActivated &&
                            (dictationState == DictationState.STARTING || dictationState == DictationState.LISTENING)
                        ) {
                            finishDictation()
                        }
                    } else if (!isDragging) {
                        when (dictationState) {
                            DictationState.IDLE -> startDictation()
                            DictationState.STARTING, DictationState.LISTENING -> finishDictation()
                            DictationState.FINISHING -> Unit
                        }
                    }
                    true
                }
                else -> false
            }
        }

        pillContainer = container
        statusDot = dot
        pillLabel = label
        layoutParams = params
        windowManager.addView(container, params)
    }

    private fun startDictation() {
        if (dictationState != DictationState.IDLE) return
        dictationState = DictationState.STARTING
        sessionStartMs = System.currentTimeMillis()
        lastPartialInjectMs = 0L
        updatePillVisual(listening = true, text = "Listening...")

        val acc = FlowAccessibilityService.instance
        acc?.beginLiveSession()

        val hints = prefs.getDictionary().map { it.word }
        val targetPkg = FlowAccessibilityService.currentPackageName

        startDictationJob?.cancel()
        startDictationJob = serviceScope.launch {
            asrEngine.startLiveDictation(
                contextHints = hints,
                appTitle = targetPkg,
                onAmplitude = { amp ->
                    serviceScope.launch {
                        if (dictationState == DictationState.STARTING ||
                            dictationState == DictationState.LISTENING
                        ) {
                            dictationState = DictationState.LISTENING
                            val scale = 0.85f + amp * 0.55f
                            statusDot?.scaleX = scale
                            statusDot?.scaleY = scale
                        }
                    }
                },
                onState = { state ->
                    serviceScope.launch {
                        if (dictationState != DictationState.STARTING &&
                            dictationState != DictationState.LISTENING
                        ) return@launch
                        dictationState = DictationState.LISTENING

                        val preview = state.fullPreview
                        if (preview.isNotBlank()) {
                            pillLabel?.text = preview
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastPartialInjectMs >= PARTIAL_THROTTLE_MS) {
                                lastPartialInjectMs = now
                                FlowAccessibilityService.instance?.updatePartialText(preview)
                            }
                        }
                    }
                },
                onError = { err ->
                    serviceScope.launch {
                        dictationState = DictationState.IDLE
                        FlowAccessibilityService.instance?.cancelLiveSession()
                        updatePillVisual(listening = false, text = "Flow")
                        Toast.makeText(
                            this@FlowOverlayService,
                            err.message ?: "Dictation error",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            )
            if (dictationState == DictationState.STARTING) {
                dictationState = DictationState.LISTENING
            }
        }
    }

    private fun finishDictation() {
        if (dictationState != DictationState.STARTING && dictationState != DictationState.LISTENING) {
            return
        }
        dictationState = DictationState.FINISHING
        startDictationJob?.cancel()
        startDictationJob = null
        updatePillVisual(listening = false, text = "Polishing...")
        val duration = System.currentTimeMillis() - sessionStartMs
        val targetPkg = FlowAccessibilityService.currentPackageName

        serviceScope.launch {
            val raw = asrEngine.finishLiveDictation()
            val cleaned = FlowProcessor.process(raw, prefs, targetPkg)
            dictationState = DictationState.IDLE
            updatePillVisual(listening = false, text = "Flow")

            val acc = FlowAccessibilityService.instance
            if (cleaned.isNotBlank()) {
                prefs.recordDictation(
                    rawText = raw,
                    cleanedText = cleaned,
                    targetApp = targetPkg?.substringAfterLast('.') ?: "Screen",
                    tone = FlowProcessor.resolveTone(prefs.tone, targetPkg),
                    durationMs = duration
                )
                if (acc != null) {
                    acc.commitFinalText(cleaned)
                } else {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("TinyASR Flow", cleaned))
                    Toast.makeText(
                        this@FlowOverlayService,
                        "Copied! Enable Accessibility for auto-paste",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } else {
                acc?.cancelLiveSession()
            }
        }
    }

    private fun updatePillVisual(listening: Boolean, text: String) {
        pillLabel?.text = text
        statusDot?.scaleX = 1f
        statusDot?.scaleY = 1f
        (statusDot?.background as? GradientDrawable)?.setColor(
            if (listening) Color.parseColor("#FF4D6D") else Color.parseColor("#7C5CFF")
        )
    }

    override fun onDestroy() {
        isRunning = false
        holdTriggerJob?.cancel()
        startDictationJob?.cancel()
        // Synchronously cancel recording & free session on AsrEngine's own scope before cancelling serviceScope.
        asrEngine.cancelImmediately()
        FlowAccessibilityService.instance?.cancelLiveSession()
        serviceScope.cancel()
        pillContainer?.let { runCatching { windowManager.removeView(it) } }
        super.onDestroy()
    }
}
