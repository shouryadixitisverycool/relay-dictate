package dev.relaydictate

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.WindowManager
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
    private var attached = false

    private var state = State.IDLE
    private var recorder: Recorder? = null
    /** Bumped on every new recording or cancel, so late network results are dropped. */
    private var generation = 0
    /** The field that had focus when recording started; we type into it afterwards. */
    private var target: AccessibilityNodeInfo? = null
    private var draftAtStart: Draft? = null

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "bubbleMode") main.post { updateVisibility() }
    }
    private val visibilityCheck = Runnable { updateVisibility() }
    private val ticker = object : Runnable {
        override fun run() {
            val r = recorder ?: return
            if (state != State.RECORDING) return
            bubble.setElapsed(r.elapsedMs)
            if (r.reachedLimit) finishRecording() else main.postDelayed(this, 250)
        }
    }

    override fun onServiceConnected() {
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
            onDrag = ::dragBy,
            onDragEnd = ::saveBubblePosition,
        )
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            // Never take focus, so the app's text field keeps the cursor and the keyboard stays up.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val dm = resources.displayMetrics
            val size = (BubbleView.BUBBLE_DP * dm.density).toInt()
            x = settings.bubbleX.takeIf { it >= 0 } ?: (dm.widthPixels - size - (12 * dm.density).toInt())
            y = settings.bubbleY.takeIf { it >= 0 } ?: (dm.heightPixels * 0.42f).toInt()
        }
        settings.registerListener(prefsListener)
        updateVisibility()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Debounce: window events arrive in bursts while the keyboard animates.
        main.removeCallbacks(visibilityCheck)
        main.postDelayed(visibilityCheck, 120)
    }

    override fun onInterrupt() {}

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
        runCatching { settings.unregisterListener(prefsListener) }
        detach()
        worker.shutdownNow()
    }

    // ---------------------------------------------------------------- visibility

    private fun keyboardVisible(): Boolean =
        runCatching { windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } }.getOrDefault(false)

    private fun updateVisibility() {
        if (instance !== this) return
        val show = state != State.IDLE || settings.bubbleMode == "always" || keyboardVisible()
        if (show) attach() else detach()
    }

    private fun attach() {
        if (attached) return
        runCatching { wm.addView(bubble, params) }.onSuccess { attached = true }
    }

    private fun detach() {
        if (!attached) return
        runCatching { wm.removeView(bubble) }
        attached = false
    }

    private fun dragBy(dx: Int, dy: Int) {
        val dm = resources.displayMetrics
        params.x = (params.x + dx).coerceIn(0, dm.widthPixels - bubble.width.coerceAtLeast(1))
        params.y = (params.y + dy).coerceIn(0, dm.heightPixels - bubble.height.coerceAtLeast(1))
        if (attached) wm.updateViewLayout(bubble, params)
    }

    private fun saveBubblePosition() {
        if (state == State.IDLE) {
            settings.bubbleX = params.x
            settings.bubbleY = params.y
        }
    }

    /** Grows the bubble into a pill, shifting left if it would run off the right edge. */
    private fun showMode(mode: BubbleView.Mode, text: String = "") {
        bubble.setMode(mode, text)
        val dm = resources.displayMetrics
        if (mode == BubbleView.Mode.IDLE) {
            settings.bubbleX.takeIf { it >= 0 }?.let { params.x = it }
        }
        if (attached) wm.updateViewLayout(bubble, params)
        bubble.post {
            val overflow = params.x + bubble.width - dm.widthPixels + (8 * dm.density).toInt()
            if (overflow > 0 && attached) {
                params.x = (params.x - overflow).coerceAtLeast(0)
                wm.updateViewLayout(bubble, params)
            }
        }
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
        if (!RecordingService.start(this)) onForegroundReady()
        main.postDelayed({ onForegroundReady() }, 600)
    }

    /** Called by [RecordingService] once it is in the foreground. */
    fun onForegroundReady() = main.post {
        if (state != State.STARTING) return@post
        val r = Recorder { rms -> main.post { bubble.pushLevel(rms) } }
        try {
            r.start()
        } catch (e: Exception) {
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
