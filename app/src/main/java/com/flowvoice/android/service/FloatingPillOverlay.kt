package com.flowvoice.android.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.flowvoice.android.data.PrefsRepository
import kotlin.math.abs

enum class PillState {
    IDLE,
    RECORDING,
    RECORDING_COMMAND,
    PROCESSING,
    SUCCESS,
    ERROR
}

class FloatingPillOverlay(
    private val context: Context,
    private val prefs: PrefsRepository,
    private val onTapStart: (forceCommand: Boolean) -> Unit,
    private val onTapStop: () -> Unit,
    private val onTapCancel: () -> Unit
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootView: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var micLabel: TextView? = null
    private var commandBtn: TextView? = null
    private var waveformView: WaveformView? = null
    private var statusText: TextView? = null
    private var spinner: ProgressBar? = null
    private var cancelBtn: TextView? = null
    private var doneBtn: TextView? = null

    private var isShown = false
    private var currentState = PillState.IDLE
    private var hasTextInField = false

    fun show(fieldHasText: Boolean = hasTextInField) {
        mainHandler.post {
            hasTextInField = fieldHasText
            if (!Settings.canDrawOverlays(context)) return@post
            if (isShown) {
                updateCommandButtonVisibility()
                return@post
            }

            val view = buildPillView()
            val dm = context.resources.displayMetrics
            val defaultX = dm.widthPixels - dp(84)
            val defaultY = (dm.heightPixels * 0.52f).toInt()
            val savedX = prefs.pillX
            val savedY = prefs.pillY

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = if (savedX != Int.MIN_VALUE) savedX else defaultX
                y = if (savedY != Int.MIN_VALUE) savedY else defaultY
            }

            try {
                windowManager.addView(view, params)
                rootView = view
                layoutParams = params
                isShown = true
                applyState(currentState)
            } catch (_: Exception) {
            }
        }
    }

    fun hide() {
        mainHandler.post {
            if (!isShown) return@post
            try {
                rootView?.let { windowManager.removeView(it) }
            } catch (_: Exception) {
            }
            rootView = null
            layoutParams = null
            isShown = false
        }
    }

    fun updateFieldHasText(hasText: Boolean) {
        mainHandler.post {
            hasTextInField = hasText
            updateCommandButtonVisibility()
        }
    }

    fun setState(state: PillState, message: String? = null) {
        mainHandler.post {
            currentState = state
            if (isShown) {
                applyState(state, message)
            }
        }
    }

    fun pushAmplitude(amplitude: Float) {
        mainHandler.post {
            waveformView?.pushAmplitude(amplitude)
        }
    }

    private fun updateCommandButtonVisibility() {
        commandBtn?.visibility =
            if (currentState == PillState.IDLE && hasTextInField) View.VISIBLE else View.GONE
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildPillView(): LinearLayout {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            elevation = dp(10).toFloat()
            background = pillBackground(Color.parseColor("#EE14171F"), Color.parseColor("#44FFFFFF"))
        }

        val mic = TextView(context).apply {
            text = "🎙"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(dp(2), 0, dp(2), 0)
        }

        val cmd = TextView(context).apply {
            text = "✨"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(8), dp(2), dp(2), dp(2))
            visibility = View.GONE
            setOnClickListener {
                if (currentState == PillState.IDLE) {
                    onTapStart(true)
                }
            }
        }

        val cancel = TextView(context).apply {
            text = "✕"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(4), dp(2), dp(10), dp(2))
            visibility = View.GONE
            setOnClickListener { onTapCancel() }
        }

        val wave = WaveformView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(24))
            visibility = View.GONE
            setOnClickListener { onTapStop() }
        }

        val done = TextView(context).apply {
            text = "✓"
            setTextColor(Color.parseColor("#4ADE80"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setPadding(dp(10), dp(2), dp(4), dp(2))
            visibility = View.GONE
            setOnClickListener { onTapStop() }
        }

        val progress = ProgressBar(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                marginEnd = dp(8)
            }
            isIndeterminate = true
            visibility = View.GONE
        }

        val status = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            visibility = View.GONE
        }

        container.addView(cancel)
        container.addView(mic)
        container.addView(cmd)
        container.addView(wave)
        container.addView(done)
        container.addView(progress)
        container.addView(status)

        micLabel = mic
        commandBtn = cmd
        waveformView = wave
        cancelBtn = cancel
        doneBtn = done
        spinner = progress
        statusText = status

        // Touch handler for dragging + tap-to-toggle + long-press for command mode
        var initialX = 0
        var initialY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var moved = false
        var longPressed = false
        val longPressRunnable = Runnable {
            if (!moved && currentState == PillState.IDLE) {
                longPressed = true
                onTapStart(true)
            }
        }

        val dragListener = View.OnTouchListener { _, event ->
            val lp = layoutParams ?: return@OnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = lp.x
                    initialY = lp.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    moved = false
                    longPressed = false
                    mainHandler.postDelayed(longPressRunnable, 450)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchStartX).toInt()
                    val dy = (event.rawY - touchStartY).toInt()
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) {
                        moved = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (moved) {
                        lp.x = initialX + dx
                        lp.y = initialY + dy
                        try {
                            windowManager.updateViewLayout(container, lp)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (moved) {
                        prefs.pillX = lp.x
                        prefs.pillY = lp.y
                    } else if (!longPressed && event.actionMasked == MotionEvent.ACTION_UP) {
                        when (currentState) {
                            PillState.IDLE -> onTapStart(false)
                            PillState.RECORDING, PillState.RECORDING_COMMAND -> onTapStop()
                            else -> Unit
                        }
                    }
                    true
                }
                else -> false
            }
        }

        container.setOnTouchListener(dragListener)
        mic.setOnTouchListener(dragListener)

        return container
    }

    private fun applyState(state: PillState, message: String? = null) {
        val container = rootView ?: return
        micLabel?.visibility = View.GONE
        commandBtn?.visibility = View.GONE
        waveformView?.visibility = View.GONE
        cancelBtn?.visibility = View.GONE
        doneBtn?.visibility = View.GONE
        spinner?.visibility = View.GONE
        statusText?.visibility = View.GONE

        when (state) {
            PillState.IDLE -> {
                container.background =
                    pillBackground(Color.parseColor("#EE14171F"), Color.parseColor("#44FFFFFF"))
                micLabel?.visibility = View.VISIBLE
                updateCommandButtonVisibility()
            }
            PillState.RECORDING -> {
                container.background =
                    pillBackground(Color.parseColor("#F51E1520"), Color.parseColor("#FFEF4444"))
                waveformView?.setBarColor(Color.parseColor("#F87171"))
                cancelBtn?.visibility = View.VISIBLE
                waveformView?.visibility = View.VISIBLE
                doneBtn?.visibility = View.VISIBLE
            }
            PillState.RECORDING_COMMAND -> {
                container.background =
                    pillBackground(Color.parseColor("#F51A1529"), Color.parseColor("#FF8B5CF6"))
                waveformView?.setBarColor(Color.parseColor("#A78BFA"))
                cancelBtn?.visibility = View.VISIBLE
                waveformView?.visibility = View.VISIBLE
                doneBtn?.visibility = View.VISIBLE
            }
            PillState.PROCESSING -> {
                container.background =
                    pillBackground(Color.parseColor("#F514171F"), Color.parseColor("#FF7C5CFF"))
                spinner?.visibility = View.VISIBLE
                statusText?.text = message ?: "Polishing..."
                statusText?.setTextColor(Color.WHITE)
                statusText?.visibility = View.VISIBLE
            }
            PillState.SUCCESS -> {
                container.background =
                    pillBackground(Color.parseColor("#F510241A"), Color.parseColor("#FF4ADE80"))
                statusText?.text = message ?: "✓ Inserted"
                statusText?.setTextColor(Color.parseColor("#4ADE80"))
                statusText?.visibility = View.VISIBLE
            }
            PillState.ERROR -> {
                container.background =
                    pillBackground(Color.parseColor("#F52A1215"), Color.parseColor("#FFF87171"))
                statusText?.text = message ?: "! Error"
                statusText?.setTextColor(Color.parseColor("#FCA5A5"))
                statusText?.visibility = View.VISIBLE
            }
        }
    }

    private fun pillBackground(fillColor: Int, strokeColor: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(24).toFloat()
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()
    }
}

class WaveformView(context: Context) : View(context) {
    private val barCount = 7
    private val levels = FloatArray(barCount) { 0.15f }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F87171")
        style = Paint.Style.FILL
    }
    private val rect = RectF()

    fun setBarColor(color: Int) {
        paint.color = color
        invalidate()
    }

    fun pushAmplitude(amp: Float) {
        for (i in 0 until barCount - 1) {
            levels[i] = levels[i + 1]
        }
        levels[barCount - 1] = amp.coerceIn(0.12f, 1.0f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val slotW = w / barCount
        val barW = slotW * 0.48f
        val radius = barW / 2f

        for (i in 0 until barCount) {
            val barH = (h * levels[i]).coerceAtLeast(barW)
            val left = i * slotW + (slotW - barW) / 2f
            val top = (h - barH) / 2f
            rect.set(left, top, left + barW, top + barH)
            canvas.drawRoundRect(rect, radius, radius, paint)
        }
    }
}
