package dev.relaydictate

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

/** The floating control. Built in code so the overlay needs no layout inflation or theme. */
@SuppressLint("ViewConstructor")
class BubbleView(
    context: Context,
    private val onTap: () -> Unit,
    private val onLongPress: () -> Unit,
    private val onCancel: () -> Unit,
    private val onDone: () -> Unit,
    private val onDragStart: () -> Unit,
    private val onDrag: (dx: Int, dy: Int) -> Unit,
    /** Velocity of the finger at release, in px/s. */
    private val onDragEnd: (vx: Float, vy: Float) -> Unit,
) : LinearLayout(context) {

    enum class Mode { IDLE, RECORDING, PROCESSING, MESSAGE, FAILED }

    var mode = Mode.IDLE
        private set

    private val bg = GradientDrawable().apply { setColor(SURFACE) }
    private val cancelButton = roundButton(R.drawable.ic_close, CANCEL_BG).apply { setOnClickListener { onCancel() } }
    private val doneButton = roundButton(R.drawable.ic_check, ACCENT).apply {
        imageTintList = ColorStateList.valueOf(ON_ACCENT)
        setOnClickListener { onDone() }
    }
    private val center = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
    }
    private val mic = ImageView(context).apply {
        setImageResource(R.drawable.ic_mic)
        imageTintList = ColorStateList.valueOf(ACCENT)
    }
    private val failIcon = ImageView(context).apply {
        setImageResource(R.drawable.ic_close)
        imageTintList = ColorStateList.valueOf(ERROR)
    }
    private val level = LevelView(context)
    private val timer = label()
    private val spinner = ProgressBar(context).apply {
        isIndeterminate = true
        indeterminateTintList = ColorStateList.valueOf(ACCENT)
    }
    private val status = label().apply {
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = bg
        elevation = dp(6).toFloat()
        center.addView(mic, LayoutParams(dp(26), dp(26)))
        center.addView(failIcon, LayoutParams(dp(26), dp(26)))
        center.addView(level, LayoutParams(dp(56), dp(28)).apply { marginEnd = dp(8) })
        center.addView(timer)
        center.addView(spinner, LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(10) })
        center.addView(status, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(cancelButton, LayoutParams(dp(40), dp(40)))
        addView(center, LayoutParams(LayoutParams.WRAP_CONTENT, dp(BUBBLE_DP)))
        addView(doneButton, LayoutParams(dp(40), dp(40)))
        attachDrag(center)
        setMode(Mode.IDLE)
    }

    fun setMode(newMode: Mode, text: String = "") {
        mode = newMode
        val idle = newMode == Mode.IDLE
        // FAILED reuses the compact idle circle, with an X in place of the mic.
        val compact = idle || newMode == Mode.FAILED
        cancelButton.visibility = if (newMode == Mode.RECORDING || newMode == Mode.PROCESSING) VISIBLE else GONE
        doneButton.visibility = if (newMode == Mode.RECORDING) VISIBLE else GONE
        mic.visibility = if (idle) VISIBLE else GONE
        failIcon.visibility = if (newMode == Mode.FAILED) VISIBLE else GONE
        level.visibility = if (newMode == Mode.RECORDING) VISIBLE else GONE
        timer.visibility = if (newMode == Mode.RECORDING) VISIBLE else GONE
        spinner.visibility = if (newMode == Mode.PROCESSING) VISIBLE else GONE
        status.visibility = if (newMode == Mode.PROCESSING || newMode == Mode.MESSAGE) VISIBLE else GONE
        status.text = text
        status.maxWidth = dp(220)
        if (newMode == Mode.RECORDING) {
            level.reset()
            timer.text = "0:00"
        }
        if (compact) {
            setPadding(0, 0, 0, 0)
            center.setPadding(0, 0, 0, 0)
            center.layoutParams = LayoutParams(dp(BUBBLE_DP), dp(BUBBLE_DP))
        } else {
            setPadding(dp(6), 0, dp(6), 0)
            center.setPadding(dp(12), 0, dp(12), 0)
            center.layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, dp(BUBBLE_DP))
        }
        bg.cornerRadius = dp(BUBBLE_DP / 2).toFloat()
        alpha = if (idle) 0.92f else 1f
        requestLayout()
    }

    fun setElapsed(ms: Long) {
        val s = ms / 1000
        timer.text = "%d:%02d".format(s / 60, s % 60)
    }

    fun pushLevel(rms: Float) = level.push(rms)

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDrag(target: View) {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()
        var downX = 0f
        var downY = 0f
        var lastX = 0f
        var lastY = 0f
        var dragging = false
        var longPressed = false
        var velocity: VelocityTracker? = null
        // The window moves under the finger, so track raw screen coordinates.
        fun track(e: MotionEvent) {
            val copy = MotionEvent.obtain(e).apply { setLocation(e.rawX, e.rawY) }
            velocity?.addMovement(copy)
            copy.recycle()
        }
        fun endDrag() {
            val v = velocity
            velocity = null
            v?.computeCurrentVelocity(1000)
            onDragEnd(v?.xVelocity ?: 0f, v?.yVelocity ?: 0f)
            v?.recycle()
        }
        val longPress = Runnable {
            if (!dragging) {
                longPressed = true
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                onLongPress()
            }
        }
        target.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; lastX = downX; lastY = downY
                    dragging = false; longPressed = false
                    velocity?.recycle()
                    velocity = VelocityTracker.obtain()
                    track(e)
                    postDelayed(longPress, longPressMs)
                }
                MotionEvent.ACTION_MOVE -> {
                    track(e)
                    if (!dragging && (abs(e.rawX - downX) > slop || abs(e.rawY - downY) > slop)) {
                        dragging = true
                        removeCallbacks(longPress)
                        onDragStart()
                    }
                    if (dragging) {
                        onDrag((e.rawX - lastX).toInt(), (e.rawY - lastY).toInt())
                        lastX = e.rawX; lastY = e.rawY
                    }
                }
                MotionEvent.ACTION_UP -> {
                    removeCallbacks(longPress)
                    track(e)
                    when {
                        dragging -> endDrag()
                        !longPressed -> onTap()
                    }
                    velocity?.recycle(); velocity = null
                }
                MotionEvent.ACTION_CANCEL -> {
                    removeCallbacks(longPress)
                    if (dragging) endDrag()
                    velocity?.recycle(); velocity = null
                }
            }
            true
        }
    }

    private fun roundButton(icon: Int, color: Int) = ImageView(context).apply {
        setImageResource(icon)
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
        val p = dp(9)
        setPadding(p, p, p, p)
        imageTintList = ColorStateList.valueOf(Color.WHITE)
    }

    private fun label() = TextView(context).apply {
        setTextColor(ON_SURFACE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** A small scrolling bar meter of recent input loudness. */
    private class LevelView(context: Context) : View(context) {
        private val levels = FloatArray(9)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ACCENT }
        private val rect = RectF()

        fun reset() { levels.fill(0f); invalidate() }

        fun push(rms: Float) {
            System.arraycopy(levels, 1, levels, 0, levels.size - 1)
            // Map -60..-20 dBFS onto 0..1. Mic levels vary a lot between phones: VOICE_RECOGNITION
            // on a Nothing Phone 2 gives speech RMS around 0.003, which a linear scale barely shows.
            val db = 20f * log10(max(rms, 1e-6f))
            levels[levels.size - 1] = ((db + 60f) / 40f).coerceIn(0f, 1f)
            postInvalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val n = levels.size
            val slot = width / n.toFloat()
            val barW = slot * 0.55f
            val minH = height * 0.12f
            for (i in 0 until n) {
                val h = minH + (height - minH) * levels[i]
                val x = i * slot + (slot - barW) / 2
                rect.set(x, (height - h) / 2, x + barW, (height + h) / 2)
                canvas.drawRoundRect(rect, barW / 2, barW / 2, paint)
            }
        }
    }

    companion object {
        const val BUBBLE_DP = 52
        val SURFACE = Color.parseColor("#2E2940")
        val ON_SURFACE = Color.parseColor("#ECE6F5")
        val ACCENT = Color.parseColor("#F0A6DC")
        val ON_ACCENT = Color.parseColor("#3A1233")
        val CANCEL_BG = Color.parseColor("#4A4360")
        val ERROR = Color.parseColor("#FFB4AB")
    }
}
