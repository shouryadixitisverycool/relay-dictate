package dev.relaydictate

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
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
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.loadingindicator.LoadingIndicator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The floating control. Built in code so the overlay needs no layout inflation or activity theme,
 * using Material 3 Expressive motion (morphing LoadingIndicator, emphasized pill morphing,
 * 3D toolbar flip, and smoothly eased audio waveform).
 */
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
    /** Called when the outer overlay window needs a new width in px to host the pill without edge jitter. */
    private val onWindowWidthChanged: (windowWidthPx: Int) -> Unit = {},
) : FrameLayout(context) {

    enum class Mode { IDLE, RECORDING, PROCESSING, MESSAGE, FAILED }

    var mode = Mode.IDLE
        private set

    private var statusText = ""
    private var anchoredRight = true
    private val shadowPad = dp(SHADOW_PAD_DP)
    private val bubblePx = dp(BUBBLE_DP)
    private val flipHalfHeight = dp(12).toFloat()

    private var currentPillWidth = bubblePx
    private var targetPillWidth = bubblePx
    private var currentWindowWidth = bubblePx + shadowPad * 2

    private var morphAnim: ValueAnimator? = null
    private var contentAnim: ValueAnimator? = null
    private var statusCrossfadeAnim: ValueAnimator? = null
    private var failAnim: ValueAnimator? = null
    private var snoozeAnim: ValueAnimator? = null

    private val bg = GradientDrawable().apply {
        setColor(SURFACE)
        cornerRadius = dp(BUBBLE_DP / 2).toFloat()
    }

    /** The visible Material pill; clips content to its rounded outline while morphing width. */
    private val pill = FrameLayout(context).apply {
        background = bg
        elevation = dp(6).toFloat()
        clipToOutline = true
        clipChildren = true
    }

    // ---------------------------------------------------------------- compact layer (IDLE / FAILED)

    private val mic = ImageView(context).apply {
        setImageResource(R.drawable.ic_mic)
        imageTintList = ColorStateList.valueOf(ACCENT)
    }

    private val failIcon = ImageView(context).apply {
        setImageResource(R.drawable.ic_close)
        imageTintList = ColorStateList.valueOf(ERROR)
        visibility = GONE
    }

    private val compactLayer = FrameLayout(context).apply {
        contentDescription = "Start dictation"
        addView(mic, LayoutParams(dp(26), dp(26), Gravity.CENTER))
        addView(failIcon, LayoutParams(dp(26), dp(26), Gravity.CENTER))
        setOnClickListener { onTap() }
    }

    // ---------------------------------------------------------------- expanded layer (RECORDING / PROCESSING / MESSAGE)

    private val cancelButton = roundButton(R.drawable.ic_close, CANCEL_BG).apply {
        contentDescription = "Cancel dictation"
        setOnClickListener { onCancel() }
        attachPressFeedback(this)
    }

    private val level = LevelView(context)

    private val timer = label().apply {
        // Tabular figures prevent horizontal jitter as seconds tick.
        fontFeatureSettings = "tnum"
        text = "0:00"
    }

    private val recordingContent = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(level, LinearLayout.LayoutParams(dp(58), dp(28)).apply { marginEnd = dp(8) })
        addView(timer, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    private val status = label().apply {
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }

    private val centerSlot = FrameLayout(context).apply {
        setPadding(dp(12), 0, dp(12), 0)
        addView(recordingContent, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        addView(status, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        setOnClickListener { onTap() }
    }

    private val primarySubtleBg = View(context).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(CANCEL_BG)
        }
    }

    private val primaryFillBg = View(context).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ACCENT)
        }
    }

    private val doneIcon = ImageView(context).apply {
        setImageResource(R.drawable.ic_check)
        imageTintList = ColorStateList.valueOf(ON_ACCENT)
        val p = dp(9)
        setPadding(p, p, p, p)
    }

    /** Material 3 Expressive morphing polygon loading indicator, matching T3 Code Android. */
    private val loadingIndicator = LoadingIndicator(
        ContextThemeWrapper(context, com.google.android.material.R.style.Theme_Material3_Dark_NoActionBar),
    ).apply {
        indicatorSize = dp(24)
        containerWidth = dp(40)
        containerHeight = dp(40)
        containerColor = Color.TRANSPARENT
        setIndicatorColor(ACCENT)
        visibility = GONE
        alpha = 0f
    }

    /** Trailing action slot: checkmark on accent circle while recording, crossfades to subtle circle + M3 LoadingIndicator while transcribing. */
    private val primarySlot = FrameLayout(context).apply {
        contentDescription = "Finish dictation"
        addView(primarySubtleBg, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(primaryFillBg, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(doneIcon, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(loadingIndicator, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
        setOnClickListener { if (mode == Mode.RECORDING) onDone() }
        attachPressFeedback(this)
    }

    private val expandedLayer = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(6), 0, dp(6), 0)
        addView(cancelButton, LinearLayout.LayoutParams(dp(40), dp(40)))
        addView(centerSlot, LinearLayout.LayoutParams(0, bubblePx, 1f))
        addView(primarySlot, LinearLayout.LayoutParams(dp(40), dp(40)))
        visibility = GONE
    }

    init {
        clipChildren = false
        clipToPadding = false
        setPadding(shadowPad, shadowPad, shadowPad, shadowPad)

        val camDist = 2400f * resources.displayMetrics.density
        compactLayer.cameraDistance = camDist
        expandedLayer.cameraDistance = camDist

        pill.addView(compactLayer, LayoutParams(bubblePx, bubblePx, edgeGravity()))
        pill.addView(expandedLayer, LayoutParams(bubblePx, bubblePx, edgeGravity()))
        addView(pill, LayoutParams(bubblePx, bubblePx, edgeGravity()))

        attachDrag(compactLayer)
        attachDrag(centerSlot)
        applyModeImmediate(Mode.IDLE, "")
    }

    override fun onDetachedFromWindow() {
        commitModeImmediate()
        level.stopLoop()
        super.onDetachedFromWindow()
    }

    /** Width of the outer overlay window (including shadow padding) currently needed by the bubble. */
    fun requiredWindowWidth(): Int = currentWindowWidth

    /** Height of the outer overlay window (including shadow padding). */
    fun requiredWindowHeight(): Int = bubblePx + shadowPad * 2

    /** Sets which screen edge the pill expands away from so the anchored side stays pixel-locked. */
    fun setAnchoredRight(right: Boolean) {
        if (anchoredRight == right) return
        anchoredRight = right
        val g = edgeGravity()
        (pill.layoutParams as LayoutParams).gravity = g
        (compactLayer.layoutParams as LayoutParams).gravity = g
        (expandedLayer.layoutParams as LayoutParams).gravity = g
        pill.requestLayout()
    }

    /** Runs a quick Material 3 spring pop-in when the overlay attaches to the screen. */
    fun animateEntrance() {
        pill.animate().cancel()
        if (!animatorsEnabled()) {
            pill.scaleX = 1f
            pill.scaleY = 1f
            pill.alpha = targetPillAlpha(mode)
            return
        }
        pill.scaleX = 0.72f
        pill.scaleY = 0.72f
        pill.alpha = 0f
        pill.animate()
            .scaleX(1f)
            .scaleY(1f)
            .alpha(targetPillAlpha(mode))
            .setDuration(240)
            .setInterpolator(OvershootInterpolator(1.25f))
            .start()
    }

    /** Shrinks the pill away when dropped on the snooze target, then invokes [onEnd] if not cancelled. */
    fun animateSnoozeOut(onEnd: () -> Unit) {
        cancelAnimations()
        compactLayer.isEnabled = false
        compactLayer.isClickable = false
        centerSlot.isEnabled = false
        centerSlot.isClickable = false
        cancelButton.isEnabled = false
        cancelButton.isClickable = false
        primarySlot.isEnabled = false
        primarySlot.isClickable = false
        if (!animatorsEnabled()) {
            onEnd()
            return
        }
        val startScaleX = pill.scaleX
        val startScaleY = pill.scaleY
        val startAlpha = pill.alpha
        snoozeAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180
            interpolator = EMPHASIZED_ACCELERATE
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                val inv = 1f - f
                pill.scaleX = startScaleX * inv
                pill.scaleY = startScaleY * inv
                pill.alpha = startAlpha * inv
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (snoozeAnim === animation) snoozeAnim = null
                    if (!cancelled) onEnd()
                }
            })
            start()
        }
    }

    /** Cancels any active morph immediately and commits to the target size (used before dragging). */
    fun finishMorph() {
        if (morphAnim == null && contentAnim == null && statusCrossfadeAnim == null && failAnim == null && snoozeAnim == null) return
        commitModeImmediate()
    }

    /** Cancels all animations and snaps the visual hierarchy to the current mode and screen bounds. */
    fun commitModeImmediate() {
        cancelAnimations()
        applyModeImmediate(mode, statusText)
    }

    fun cancelAnimations() {
        morphAnim?.cancel(); morphAnim = null
        contentAnim?.cancel(); contentAnim = null
        statusCrossfadeAnim?.cancel(); statusCrossfadeAnim = null
        failAnim?.cancel(); failAnim = null
        snoozeAnim?.cancel(); snoozeAnim = null
        pill.animate().cancel()
        status.animate().cancel()
        cancelButton.animate().cancel()
        primarySlot.animate().cancel()
    }

    fun setMode(newMode: Mode, text: String = "") {
        val prevMode = mode
        val prevText = statusText
        if (newMode == prevMode && text == prevText) return

        mode = newMode
        statusText = text

        if (newMode == Mode.RECORDING && prevMode != Mode.RECORDING) {
            level.reset()
            timer.text = "0:00"
        }

        if (!isAttachedToWindow || !animatorsEnabled()) {
            commitModeImmediate()
            return
        }

        val wasCompact = isCompact(prevMode)
        val nowCompact = isCompact(newMode)

        when {
            prevMode == Mode.PROCESSING && newMode == Mode.PROCESSING && text != prevText -> {
                animateStatusTextUpdate(text)
            }
            wasCompact && nowCompact -> {
                animateCompactSwap(newMode)
            }
            !wasCompact && !nowCompact -> {
                animateExpandedTransition(prevMode, newMode, text)
            }
            else -> {
                animateCompactExpandedMorph(wasCompact, newMode, text)
            }
        }
    }

    fun setElapsed(ms: Long) {
        val s = ms / 1000
        timer.text = "%d:%02d".format(s / 60, s % 60)
    }

    fun pushLevel(rms: Float) = level.push(rms)

    // ---------------------------------------------------------------- transitions

    private fun applyModeImmediate(m: Mode, text: String) {
        val compact = isCompact(m)
        status.text = text
        status.maxWidth = maxStatusWidth()

        compactLayer.visibility = if (compact) VISIBLE else GONE
        compactLayer.isEnabled = compact
        compactLayer.isClickable = compact
        compactLayer.contentDescription = if (m == Mode.FAILED) "No speech detected" else "Start dictation"
        compactLayer.alpha = 1f
        compactLayer.rotationX = 0f
        compactLayer.translationY = 0f
        mic.visibility = if (m == Mode.IDLE) VISIBLE else GONE
        mic.alpha = 1f; mic.scaleX = 1f; mic.scaleY = 1f
        failIcon.visibility = if (m == Mode.FAILED) VISIBLE else GONE
        failIcon.alpha = 1f; failIcon.scaleX = 1f; failIcon.scaleY = 1f; failIcon.translationX = 0f

        expandedLayer.visibility = if (compact) GONE else VISIBLE
        expandedLayer.alpha = 1f
        expandedLayer.rotationX = 0f
        expandedLayer.translationY = 0f

        configureExpandedControls(m, interactive = !compact)
        setButtonWidth(cancelButton, dp(40))
        setButtonWidth(primarySlot, dp(40))
        cancelButton.alpha = 1f; cancelButton.scaleX = 1f; cancelButton.scaleY = 1f
        primarySlot.alpha = 1f; primarySlot.scaleX = 1f; primarySlot.scaleY = 1f

        recordingContent.visibility = if (m == Mode.RECORDING) VISIBLE else GONE
        recordingContent.alpha = 1f
        recordingContent.translationY = 0f
        status.visibility = if (m == Mode.PROCESSING || m == Mode.MESSAGE) VISIBLE else GONE
        status.alpha = 1f
        status.translationY = 0f

        val isProcessing = m == Mode.PROCESSING
        primaryFillBg.alpha = if (isProcessing) 0f else 1f
        doneIcon.visibility = if (m == Mode.RECORDING) VISIBLE else GONE
        doneIcon.alpha = 1f; doneIcon.scaleX = 1f; doneIcon.scaleY = 1f
        loadingIndicator.visibility = if (isProcessing) VISIBLE else GONE
        loadingIndicator.alpha = if (isProcessing) 1f else 0f
        loadingIndicator.scaleX = 1f; loadingIndicator.scaleY = 1f

        if (m != Mode.RECORDING) level.stopLoop()

        val targetW = measureTargetPillWidth(m, text)
        currentPillWidth = targetW
        targetPillWidth = targetW
        setPillWidth(targetW)
        setExpandedLayerWidth(targetW)
        pill.alpha = targetPillAlpha(m)
        pill.scaleX = 1f
        pill.scaleY = 1f
        scaleX = 1f
        scaleY = 1f
        alpha = 1f
        updateWindowWidth(targetW + shadowPad * 2)
    }

    /**
     * Morphs smoothly between the compact circle (IDLE/FAILED) and the expanded pill
     * (RECORDING/PROCESSING/MESSAGE), combining an edge-anchored pill width morph with
     * T3 Code's 3D vertical toolbar flip (`rotateX` + `translateY` + `opacity`).
     */
    private fun animateCompactExpandedMorph(fromCompact: Boolean, newMode: Mode, text: String) {
        val wasCompactVisible = compactLayer.visibility == VISIBLE
        val wasExpandedVisible = expandedLayer.visibility == VISIBLE
        val startCompactAlpha = if (wasCompactVisible) compactLayer.alpha else 0f
        val startCompactRot = if (wasCompactVisible) compactLayer.rotationX else 75f
        val startExpandedAlpha = if (wasExpandedVisible) expandedLayer.alpha else 0f
        val startExpandedRot = if (wasExpandedVisible) expandedLayer.rotationX else -75f
        val startScaleX = pill.scaleX
        val startScaleY = pill.scaleY
        val startAlpha = pill.alpha
        val prevExpandedW = expandedLayer.layoutParams.width

        cancelAnimations()

        val expanding = fromCompact
        val fromW = currentPillWidth
        // Gate all touches on both layers during the short morph so a fast double-tap cannot
        // accidentally hit Cancel/Done before the expanded controls appear, or restart recording mid-collapse.
        compactLayer.isEnabled = false
        compactLayer.isClickable = false
        centerSlot.isEnabled = false
        centerSlot.isClickable = false

        if (expanding) {
            status.text = text
            status.maxWidth = maxStatusWidth()
            configureExpandedControls(newMode, interactive = false)
            setButtonWidth(cancelButton, dp(40))
            setButtonWidth(primarySlot, dp(40))
            cancelButton.alpha = 1f; cancelButton.scaleX = 1f; cancelButton.scaleY = 1f
            primarySlot.alpha = 1f; primarySlot.scaleX = 1f; primarySlot.scaleY = 1f
            recordingContent.visibility = if (newMode == Mode.RECORDING) VISIBLE else GONE
            recordingContent.alpha = 1f
            recordingContent.translationY = 0f
            status.visibility = if (newMode == Mode.PROCESSING || newMode == Mode.MESSAGE) VISIBLE else GONE
            status.alpha = 1f
            status.translationY = 0f

            val isProcessing = newMode == Mode.PROCESSING
            primaryFillBg.alpha = if (isProcessing) 0f else 1f
            doneIcon.visibility = if (newMode == Mode.RECORDING) VISIBLE else GONE
            doneIcon.alpha = 1f; doneIcon.scaleX = 1f; doneIcon.scaleY = 1f
            loadingIndicator.visibility = if (isProcessing) VISIBLE else GONE
            loadingIndicator.alpha = if (isProcessing) 1f else 0f
            loadingIndicator.scaleX = 1f; loadingIndicator.scaleY = 1f
        } else {
            cancelButton.isEnabled = false
            cancelButton.isClickable = false
            primarySlot.isEnabled = false
            primarySlot.isClickable = false
            compactLayer.contentDescription = if (newMode == Mode.FAILED) "No speech detected" else "Start dictation"
            mic.visibility = if (newMode == Mode.IDLE) VISIBLE else GONE
            mic.alpha = 1f; mic.scaleX = 1f; mic.scaleY = 1f
            failIcon.visibility = if (newMode == Mode.FAILED) VISIBLE else GONE
            failIcon.alpha = 1f; failIcon.scaleX = 1f; failIcon.scaleY = 1f; failIcon.translationX = 0f
        }

        val toW = measureTargetPillWidth(newMode, text)
        targetPillWidth = toW

        // Keep expandedLayer at its full expanded width during the morph so buttons and text
        // never squish or reflow while the pill outline masks them cleanly, including mid-expand cancels.
        val fixedExpandedW = if (expanding) toW else max(fromW, prevExpandedW)
        setExpandedLayerWidth(fixedExpandedW)

        // Expand the overlay window once upfront to max(fromW, toW) so the anchored edge never shifts.
        val hostWindowW = max(fromW, toW) + shadowPad * 2
        updateWindowWidth(hostWindowW)

        // Initialize starting flip state before exposing both layers to avoid a 1-frame overlap flash.
        applyFlip(compactLayer, fromDeg = startCompactRot, toDeg = startCompactRot, fromAlpha = startCompactAlpha, toAlpha = startCompactAlpha, progress = 0f)
        applyFlip(expandedLayer, fromDeg = startExpandedRot, toDeg = startExpandedRot, fromAlpha = startExpandedAlpha, toAlpha = startExpandedAlpha, progress = 0f)
        compactLayer.visibility = VISIBLE
        expandedLayer.visibility = VISIBLE

        val endAlpha = targetPillAlpha(newMode)

        morphAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (expanding) MORPH_EXPAND_MS else MORPH_COLLAPSE_MS
            interpolator = EMPHASIZED_DECELERATE
            addUpdateListener { anim ->
                val t = anim.animatedFraction
                val eased = anim.animatedValue as Float
                val w = (fromW + (toW - fromW) * eased).roundToInt()
                currentPillWidth = w
                setPillWidth(w)
                pill.alpha = startAlpha + (endAlpha - startAlpha) * eased
                pill.scaleX = startScaleX + (1f - startScaleX) * eased
                pill.scaleY = startScaleY + (1f - startScaleY) * eased

                if (expanding) {
                    // Compact circle flips up and fades out over the first 45% of the morph.
                    val outP = (t / 0.45f).coerceIn(0f, 1f)
                    applyFlip(
                        compactLayer,
                        fromDeg = startCompactRot,
                        toDeg = 75f,
                        fromAlpha = startCompactAlpha,
                        toAlpha = 0f,
                        progress = outP,
                    )
                    // Expanded controls flip in from below over 25%..100%.
                    val inP = ((t - 0.25f) / 0.75f).coerceIn(0f, 1f)
                    applyFlip(
                        expandedLayer,
                        fromDeg = startExpandedRot,
                        toDeg = 0f,
                        fromAlpha = startExpandedAlpha,
                        toAlpha = 1f,
                        progress = CUBIC_OUT.getInterpolation(inP),
                    )
                } else {
                    // Expanded controls flip out over the first 42%.
                    val outP = (t / 0.42f).coerceIn(0f, 1f)
                    applyFlip(
                        expandedLayer,
                        fromDeg = startExpandedRot,
                        toDeg = -75f,
                        fromAlpha = startExpandedAlpha,
                        toAlpha = 0f,
                        progress = outP,
                    )
                    // Compact icon flips back in over 30%..100%.
                    val inP = ((t - 0.30f) / 0.70f).coerceIn(0f, 1f)
                    applyFlip(
                        compactLayer,
                        fromDeg = startCompactRot,
                        toDeg = 0f,
                        fromAlpha = startCompactAlpha,
                        toAlpha = 1f,
                        progress = CUBIC_OUT.getInterpolation(inP),
                    )
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (morphAnim === animation) morphAnim = null
                    if (cancelled) return
                    applyModeImmediate(newMode, text)
                    if (newMode == Mode.FAILED) playFailAccent()
                }
            })
            start()
        }
    }

    /**
     * Smoothly transitions between two expanded modes (most commonly RECORDING -> PROCESSING),
     * matching T3 Code's ComposerDictationControl:
     * - center crossfades waveform+timer out and status text in (220 ms cubic-out),
     * - trailing primary circle fill dissolves to subtle container while checkmark morphs into
     *   the Material 3 Expressive LoadingIndicator,
     * - pill width smoothly glides to fit the new content.
     */
    private fun animateExpandedTransition(prevMode: Mode, newMode: Mode, text: String) {
        val startScaleX = pill.scaleX
        val startScaleY = pill.scaleY
        val startPillAlpha = pill.alpha
        val hadCancel = cancelButton.visibility == VISIBLE
        val hadPrimary = primarySlot.visibility == VISIBLE
        val startCancelW = if (hadCancel) cancelButton.layoutParams.width else 0
        val startPrimaryW = if (hadPrimary) primarySlot.layoutParams.width else 0
        val wasStatusShowing = prevMode == Mode.PROCESSING || prevMode == Mode.MESSAGE
        val swapStatusMidpoint = wasStatusShowing && (newMode == Mode.PROCESSING || newMode == Mode.MESSAGE)

        cancelAnimations()

        // Ensure any interrupted compact<->expanded flip leaves expandedLayer clean and compactLayer hidden.
        compactLayer.visibility = GONE
        compactLayer.alpha = 1f; compactLayer.rotationX = 0f; compactLayer.translationY = 0f
        compactLayer.isEnabled = false; compactLayer.isClickable = false
        expandedLayer.visibility = VISIBLE
        expandedLayer.alpha = 1f; expandedLayer.rotationX = 0f; expandedLayer.translationY = 0f

        val fromW = currentPillWidth
        val toW = measureTargetPillWidth(newMode, text)
        targetPillWidth = toW
        if (!swapStatusMidpoint) {
            status.text = text
            status.maxWidth = maxStatusWidth()
        }

        val hostWindowW = max(fromW, toW) + shadowPad * 2
        updateWindowWidth(hostWindowW)

        val showCancel = newMode == Mode.RECORDING || newMode == Mode.PROCESSING
        val showPrimary = newMode == Mode.RECORDING || newMode == Mode.PROCESSING
        val fadeOutCancel = hadCancel && !showCancel
        val fadeOutPrimary = hadPrimary && !showPrimary
        val buttonPx = dp(40)

        cancelButton.visibility = if (showCancel || fadeOutCancel) VISIBLE else GONE
        cancelButton.isEnabled = showCancel
        cancelButton.isClickable = showCancel
        if (showCancel) {
            setButtonWidth(cancelButton, buttonPx)
            cancelButton.alpha = 1f; cancelButton.scaleX = 1f; cancelButton.scaleY = 1f
        }

        primarySlot.visibility = if (showPrimary || fadeOutPrimary) VISIBLE else GONE
        primarySlot.isEnabled = newMode == Mode.RECORDING
        primarySlot.isClickable = newMode == Mode.RECORDING
        updatePrimaryAccessibility(newMode)
        if (showPrimary) {
            setButtonWidth(primarySlot, buttonPx)
            primarySlot.alpha = 1f; primarySlot.scaleX = 1f; primarySlot.scaleY = 1f
        }

        centerSlot.isEnabled = true
        centerSlot.isClickable = true

        val toProcessing = newMode == Mode.PROCESSING
        val fromRecording = prevMode == Mode.RECORDING
        val toRecording = newMode == Mode.RECORDING

        val startFillAlpha = primaryFillBg.alpha
        val endFillAlpha = if (toRecording) 1f else 0f
        val startRecAlpha = if (fromRecording) recordingContent.alpha else 0f
        val endRecAlpha = if (toRecording) 1f else 0f
        val startStatusAlpha = if (wasStatusShowing) status.alpha else 0f
        val endStatusAlpha = if (toProcessing || newMode == Mode.MESSAGE) 1f else 0f
        val startDoneAlpha = if (fromRecording) doneIcon.alpha else 0f
        val endDoneAlpha = if (toRecording) 1f else 0f
        val startLoadAlpha = if (prevMode == Mode.PROCESSING) loadingIndicator.alpha else 0f
        val endLoadAlpha = if (toProcessing) 1f else 0f
        val startCancelAlpha = cancelButton.alpha
        val startPrimaryAlpha = primarySlot.alpha
        val endPillAlpha = targetPillAlpha(newMode)
        val shiftPx = dp(8).toFloat()

        // Initialize newly exposed views before making them VISIBLE to avoid a 1-frame flash.
        if (fromRecording || toRecording) {
            recordingContent.alpha = startRecAlpha
            recordingContent.visibility = VISIBLE
        }
        if (toProcessing || newMode == Mode.MESSAGE) {
            status.alpha = startStatusAlpha
            status.visibility = VISIBLE
        }
        if (toProcessing) {
            loadingIndicator.alpha = startLoadAlpha
            val loadS = 0.65f + 0.35f * startLoadAlpha
            loadingIndicator.scaleX = loadS
            loadingIndicator.scaleY = loadS
            loadingIndicator.visibility = VISIBLE
        }
        if (fromRecording || toRecording) {
            doneIcon.alpha = startDoneAlpha
            doneIcon.visibility = VISIBLE
        }

        // If an expand was interrupted early (fromW still tiny), keep expandedLayer at toW so text does not reflow.
        val minContentW = (if (showCancel || showPrimary || fadeOutCancel || fadeOutPrimary) buttonPx * 2 else 0) + dp(80)
        val holdExpandedAtTarget = fromW < minContentW && toW > fromW
        if (holdExpandedAtTarget) setExpandedLayerWidth(toW)

        var swappedStatus = false
        contentAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = DICTATION_CROSSFADE_MS
            interpolator = CUBIC_OUT
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                val t = anim.animatedFraction
                val w = (fromW + (toW - fromW) * f).roundToInt()
                currentPillWidth = w
                setPillWidth(w)
                if (!holdExpandedAtTarget) {
                    val layerW = if (swapStatusMidpoint && !swappedStatus && toW < fromW) max(w, fromW) else w
                    setExpandedLayerWidth(layerW)
                }
                pill.alpha = startPillAlpha + (endPillAlpha - startPillAlpha) * f
                pill.scaleX = startScaleX + (1f - startScaleX) * f
                pill.scaleY = startScaleY + (1f - startScaleY) * f

                recordingContent.alpha = startRecAlpha + (endRecAlpha - startRecAlpha) * f
                recordingContent.translationY = if (fromRecording && !toRecording) -shiftPx * f else shiftPx * (1f - f)

                if (swapStatusMidpoint) {
                    if (t < 0.38f) {
                        val p = (t / 0.38f).coerceIn(0f, 1f)
                        status.alpha = startStatusAlpha * (1f - p)
                        status.translationY = -shiftPx * 0.75f * p
                    } else {
                        if (!swappedStatus) {
                            swappedStatus = true
                            status.text = text
                            status.maxWidth = maxStatusWidth()
                        }
                        val p = CUBIC_OUT.getInterpolation(((t - 0.38f) / 0.62f).coerceIn(0f, 1f))
                        status.alpha = p
                        status.translationY = shiftPx * 0.75f * (1f - p)
                    }
                } else {
                    status.alpha = startStatusAlpha + (endStatusAlpha - startStatusAlpha) * f
                    status.translationY = if (toProcessing || newMode == Mode.MESSAGE) shiftPx * (1f - f) else -shiftPx * f
                }

                if (fadeOutCancel) {
                    cancelButton.alpha = startCancelAlpha * (1f - f)
                    setButtonWidth(cancelButton, (startCancelW * (1f - f)).roundToInt())
                }
                if (fadeOutPrimary) {
                    primarySlot.alpha = startPrimaryAlpha * (1f - f)
                    setButtonWidth(primarySlot, (startPrimaryW * (1f - f)).roundToInt())
                }

                if (showPrimary) {
                    primaryFillBg.alpha = startFillAlpha + (endFillAlpha - startFillAlpha) * f
                    val doneA = startDoneAlpha + (endDoneAlpha - startDoneAlpha) * f
                    doneIcon.alpha = doneA
                    val doneS = 0.65f + 0.35f * doneA
                    doneIcon.scaleX = doneS
                    doneIcon.scaleY = doneS

                    val loadA = startLoadAlpha + (endLoadAlpha - startLoadAlpha) * f
                    loadingIndicator.alpha = loadA
                    val loadS = 0.65f + 0.35f * loadA
                    loadingIndicator.scaleX = loadS
                    loadingIndicator.scaleY = loadS
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (contentAnim === animation) contentAnim = null
                    if (cancelled) return
                    applyModeImmediate(newMode, text)
                }
            })
            start()
        }
    }

    /** Crossfades the processing label (e.g. "Transcribing…" -> "Cleaning up…") without resetting LoadingIndicator. */
    private fun animateStatusTextUpdate(newText: String) {
        cancelAnimations()

        // Commit the rest of PROCESSING layout in case RECORDING -> PROCESSING crossfade was still running.
        compactLayer.visibility = GONE
        compactLayer.alpha = 1f; compactLayer.rotationX = 0f; compactLayer.translationY = 0f
        compactLayer.isEnabled = false; compactLayer.isClickable = false
        expandedLayer.visibility = VISIBLE
        expandedLayer.alpha = 1f; expandedLayer.rotationX = 0f; expandedLayer.translationY = 0f
        configureExpandedControls(Mode.PROCESSING, interactive = true)
        setButtonWidth(cancelButton, dp(40))
        setButtonWidth(primarySlot, dp(40))
        cancelButton.alpha = 1f; cancelButton.scaleX = 1f; cancelButton.scaleY = 1f
        primarySlot.alpha = 1f; primarySlot.scaleX = 1f; primarySlot.scaleY = 1f
        recordingContent.visibility = GONE
        level.stopLoop()
        primaryFillBg.alpha = 0f
        doneIcon.visibility = GONE
        loadingIndicator.visibility = VISIBLE
        loadingIndicator.alpha = 1f; loadingIndicator.scaleX = 1f; loadingIndicator.scaleY = 1f
        status.visibility = VISIBLE
        pill.alpha = targetPillAlpha(Mode.PROCESSING)
        pill.scaleX = 1f; pill.scaleY = 1f

        val fromW = currentPillWidth
        val toW = measureTargetPillWidth(Mode.PROCESSING, newText)
        targetPillWidth = toW
        updateWindowWidth(max(fromW, toW) + shadowPad * 2)

        val startTextAlpha = status.alpha
        val shiftPx = dp(6).toFloat()
        var swapped = false
        statusCrossfadeAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 240
            interpolator = EMPHASIZED_DECELERATE
            addUpdateListener { anim ->
                val t = anim.animatedFraction
                val f = anim.animatedValue as Float
                val w = (fromW + (toW - fromW) * f).roundToInt()
                currentPillWidth = w
                setPillWidth(w)
                setExpandedLayerWidth(if (!swapped && toW < fromW) max(w, fromW) else w)

                if (t < 0.38f) {
                    val p = (t / 0.38f).coerceIn(0f, 1f)
                    status.alpha = startTextAlpha * (1f - p)
                    status.translationY = -shiftPx * p
                } else {
                    if (!swapped) {
                        swapped = true
                        status.text = newText
                    }
                    val p = CUBIC_OUT.getInterpolation(((t - 0.38f) / 0.62f).coerceIn(0f, 1f))
                    status.alpha = p
                    status.translationY = shiftPx * (1f - p)
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (statusCrossfadeAnim === animation) statusCrossfadeAnim = null
                    if (cancelled) return
                    status.text = newText
                    status.alpha = 1f
                    status.translationY = 0f
                    updateWindowWidth(toW + shadowPad * 2)
                }
            })
            start()
        }
    }

    /** Crossfades between IDLE (mic) and FAILED (X) inside the compact circle. */
    private fun animateCompactSwap(newMode: Mode) {
        val startScaleX = pill.scaleX
        val startScaleY = pill.scaleY
        val startAlpha = pill.alpha

        cancelAnimations()
        expandedLayer.visibility = GONE
        compactLayer.visibility = VISIBLE
        compactLayer.alpha = 1f; compactLayer.rotationX = 0f; compactLayer.translationY = 0f
        compactLayer.isEnabled = true; compactLayer.isClickable = true
        compactLayer.contentDescription = if (newMode == Mode.FAILED) "No speech detected" else "Start dictation"

        val toFail = newMode == Mode.FAILED
        mic.alpha = if (toFail) 1f else 0f
        failIcon.alpha = if (toFail) 0f else 1f
        mic.visibility = VISIBLE
        failIcon.visibility = VISIBLE

        val endAlpha = targetPillAlpha(newMode)

        contentAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200
            interpolator = CUBIC_OUT
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                pill.alpha = startAlpha + (endAlpha - startAlpha) * f
                pill.scaleX = startScaleX + (1f - startScaleX) * f
                pill.scaleY = startScaleY + (1f - startScaleY) * f
                val micA = if (toFail) 1f - f else f
                val failA = if (toFail) f else 1f - f
                mic.alpha = micA
                mic.scaleX = 0.7f + 0.3f * micA
                mic.scaleY = 0.7f + 0.3f * micA
                failIcon.alpha = failA
                failIcon.scaleX = 0.7f + 0.3f * failA
                failIcon.scaleY = 0.7f + 0.3f * failA
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (contentAnim === animation) contentAnim = null
                    if (cancelled) return
                    applyModeImmediate(newMode, "")
                    if (toFail) playFailAccent()
                }
            })
            start()
        }
    }

    /** Gentle horizontal shake on the error X so empty transcripts read clearly at a glance. */
    private fun playFailAccent() {
        failAnim?.cancel()
        val amp = dp(4).toFloat()
        failAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                failIcon.translationX = sin(t * 3.0 * PI).toFloat() * amp * (1f - t)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    failIcon.translationX = 0f
                    if (failAnim === animation) failAnim = null
                }
            })
            start()
        }
    }

    private fun applyFlip(
        view: View,
        fromDeg: Float,
        toDeg: Float,
        fromAlpha: Float,
        toAlpha: Float,
        progress: Float,
    ) {
        val deg = fromDeg + (toDeg - fromDeg) * progress
        val rad = deg * PI / 180.0
        view.rotationX = deg
        view.translationY = (-flipHalfHeight * sin(rad)).toFloat()
        view.alpha = (fromAlpha + (toAlpha - fromAlpha) * progress).coerceIn(0f, 1f)
    }

    // ---------------------------------------------------------------- sizing helpers

    private fun configureExpandedControls(m: Mode, interactive: Boolean) {
        val showCancel = m == Mode.RECORDING || m == Mode.PROCESSING
        val showPrimary = m == Mode.RECORDING || m == Mode.PROCESSING
        cancelButton.visibility = if (showCancel) VISIBLE else GONE
        cancelButton.isEnabled = interactive && showCancel
        cancelButton.isClickable = interactive && showCancel
        primarySlot.visibility = if (showPrimary) VISIBLE else GONE
        primarySlot.isEnabled = interactive && m == Mode.RECORDING
        primarySlot.isClickable = interactive && m == Mode.RECORDING
        updatePrimaryAccessibility(m)
        centerSlot.isEnabled = interactive
        centerSlot.isClickable = interactive
    }

    private fun updatePrimaryAccessibility(m: Mode) {
        if (m == Mode.RECORDING) {
            primarySlot.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            primarySlot.contentDescription = "Finish dictation"
        } else {
            // In PROCESSING, status already announces the live state; avoid reading it twice.
            primarySlot.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            primarySlot.contentDescription = null
        }
    }

    private fun measureTargetPillWidth(m: Mode, text: String): Int {
        if (isCompact(m)) return bubblePx

        val unspec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val centerPad = dp(24)
        val pillPad = dp(12)
        val maxW = maxPillWidth()

        val centerW = when (m) {
            Mode.RECORDING -> {
                recordingContent.measure(unspec, unspec)
                recordingContent.measuredWidth
            }
            Mode.PROCESSING, Mode.MESSAGE -> {
                val saved = status.text
                status.text = text
                status.maxWidth = maxStatusWidth()
                val maxTextSpec = MeasureSpec.makeMeasureSpec(maxStatusWidth(), MeasureSpec.AT_MOST)
                status.measure(maxTextSpec, unspec)
                val w = status.measuredWidth
                status.text = saved
                w
            }
            else -> 0
        }

        val buttonsW = when (m) {
            Mode.RECORDING, Mode.PROCESSING -> dp(40) * 2
            else -> 0
        }
        return (pillPad + buttonsW + centerPad + centerW).coerceIn(bubblePx, maxW)
    }

    private fun maxPillWidth(): Int =
        (resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(bubblePx)

    private fun maxStatusWidth(): Int =
        minOf(dp(220), (maxPillWidth() - dp(120)).coerceAtLeast(dp(120)))

    private fun setPillWidth(w: Int) {
        val lp = pill.layoutParams as LayoutParams
        if (lp.width != w) {
            lp.width = w
            pill.layoutParams = lp
        }
    }

    private fun setExpandedLayerWidth(w: Int) {
        val lp = expandedLayer.layoutParams as LayoutParams
        if (lp.width != w) {
            lp.width = w
            expandedLayer.layoutParams = lp
        }
    }

    private fun setButtonWidth(view: View, w: Int) {
        val lp = view.layoutParams as LinearLayout.LayoutParams
        if (lp.width != w) {
            lp.width = w
            view.layoutParams = lp
        }
    }

    private fun updateWindowWidth(w: Int) {
        if (currentWindowWidth == w) return
        currentWindowWidth = w
        onWindowWidthChanged(w)
    }

    @SuppressLint("RtlHardcoded")
    private fun edgeGravity(): Int = Gravity.CENTER_VERTICAL or if (anchoredRight) Gravity.RIGHT else Gravity.LEFT

    private fun isCompact(m: Mode) = m == Mode.IDLE || m == Mode.FAILED

    private fun targetPillAlpha(m: Mode) = if (m == Mode.IDLE) 0.92f else 1f

    private fun animatorsEnabled(): Boolean = ValueAnimator.areAnimatorsEnabled()

    // ---------------------------------------------------------------- touch & drag

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPressFeedback(target: View) {
        target.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!v.isEnabled) return@setOnTouchListener false
                    if (animatorsEnabled()) {
                        v.animate().scaleX(0.90f).scaleY(0.90f).setDuration(90)
                            .setInterpolator(CUBIC_OUT).start()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (animatorsEnabled()) {
                        v.animate().scaleX(1f).scaleY(1f).setDuration(180)
                            .setInterpolator(OvershootInterpolator(1.6f)).start()
                    } else {
                        v.animate().cancel()
                        v.scaleX = 1f; v.scaleY = 1f
                    }
                }
            }
            false
        }
    }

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
        var active = false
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
            if (active && !dragging) {
                longPressed = true
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onLongPress()
            }
        }
        target.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!v.isEnabled) return@setOnTouchListener false
                    active = true
                    downX = e.rawX; downY = e.rawY; lastX = downX; lastY = downY
                    dragging = false; longPressed = false
                    velocity?.recycle()
                    velocity = VelocityTracker.obtain()
                    track(e)
                    if (isCompact(mode) && animatorsEnabled()) {
                        pill.animate().scaleX(0.93f).scaleY(0.93f).setDuration(100)
                            .setInterpolator(CUBIC_OUT).start()
                    }
                    postDelayed(longPress, longPressMs)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!active) return@setOnTouchListener false
                    track(e)
                    if (!dragging && (abs(e.rawX - downX) > slop || abs(e.rawY - downY) > slop)) {
                        dragging = true
                        removeCallbacks(longPress)
                        if (animatorsEnabled()) {
                            pill.animate().scaleX(1f).scaleY(1f).setDuration(140)
                                .setInterpolator(CUBIC_OUT).start()
                        } else {
                            pill.animate().cancel()
                            pill.scaleX = 1f; pill.scaleY = 1f
                        }
                        onDragStart()
                    }
                    if (dragging) {
                        onDrag((e.rawX - lastX).toInt(), (e.rawY - lastY).toInt())
                        lastX = e.rawX; lastY = e.rawY
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (!active) return@setOnTouchListener false
                    active = false
                    removeCallbacks(longPress)
                    track(e)
                    if (animatorsEnabled()) {
                        pill.animate().scaleX(1f).scaleY(1f).setDuration(180)
                            .setInterpolator(OvershootInterpolator(1.3f)).start()
                    } else {
                        pill.animate().cancel()
                        pill.scaleX = 1f; pill.scaleY = 1f
                    }
                    when {
                        dragging -> endDrag()
                        !longPressed -> if (v.isEnabled) v.performClick()
                    }
                    velocity?.recycle(); velocity = null
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (!active) return@setOnTouchListener false
                    active = false
                    removeCallbacks(longPress)
                    pill.animate().cancel()
                    pill.scaleX = 1f; pill.scaleY = 1f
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

    /**
     * Smoothly animated scrolling waveform meter matching T3 Code's VoiceWaveform:
     * each bar eases toward its target height (~100 ms ease-out) and modulates its opacity
     * with loudness (0.22..1.0), while keeping the -60..-20 dBFS mic calibration.
     */
    private class LevelView(context: Context) : View(context) {
        private val targets = FloatArray(BAR_COUNT)
        private val displayed = FloatArray(BAR_COUNT)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ACCENT }
        private val rect = RectF()
        private var looping = false
        private var lastFrameNs = 0L

        private val frameStep = object : Runnable {
            override fun run() {
                if (!looping || !isShown) {
                    looping = false
                    lastFrameNs = 0L
                    return
                }
                val now = System.nanoTime()
                val dtMs = if (lastFrameNs == 0L) 16f else ((now - lastFrameNs) / 1_000_000f).coerceIn(1f, 50f)
                lastFrameNs = now
                // Exponential ease-out (~100 ms settle) matching T3 Code's 100 ms quad-out bar timing.
                val k = 1f - exp(-dtMs / 42f)
                var moving = false
                for (i in 0 until BAR_COUNT) {
                    val diff = targets[i] - displayed[i]
                    if (abs(diff) > 0.002f) {
                        displayed[i] += diff * k
                        moving = true
                    } else {
                        displayed[i] = targets[i]
                    }
                }
                invalidate()
                if (moving) {
                    postOnAnimation(this)
                } else {
                    looping = false
                    lastFrameNs = 0L
                }
            }
        }

        fun reset() {
            targets.fill(0f)
            displayed.fill(0f)
            stopLoop()
            invalidate()
        }

        fun stopLoop() {
            looping = false
            lastFrameNs = 0L
            removeCallbacks(frameStep)
        }

        fun push(rms: Float) {
            if (!isShown) return
            System.arraycopy(targets, 1, targets, 0, BAR_COUNT - 1)
            // Map -60..-20 dBFS onto 0..1. Mic levels vary a lot between phones: VOICE_RECOGNITION
            // on a Nothing Phone 2 gives speech RMS around 0.003, which a linear scale barely shows.
            val db = 20f * log10(max(rms, 1e-6f))
            targets[BAR_COUNT - 1] = ((db + 60f) / 40f).coerceIn(0f, 1f)
            if (!ValueAnimator.areAnimatorsEnabled()) {
                System.arraycopy(targets, 0, displayed, 0, BAR_COUNT)
                postInvalidate()
            } else if (!looping) {
                looping = true
                lastFrameNs = 0L
                postOnAnimation(frameStep)
            }
        }

        override fun onDetachedFromWindow() {
            stopLoop()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            val slot = width / BAR_COUNT.toFloat()
            val barW = slot * 0.48f
            val minH = max(height * 0.10f, barW)
            for (i in 0 until BAR_COUNT) {
                val lvl = displayed[i].coerceIn(0f, 1f)
                val h = minH + (height - minH) * lvl
                val x = i * slot + (slot - barW) / 2f
                paint.alpha = ((0.22f + lvl * 0.78f) * 255f).roundToInt().coerceIn(0, 255)
                rect.set(x, (height - h) / 2f, x + barW, (height + h) / 2f)
                canvas.drawRoundRect(rect, barW / 2f, barW / 2f, paint)
            }
        }

        companion object {
            private const val BAR_COUNT = 11
        }
    }

    companion object {
        const val BUBBLE_DP = 52
        const val SHADOW_PAD_DP = 10

        private const val MORPH_EXPAND_MS = 260L
        private const val MORPH_COLLAPSE_MS = 240L
        private const val DICTATION_CROSSFADE_MS = 220L

        // Material 3 emphasized decelerate (0.05, 0.7, 0.1, 1.0), accelerate (0.3, 0, 0.8, 0.15), and cubic-out.
        val EMPHASIZED_DECELERATE = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
        val EMPHASIZED_ACCELERATE = PathInterpolator(0.3f, 0f, 0.8f, 0.15f)
        private val CUBIC_OUT = PathInterpolator(0.33f, 1f, 0.68f, 1f)

        val SURFACE = Color.parseColor("#2E2940")
        val ON_SURFACE = Color.parseColor("#ECE6F5")
        val ACCENT = Color.parseColor("#F0A6DC")
        val ON_ACCENT = Color.parseColor("#3A1233")
        val CANCEL_BG = Color.parseColor("#4A4360")
        val ERROR = Color.parseColor("#FFB4AB")
    }
}
