package com.tinyasr.flow.service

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
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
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
import com.tinyasr.flow.MainActivity
import com.tinyasr.flow.asr.AsrEngine
import com.tinyasr.flow.engine.FlowPreferences
import com.tinyasr.flow.engine.FlowProcessor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

class FlowOverlayService : Service() {
    companion object {
        private const val CHANNEL_ID = "tinyasr_flow_overlay"
        private const val NOTIF_ID = 1001
        const val ACTION_STOP = "com.tinyasr.flow.STOP_OVERLAY"

        @Volatile
        var isRunning = false
            private set

        fun start(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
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

    private lateinit var windowManager: WindowManager
    private lateinit var prefs: FlowPreferences
    private lateinit var asrEngine: AsrEngine
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var pillContainer: LinearLayout? = null
    private var statusDot: View? = null
    private var pillLabel: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var isListening = false
    private var sessionStartMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        prefs = FlowPreferences(this)
        asrEngine = AsrEngine.get(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        startAsForeground()
        createFloatingPill()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            prefs.floatingPillEnabled = false
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "TinyASR Flow Pill",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the floating Wispr Flow dictation pill active"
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
            .setContentTitle("TinyASR Flow Active")
            .setContentText("Tap the floating pill anywhere to dictate")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Hide Pill", stopIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, notif)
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
            y = (resources.displayMetrics.heightPixels * 0.25f).toInt()
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        container.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    if (prefs.holdToTalk && !isListening) {
                        startDictation()
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (abs(dx) > 12 || abs(dy) > 12) {
                        moved = true
                        params.x = (startX + dx).toInt()
                        params.y = (startY + dy).toInt()
                        windowManager.updateViewLayout(container, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (prefs.holdToTalk) {
                        if (isListening) finishDictation()
                    } else if (!moved) {
                        if (isListening) finishDictation() else startDictation()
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
        isListening = true
        sessionStartMs = System.currentTimeMillis()
        updatePillVisual(listening = true, text = "Listening...")

        val hints = prefs.getDictionary().map { it.word }
        val targetPkg = FlowAccessibilityService.currentPackageName

        serviceScope.launch {
            asrEngine.startLiveDictation(
                contextHints = hints,
                appTitle = targetPkg,
                onAmplitude = { amp ->
                    serviceScope.launch {
                        val scale = 0.85f + amp * 0.55f
                        statusDot?.scaleX = scale
                        statusDot?.scaleY = scale
                    }
                },
                onState = { state ->
                    serviceScope.launch {
                        if (isListening && state.fullPreview.isNotBlank()) {
                            pillLabel?.text = state.fullPreview
                        }
                    }
                },
                onError = { err ->
                    serviceScope.launch {
                        isListening = false
                        updatePillVisual(listening = false, text = "Flow")
                        Toast.makeText(
                            this@FlowOverlayService,
                            err.message ?: "Dictation error",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            )
        }
    }

    private fun finishDictation() {
        isListening = false
        updatePillVisual(listening = false, text = "Polishing...")
        val duration = System.currentTimeMillis() - sessionStartMs
        val targetPkg = FlowAccessibilityService.currentPackageName

        serviceScope.launch {
            val raw = asrEngine.finishLiveDictation()
            val cleaned = FlowProcessor.process(raw, prefs, targetPkg)
            updatePillVisual(listening = false, text = "Flow")

            if (cleaned.isNotBlank()) {
                prefs.recordDictation(
                    rawText = raw,
                    cleanedText = cleaned,
                    targetApp = targetPkg?.substringAfterLast('.') ?: "Screen",
                    tone = FlowProcessor.resolveTone(prefs.tone, targetPkg),
                    durationMs = duration
                )
                val acc = FlowAccessibilityService.instance
                if (acc != null) {
                    acc.injectText(cleaned)
                } else {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("TinyASR Flow", cleaned))
                    Toast.makeText(
                        this@FlowOverlayService,
                        "Copied! Enable Accessibility for auto-paste",
                        Toast.LENGTH_SHORT
                    ).show()
                }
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
        serviceScope.launch { asrEngine.stopAndCancelInternal() }
        serviceScope.cancel()
        pillContainer?.let { runCatching { windowManager.removeView(it) } }
        super.onDestroy()
    }
}
