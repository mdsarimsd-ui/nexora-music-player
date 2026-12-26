package com.lastwave.app.ui.ai

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.lastwave.app.MainActivity

/**
 * A floating "Ask AI" orb over any screen, Google-Assistant style: drag to
 * move, tap to open the assistant sheet. Needs the "display over other apps"
 * permission, requested from the AI sheet.
 */
class AiOverlayService : Service() {

    companion object {
        @Volatile
        var running = false
            private set

        fun start(context: android.content.Context) {
            if (!Settings.canDrawOverlays(context)) return
            runCatching { context.startService(Intent(context, AiOverlayService::class.java)) }
        }

        fun stop(context: android.content.Context) {
            runCatching { context.stopService(Intent(context, AiOverlayService::class.java)) }
        }
    }

    private var wm: WindowManager? = null
    private var bubble: AiBubbleView? = null
    private var params: WindowManager.LayoutParams? = null
    private var added = false

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        val windowManager = getSystemService(WINDOW_SERVICE) as? WindowManager
        if (windowManager == null) {
            stopSelf()
            return
        }
        wm = windowManager
        val density = resources.displayMetrics.density
        val touchSlopPx = (4f * density).coerceAtLeast(1f)
        val view = AiBubbleView(this)
        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (16f * density).toInt()
            y = (112f * density).toInt()
        }
        bubble = view
        params = lp
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (kotlin.math.abs(dx) > touchSlopPx || kotlin.math.abs(dy) > touchSlopPx) {
                        moved = true
                    }
                    lp.x = startX + dx
                    lp.y = startY + dy
                    runCatching { windowManager.updateViewLayout(v, lp) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        AiEntryBus.requestOpen()
                        runCatching {
                            startActivity(
                                Intent(this, MainActivity::class.java)
                                    .addFlags(
                                        Intent.FLAG_ACTIVITY_NEW_TASK or
                                            Intent.FLAG_ACTIVITY_SINGLE_TOP,
                                    ),
                            )
                        }
                    }
                    true
                }
                else -> false
            }
        }
        val attached = runCatching { windowManager.addView(view, lp) }.isSuccess
        if (!attached) {
            bubble = null
            params = null
            stopSelf()
            return
        }
        added = true
        running = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running = false
        if (added) {
            bubble?.let { view -> runCatching { wm?.removeView(view) } }
        }
        added = false
        bubble = null
        params = null
        wm = null
        super.onDestroy()
    }
}

/** The orb itself: pulsing Nexora gradient with an AI label. */
private class AiBubbleView(context: android.content.Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val orbRadius = 28f * density
    private val sweepOffset = 2.3f * density
    private val measuredSize = (86f * density).toInt().coerceAtLeast(1)
    private var phase = 0f
    private var centerX = 0f
    private var centerY = 0f
    private val sweepMatrix = Matrix()
    private var sweepShader: SweepGradient? = null

    private val animator = ValueAnimator.ofFloat(0f, (2.0 * Math.PI).toFloat()).apply {
        duration = 2600
        repeatCount = ValueAnimator.INFINITE
        interpolator = android.view.animation.LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val core = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sweep = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.3f * density
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13.5f * density
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }
    private val textBaselineOffset = -(label.fontMetrics.ascent + label.fontMetrics.descent) / 2f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        centerX = w / 2f
        centerY = h / 2f
        glow.shader = RadialGradient(
            centerX,
            centerY,
            orbRadius * 1.3f,
            intArrayOf(0x662B286A, 0x337C4DFF, 0x00FF5EA2),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        core.shader = RadialGradient(
            centerX,
            centerY,
            orbRadius,
            intArrayOf(0xFF7C4DFF.toInt(), 0xFFFF5EA2.toInt()),
            null,
            Shader.TileMode.CLAMP,
        )
        sweepShader = SweepGradient(
            centerX,
            centerY,
            intArrayOf(0x00FFFFFF, 0x88FFFFFF.toInt(), 0x00FFFFFF),
            floatArrayOf(0f, 0.18f, 0.36f),
        ).also { sweep.shader = it }
    }

    override fun onDraw(canvas: Canvas) {
        if (sweepShader == null) return
        canvas.drawCircle(
            centerX,
            centerY,
            orbRadius * (1.15f + 0.07f * kotlin.math.sin(phase)),
            glow,
        )
        canvas.drawCircle(centerX, centerY, orbRadius * 0.72f, core)
        sweepShader?.let { shader ->
            val degrees = Math.toDegrees(phase.toDouble()).toFloat()
            sweepMatrix.setRotate(degrees, centerX, centerY)
            shader.setLocalMatrix(sweepMatrix)
            canvas.drawCircle(centerX, centerY, orbRadius * 0.72f + sweepOffset, sweep)
        }
        canvas.drawText("AI", centerX, centerY + textBaselineOffset, label)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(measuredSize, measuredSize)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!animator.isStarted) animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }
}
