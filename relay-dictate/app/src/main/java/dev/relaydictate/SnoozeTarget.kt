package dev.relaydictate

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.hypot

/**
 * The drop target that appears at the bottom of the screen while the bubble is dragged.
 * Dropping the bubble on it snoozes the bubble.
 *
 * The window stays attached (invisible, untouchable) whenever the bubble is, and is added first,
 * so the bubble window always draws on top of it.
 */
class SnoozeTarget(private val context: Context, private val wm: WindowManager) {

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    private val slot = dp(SLOT_DP)
    private val ring = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(FILL)
        setStroke(dp(2), RING)
    }
    private val circle = FrameLayout(context).apply {
        background = ring
        addView(
            ImageView(context).apply {
                setImageResource(R.drawable.ic_snooze)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
            },
            FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER),
        )
    }
    private val label = TextView(context).apply {
        text = "Snooze 1 hr"
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setShadowLayer(dp(3).toFloat(), 0f, 0f, Color.BLACK)
    }
    private val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        // Room around the circle so it can grow without being clipped by the window.
        addView(FrameLayout(context).apply {
            addView(circle, FrameLayout.LayoutParams(dp(CIRCLE_DP), dp(CIRCLE_DP), Gravity.CENTER))
        }, LinearLayout.LayoutParams(slot, slot))
        addView(label)
        visibility = View.INVISIBLE
    }
    @SuppressLint("RtlHardcoded")
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.LEFT }

    private var attached = false
    var shown = false
        private set
    var active = false
        private set

    /** Screen position of the circle's center. Valid after [show]. */
    var centerX = 0
        private set
    var centerY = 0
        private set

    fun attach() {
        if (attached) return
        runCatching { wm.addView(root, params) }.onSuccess { attached = true }
    }

    fun detach() {
        if (!attached) return
        root.animate().cancel()
        root.visibility = View.INVISIBLE
        shown = false
        setActive(false)
        runCatching { wm.removeView(root) }
        attached = false
    }

    /**
     * How far the system places overlay windows from the coordinates we ask for. Some devices
     * offset them (for example by the status bar), which pushed the target off the bottom.
     * Measured from the real on-screen position the first time the target shows.
     */
    private var originY = 0

    fun show(screen: Screen) {
        if (!attached || shown) return
        shown = true
        place(screen)
        // Check where the window really landed and correct for any offset.
        root.post {
            if (!shown) return@post
            val loc = IntArray(2)
            root.getLocationOnScreen(loc)
            val measured = loc[1] - root.translationY.toInt() - params.y
            android.util.Log.d(
                DictationService.TAG,
                "snooze target: screen=$screen params.y=${params.y} onScreen=${loc[1]} offset=$measured",
            )
            if (measured != originY) {
                originY = measured
                place(screen)
            }
        }
        root.animate().cancel()
        root.alpha = 0f
        root.scaleX = 0.86f
        root.scaleY = 0.86f
        root.translationY = dp(40).toFloat()
        root.visibility = View.VISIBLE
        root.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f).setDuration(240)
            .setInterpolator(BubbleView.EMPHASIZED_DECELERATE).withEndAction(null).start()
    }

    private fun place(screen: Screen) {
        root.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        params.x = screen.width / 2 - root.measuredWidth / 2
        val top = screen.height - screen.insetBottom - dp(BOTTOM_GAP_DP) - root.measuredHeight
        params.y = top - originY
        // In window coordinates, the same space the bubble's params use.
        centerX = params.x + root.measuredWidth / 2
        centerY = params.y + slot / 2
        runCatching { wm.updateViewLayout(root, params) }
    }

    fun hide() {
        if (!shown) return
        shown = false
        setActive(false)
        root.animate().cancel()
        root.animate().alpha(0f).scaleX(0.86f).scaleY(0.86f).translationY(dp(40).toFloat()).setDuration(160)
            .setInterpolator(BubbleView.EMPHASIZED_ACCELERATE)
            .withEndAction { root.visibility = View.INVISIBLE }.start()
    }

    /** Whether a point is close enough for the bubble to lock onto the target. */
    fun captures(x: Float, y: Float): Boolean =
        shown && hypot(x - centerX, y - centerY) < dp(if (active) RELEASE_DP else CAPTURE_DP)

    fun setActive(on: Boolean) {
        if (active == on) return
        active = on
        ring.setStroke(dp(2), if (on) BubbleView.ACCENT else RING)
        val s = if (on) 1.3f else 1f
        circle.animate().scaleX(s).scaleY(s).setDuration(if (on) 200 else 160)
            .setInterpolator(if (on) OvershootInterpolator(1.8f) else BubbleView.EMPHASIZED_DECELERATE).start()
    }

    companion object {
        private const val CIRCLE_DP = 60
        private const val SLOT_DP = 84
        private const val BOTTOM_GAP_DP = 48
        /** The bubble locks on inside this radius and lets go outside the larger one, so it doesn't flicker. */
        private const val CAPTURE_DP = 64
        private const val RELEASE_DP = 84
        private val FILL = Color.parseColor("#CC1E1B26")
        private val RING = Color.parseColor("#B3FFFFFF")
    }
}

/** Display size and system-bar insets in the coordinate space the overlay windows use. */
data class Screen(
    val width: Int,
    val height: Int,
    val insetLeft: Int,
    val insetTop: Int,
    val insetRight: Int,
    val insetBottom: Int,
)
