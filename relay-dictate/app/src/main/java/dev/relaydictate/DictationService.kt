package dev.relaydictate

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.Toast
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.Executors

/**
 * Shows the floating bubble over other apps and runs the dictation flow:
 * tap → record → tick → transcribe on a chosen computer → clean up → type into the focused field.
 */
class DictationService : AccessibilityService() {

    private enum class State { IDLE, STARTING, RECORDING, PROCESSING, MESSAGE }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var settings: Settings
    private lateinit var transcriber: Transcriber
    private lateinit var wm: WindowManager
    private lateinit var bubble: BubbleView
    private lateinit var params: WindowManager.LayoutParams
    private lateinit var snoozeTarget: SnoozeTarget
    private var attached = false

    /** Which edge the bubble rests on. Its vertical position is params.y. */
    private var onRight = true
    private var dragging = false
    /** Where the finger has dragged the bubble, before the snooze target pulls it in. */
    private var freeX = 0f
    private var freeY = 0f
    private var snapAnim: ValueAnimator? = null

    private var state = State.IDLE
    private var recorder: Recorder? = null
    /** Bumped on every new recording or cancel, so late network results are dropped. */
    private var generation = 0
    /** The field that had focus when recording started; we type into it afterwards. */
    private var target: AccessibilityNodeInfo? = null
    private var draftAtStart: Draft? = null

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "bubbleMode" || key == "snoozeUntil") main.post { updateVisibility() }
    }
    private val visibilityCheck = Runnable { updateVisibility() }
    private val snoozeExpiry = Runnable { updateVisibility() }
    private val ticker = object : Runnable {
        override fun run() {
            val r = recorder ?: return
            if (state != State.RECORDING) return
            bubble.setElapsed(r.elapsedMs)
            if (r.reachedLimit) finishRecording() else main.postDelayed(this, 250)
        }
    }

    override fun onServiceConnected() {
        Log.i(TAG, "service connected")
        instance = this
        settings = Settings(this)
        transcriber = Transcriber(settings)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        bubble = BubbleView(
            this,
            onTap = ::onBubbleTap,
            onLongPress = ::openApp,
            onCancel = ::cancel,
            onDone = ::finishRecording,
            onDragStart = ::onDragStart,
            onDrag = ::dragBy,
            onDragEnd = ::onDragEnd,
        )
        // Keep the pill against its edge as it grows and shrinks between modes.
        bubble.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ ->
            if (r - l != or - ol && !dragging && snapAnim == null) settle()
        }
        snoozeTarget = SnoozeTarget(this, wm)
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            // Never take focus, so the app's text field keeps the cursor and the keyboard stays up.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        restorePosition()
        settings.registerListener(prefsListener)
        scheduleSnoozeExpiry()
        updateVisibility()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Debounce: window events arrive in bursts while the keyboard animates.
        main.removeCallbacks(visibilityCheck)
        main.postDelayed(visibilityCheck, 120)
    }

    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (instance !== this) return
        // Rotation or a display change: wait for the new metrics, then re-pin to the same edge.
        main.post {
            snapAnim?.cancel()
            settle()
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        teardown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    private fun teardown() {
        if (instance !== this) return
        instance = null
        generation++
        recorder?.cancel()
        recorder = null
        RecordingService.stop(this)
        main.removeCallbacksAndMessages(null)
        snapAnim?.cancel()
        runCatching { settings.unregisterListener(prefsListener) }
        detach()
        worker.shutdownNow()
    }

    // ---------------------------------------------------------------- visibility

    private fun keyboardVisible(): Boolean =
        runCatching { windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
            .onFailure { Log.w(TAG, "windows lookup failed", it) }
            .getOrDefault(false)

    private fun updateVisibility() {
        if (instance !== this) return
        val show = state != State.IDLE ||
            (!settings.snoozed && (settings.bubbleMode == "always" || keyboardVisible()))
        if (show != attached) Log.d(TAG, "bubble ${if (show) "show" else "hide"} (state=$state, mode=${settings.bubbleMode})")
        if (show) attach() else detach()
    }

    private fun attach() {
        if (attached) return
        // The target goes in first so the bubble draws above it.
        snoozeTarget.attach()
        runCatching { wm.addView(bubble, params) }
            .onSuccess { attached = true }
            .onFailure { Log.e(TAG, "addView failed", it); snoozeTarget.detach() }
    }

    private fun detach() {
        if (!attached) return
        snapAnim?.cancel()
        dragging = false
        runCatching { wm.removeView(bubble) }
        snoozeTarget.detach()
        attached = false
    }

    // ---------------------------------------------------------------- position

    private fun screen(): Screen {
        if (Build.VERSION.SDK_INT >= 30) {
            val m = wm.currentWindowMetrics
            val i = m.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            return Screen(m.bounds.width(), m.bounds.height(), i.left, i.top, i.right, i.bottom)
        }
        val dm = resources.displayMetrics
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        val top = if (id > 0) resources.getDimensionPixelSize(id) else 0
        return Screen(dm.widthPixels, dm.heightPixels, 0, top, 0, 0)
    }

    private fun px(dp: Int) = (dp * resources.displayMetrics.density).toInt()

    private fun bubbleWidth() = bubble.width.takeIf { it > 0 } ?: px(BubbleView.BUBBLE_DP)
    private fun bubbleHeight() = bubble.height.takeIf { it > 0 } ?: px(BubbleView.BUBBLE_DP)

    private fun restingX(s: Screen, right: Boolean): Int =
        if (right) s.width - s.insetRight - bubbleWidth() - px(EDGE_GAP_DP) else s.insetLeft + px(EDGE_GAP_DP)

    private fun clampY(s: Screen, y: Int): Int {
        val top = s.insetTop + px(EDGE_GAP_DP)
        val bottom = s.height - s.insetBottom - bubbleHeight() - px(EDGE_GAP_DP)
        return y.coerceIn(top, bottom.coerceAtLeast(top))
    }

    private fun restorePosition() {
        val s = screen()
        onRight = settings.bubbleRight
        params.x = restingX(s, onRight)
        params.y = clampY(s, settings.bubbleY.takeIf { it >= 0 } ?: (s.height * 0.42f).toInt())
    }

    /** Pins the bubble to its edge with no animation. */
    private fun settle() {
        val s = screen()
        moveTo(restingX(s, onRight), clampY(s, params.y))
    }

    private fun moveTo(x: Int, y: Int) {
        params.x = x
        params.y = y
        if (attached) runCatching { wm.updateViewLayout(bubble, params) }
    }

    private fun onDragStart() {
        snapAnim?.cancel()
        dragging = true
        bubble.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        freeX = params.x.toFloat()
        freeY = params.y.toFloat()
        if (state == State.IDLE) snoozeTarget.show(screen())
    }

    private fun dragBy(dx: Int, dy: Int) {
        if (!dragging) return
        val s = screen()
        // Free movement anywhere on screen, right up to the edges. The bounce back happens on release.
        freeX = (freeX + dx).coerceIn(0f, (s.width - bubbleWidth()).toFloat())
        freeY = (freeY + dy).coerceIn(0f, (s.height - bubbleHeight()).toFloat())
        val cx = freeX + bubbleWidth() / 2f
        val cy = freeY + bubbleHeight() / 2f
        val locked = snoozeTarget.captures(cx, cy)
        if (locked != snoozeTarget.active) {
            snoozeTarget.setActive(locked)
            if (locked) bubble.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
        if (locked) {
            moveTo(snoozeTarget.centerX - bubbleWidth() / 2, snoozeTarget.centerY - bubbleHeight() / 2)
        } else {
            moveTo(freeX.toInt(), freeY.toInt())
        }
    }

    private fun onDragEnd(vx: Float, vy: Float) {
        if (!dragging) return
        dragging = false
        if (snoozeTarget.active && state == State.IDLE) {
            snooze()
            return
        }
        bubble.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        snoozeTarget.hide()
        val s = screen()
        // A sideways fling throws the bubble to that side even from the middle of the screen.
        val projected = params.x + bubbleWidth() / 2f + vx * FLING_SECONDS
        onRight = projected > s.width / 2f
        val y = clampY(s, (params.y + vy * FLING_SECONDS * 0.5f).toInt())
        settings.bubbleRight = onRight
        settings.bubbleY = y
        snapTo(restingX(s, onRight), y)
    }

    /** Springs to the resting spot, overshooting a little before it settles. */
    private fun snapTo(x: Int, y: Int) {
        snapAnim?.cancel()
        val fromX = params.x
        val fromY = params.y
        snapAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 380
            interpolator = OvershootInterpolator(1.1f)
            addUpdateListener {
                val f = it.animatedValue as Float
                moveTo(fromX + ((x - fromX) * f).toInt(), fromY + ((y - fromY) * f).toInt())
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (snapAnim === animation) snapAnim = null
                }
            })
            start()
        }
    }

    private fun snooze() {
        bubble.performHapticFeedback(
            if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.LONG_PRESS,
        )
        settings.snoozeUntil = System.currentTimeMillis() + SNOOZE_MS
        Log.i(TAG, "bubble snoozed for ${SNOOZE_MS / 60_000} min")
        snoozeTarget.hide()
        bubble.animate().scaleX(0f).scaleY(0f).alpha(0f).setDuration(180).withEndAction {
            updateVisibility()
            bubble.scaleX = 1f
            bubble.scaleY = 1f
            bubble.setMode(BubbleView.Mode.IDLE)
            restorePosition()
        }.start()
        scheduleSnoozeExpiry()
        Toast.makeText(this, "Mic snoozed for an hour. Open Relay Dictate to bring it back sooner.", Toast.LENGTH_LONG).show()
    }

    /** Brings the bubble back when the snooze runs out, for "always show" mode where no events arrive. */
    private fun scheduleSnoozeExpiry() {
        main.removeCallbacks(snoozeExpiry)
        val left = settings.snoozeUntil - System.currentTimeMillis()
        if (left > 0) main.postDelayed(snoozeExpiry, left + 250)
    }

    /** Grows the bubble into a pill. The layout listener keeps it against its edge. */
    private fun showMode(mode: BubbleView.Mode, text: String = "") {
        bubble.setMode(mode, text)
    }

    // ---------------------------------------------------------------- flow

    private fun onBubbleTap() {
        when (state) {
            State.IDLE -> startRecording()
            State.RECORDING -> finishRecording()
            State.MESSAGE -> toIdle()
            else -> {}
        }
    }

    private fun startRecording() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            showMessage("Open Relay Dictate and allow the microphone.", 3500)
            openApp()
            return
        }
        if (settings.servers.none { it.enabled }) {
            showMessage("Add a server in Relay Dictate first.", 3500)
            openApp()
            return
        }
        generation++
        target = findEditableFocus()
        draftAtStart = target?.let(::readDraft)
        state = State.STARTING
        bubble.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        showMode(BubbleView.Mode.RECORDING)
        // Start loading the model on the first server while the person speaks.
        settings.servers.firstOrNull { it.enabled && it.kind == ServerKind.T3 }?.let { s ->
            worker.execute { transcriber.prepare(s) }
        }
        // Mic capture starts once the foreground service is up (or after a short fallback delay).
        val started = RecordingService.start(this)
        Log.i(TAG, "recording requested; foreground service start ${if (started) "ok" else "failed"}")
        if (!started) onForegroundReady()
        main.postDelayed({ onForegroundReady() }, 600)
    }

    /** Called by [RecordingService] once it is in the foreground. */
    fun onForegroundReady() = main.post {
        if (state != State.STARTING) return@post
        Log.i(TAG, "starting mic capture")
        val r = Recorder { rms -> main.post { bubble.pushLevel(rms) } }
        try {
            r.start()
        } catch (e: Exception) {
            Log.e(TAG, "mic capture failed", e)
            RecordingService.stop(this)
            showMessage("Microphone unavailable: ${e.message}", 3500)
            return@post
        }
        recorder = r
        state = State.RECORDING
        main.post(ticker)
    }

    private fun finishRecording() {
        if (state != State.RECORDING) return
        val r = recorder ?: return
        recorder = null
        main.removeCallbacks(ticker)
        bubble.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        val audio = r.stop()
        Log.i(TAG, "recording stopped: ${audio.durationMs} ms, peak=${audio.peak}")
        RecordingService.stop(this)

        if (audio.durationMs < 300) { toIdle(); return }
        if (audio.peak == 0f) {
            showMessage("The microphone returned silence. Another app may be using it.", 4000)
            return
        }

        state = State.PROCESSING
        showMode(BubbleView.Mode.PROCESSING, "Transcribing…")
        val gen = generation
        val draft = if (settings.sendContext) draftAtStart else null
        worker.execute {
            try {
                val (raw, server) = transcriber.transcribe(audio)
                if (raw.isBlank()) {
                    main.post { if (gen == generation) showFailed(1500) }
                    return@execute
                }
                var text = raw
                if (settings.cleanup && server.kind == ServerKind.T3) {
                    main.post { if (gen == generation) bubble.setMode(BubbleView.Mode.PROCESSING, "Cleaning up…") }
                    // A failed cleanup should never lose the dictation; fall back to the raw transcript.
                    text = runCatching { transcriber.cleanup(server, raw, draft) }.getOrDefault(raw)
                }
                main.post { if (gen == generation) deliver(text) }
            } catch (e: Exception) {
                Log.e(TAG, "transcription failed", e)
                main.post {
                    if (gen == generation) showMessage(Transcriber.describe(e), 6000)
                }
            }
        }
    }

    private fun cancel() {
        generation++
        recorder?.cancel()
        recorder = null
        main.removeCallbacks(ticker)
        RecordingService.stop(this)
        toIdle()
    }

    private fun deliver(text: String) {
        val result = insertText(text)
        Log.i(TAG, "delivered ${text.length} chars: $result")
        lastTranscript = text
        when (result) {
            Insert.DONE -> toIdle()
            Insert.PASTED -> toIdle()
            Insert.COPIED -> showMessage("No text field found, so the text was copied to the clipboard.", 3000)
        }
    }

    private fun showMessage(text: String, durationMs: Long) = showTransient(BubbleView.Mode.MESSAGE, text, durationMs)

    private fun showFailed(durationMs: Long) = showTransient(BubbleView.Mode.FAILED, "", durationMs)

    private fun showTransient(mode: BubbleView.Mode, text: String, durationMs: Long) {
        state = State.MESSAGE
        attach()
        showMode(mode, text)
        val gen = generation
        main.postDelayed({ if (state == State.MESSAGE && gen == generation) toIdle() }, durationMs)
    }

    private fun toIdle() {
        state = State.IDLE
        target = null
        draftAtStart = null
        showMode(BubbleView.Mode.IDLE)
        updateVisibility()
    }

    private fun openApp() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // ---------------------------------------------------------------- text insertion

    private enum class Insert { DONE, PASTED, COPIED }

    private fun findEditableFocus(): AccessibilityNodeInfo? =
        runCatching { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()?.takeIf { it.isEditable }

    private fun currentText(node: AccessibilityNodeInfo): String =
        if (node.isShowingHintText) "" else node.text?.toString() ?: ""

    private fun readDraft(node: AccessibilityNodeInfo): Draft? {
        if (node.isPassword) return null
        val text = currentText(node)
        val (s, e) = selection(node, text)
        return Draft(text, s, e)
    }

    private fun selection(node: AccessibilityNodeInfo, text: String): Pair<Int, Int> {
        var s = node.textSelectionStart
        var e = node.textSelectionEnd
        if (s < 0 || e < 0 || s > text.length || e > text.length) { s = text.length; e = s }
        return if (s <= e) s to e else e to s
    }

    private fun insertText(text: String): Insert {
        // Prefer whatever is focused now (the person may have moved), else the original field.
        val node = findEditableFocus() ?: target?.takeIf { it.refresh() && it.isEditable }
        if (node == null) {
            copyToClipboard(text)
            return Insert.COPIED
        }
        if (settings.insertMode != "paste") {
            val existing = currentText(node)
            val (s, e) = selection(node, existing)
            val piece = withSpacing(existing, s, e, text)
            val updated = existing.substring(0, s) + piece + existing.substring(e)
            val ok = node.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated) },
            )
            if (ok) {
                val cursor = s + piece.length
                node.performAction(
                    AccessibilityNodeInfo.ACTION_SET_SELECTION,
                    Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
                    },
                )
                return Insert.DONE
            }
        }
        copyToClipboard(text)
        return if (node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) Insert.PASTED else Insert.COPIED
    }

    private fun copyToClipboard(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Dictation", text))
    }

    companion object {
        const val TAG = "RelayDictate"
        private const val EDGE_GAP_DP = 10
        private const val FLING_SECONDS = 0.15f
        private const val SNOOZE_MS = 60 * 60 * 1000L

        @Volatile var instance: DictationService? = null
            private set

        /** The last inserted text, shown in the app so nothing is lost if insertion misfires. */
        @Volatile var lastTranscript: String = ""

        /** Adds a space before or after the inserted text where words would otherwise run together. */
        fun withSpacing(existing: String, start: Int, end: Int, text: String): String {
            var out = text
            if (start > 0 && !existing[start - 1].isWhitespace() && out.firstOrNull()?.let { it.isLetterOrDigit() } == true) {
                out = " $out"
            }
            if (end < existing.length && !existing[end].isWhitespace() && existing[end].isLetterOrDigit()) {
                out = "$out "
            }
            return out
        }
    }
}
