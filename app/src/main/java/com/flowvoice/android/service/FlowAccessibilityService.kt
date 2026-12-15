package com.flowvoice.android.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.flowvoice.android.ai.DictationContext
import com.flowvoice.android.ai.FlowAction
import com.flowvoice.android.ai.GeminiClient
import com.flowvoice.android.audio.AudioRecorder
import com.flowvoice.android.data.HistoryEntry
import com.flowvoice.android.data.PrefsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class FlowAccessibilityService : AccessibilityService() {

    private lateinit var prefs: PrefsRepository
    private lateinit var overlay: FloatingPillOverlay
    private val recorder = AudioRecorder()
    private val gemini = GeminiClient()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var lastFocusedEditableNode: AccessibilityNodeInfo? = null
    private var isEditableFocused: Boolean = false
    private var isProcessing: Boolean = false
    private var activeForceCommand: Boolean = false
    private var capturedContext: ExtractedScreenContext? = null

    // Volume-down long-press state
    private var volumeDownPressed = false
    private var volumeLongPressTriggered = false
    private val volumeLongPressRunnable = Runnable {
        if (volumeDownPressed) {
            volumeLongPressTriggered = true
            hapticTick()
            if (recorder.isRecording) {
                stopAndProcess()
            } else if (!isProcessing) {
                startRecording(forceCommand = false)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        prefs = PrefsRepository(this)
        overlay = FloatingPillOverlay(
            context = this,
            prefs = prefs,
            onTapStart = { forceCommand -> startRecording(forceCommand) },
            onTapStop = { stopAndProcess() },
            onTapCancel = { cancelRecording() }
        )
        refreshOverlayVisibility()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED,
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                updateFocusState()
            }
        }
    }

    override fun onInterrupt() {
        cancelRecording()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) instance = null
        mainHandler.removeCallbacks(volumeLongPressRunnable)
        recorder.cancel()
        if (::overlay.isInitialized) {
            overlay.hide()
        }
        serviceScope.cancel()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (!::prefs.isInitialized || !prefs.volumeKeyTriggerEnabled) {
            return super.onKeyEvent(event)
        }
        if (event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.onKeyEvent(event)
        }

        // Only intercept when recording or when a text field is focused (or pill is visible)
        if (!recorder.isRecording && !isEditableFocused && !prefs.overlayAlwaysVisible) {
            return super.onKeyEvent(event)
        }

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    if (recorder.isRecording) {
                        // Quick tap Volume Down while recording stops it immediately
                        volumeDownPressed = true
                        volumeLongPressTriggered = true
                        stopAndProcess()
                        return true
                    }
                    volumeDownPressed = true
                    volumeLongPressTriggered = false
                    mainHandler.postDelayed(volumeLongPressRunnable, VOLUME_LONG_PRESS_MS)
                }
                return true
            }
            KeyEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(volumeLongPressRunnable)
                val wasTriggered = volumeLongPressTriggered
                volumeDownPressed = false
                volumeLongPressTriggered = false
                if (!wasTriggered) {
                    // Short press: pass through as normal volume down
                    val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    audioManager?.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_LOWER,
                        AudioManager.FLAG_SHOW_UI
                    )
                }
                return true
            }
        }
        return super.onKeyEvent(event)
    }

    fun refreshOverlayVisibility() {
        if (!::overlay.isInitialized || !::prefs.isInitialized) return
        val hasText = lastFocusedEditableNode?.let {
            !it.isShowingHintText && !it.text.isNullOrBlank()
        } ?: false

        if (recorder.isRecording || isProcessing || prefs.overlayAlwaysVisible || isEditableFocused) {
            overlay.show(hasText)
        } else {
            overlay.hide()
        }
    }

    private fun updateFocusState() {
        val focused = ScreenContextExtractor.findFocusedEditableNode(this)
        if (focused != null) {
            lastFocusedEditableNode = focused
            isEditableFocused = true
            val hasText = !focused.isShowingHintText && !focused.text.isNullOrBlank()
            overlay.show(hasText)
        } else {
            isEditableFocused = false
            if (!recorder.isRecording && !isProcessing) {
                if (prefs.overlayAlwaysVisible) {
                    overlay.show(false)
                } else {
                    overlay.hide()
                }
            }
        }
    }

    private fun startRecording(forceCommand: Boolean) {
        if (recorder.isRecording || isProcessing) return
        if (prefs.apiKey.isBlank()) {
            overlay.show(false)
            flashOverlayState(PillState.ERROR, "Set Gemini API key")
            return
        }

        // Capture screen & field context at start of dictation
        capturedContext = ScreenContextExtractor.extract(
            service = this,
            includeScreenText = prefs.screenContextEnabled
        )
        activeForceCommand = forceCommand

        val started = recorder.start(
            scope = serviceScope,
            onAmplitude = { amp -> overlay.pushAmplitude(amp) },
            onError = { err -> flashOverlayState(PillState.ERROR, err) }
        )
        if (started) {
            hapticTick()
            overlay.show(false)
            overlay.setState(
                if (forceCommand) PillState.RECORDING_COMMAND else PillState.RECORDING
            )
        }
    }

    private fun cancelRecording() {
        if (!recorder.isRecording) return
        recorder.cancel()
        hapticTick()
        overlay.setState(PillState.IDLE)
        refreshOverlayVisibility()
    }

    private fun stopAndProcess() {
        if (!recorder.isRecording || isProcessing) return
        isProcessing = true
        hapticTick()
        overlay.setState(PillState.PROCESSING, "Polishing...")

        serviceScope.launch {
            val wav = recorder.stopAndGetWav()
            if (wav == null) {
                isProcessing = false
                overlay.setState(PillState.IDLE)
                refreshOverlayVisibility()
                return@launch
            }

            val screenCtx = capturedContext ?: ScreenContextExtractor.extract(
                service = this@FlowAccessibilityService,
                includeScreenText = prefs.screenContextEnabled
            )

            val dictationCtx = DictationContext(
                appName = screenCtx.appName,
                packageName = screenCtx.packageName,
                fieldText = screenCtx.fieldText,
                selectedText = screenCtx.selectedText,
                screenText = screenCtx.screenText,
                customDictionary = prefs.getCustomDictionary(),
                customStylePrompt = prefs.customStylePrompt,
                autoCommandMode = prefs.autoCommandModeEnabled,
                forceCommandMode = activeForceCommand
            )

            val apiResult = gemini.processAudio(
                apiKey = prefs.apiKey,
                modelName = prefs.modelName,
                wavAudio = wav,
                context = dictationCtx
            )

            apiResult.fold(
                onSuccess = { flowResult ->
                    if (flowResult.action == FlowAction.NOOP || flowResult.text.isBlank()) {
                        isProcessing = false
                        flashOverlayState(PillState.IDLE)
                    } else {
                        val injected = TextInjector.inject(
                            service = this@FlowAccessibilityService,
                            result = flowResult,
                            fallbackNode = lastFocusedEditableNode
                        )
                        prefs.addHistoryEntry(
                            HistoryEntry(
                                timestampMs = System.currentTimeMillis(),
                                appName = screenCtx.appName.ifBlank { "Unknown" },
                                action = flowResult.action.name.lowercase(),
                                text = flowResult.text
                            )
                        )
                        hapticTick()
                        isProcessing = false
                        val msg = if (injected) "✓ Inserted" else "✓ Copied"
                        flashOverlayState(PillState.SUCCESS, msg)
                    }
                },
                onFailure = { err ->
                    isProcessing = false
                    val shortErr = (err.message ?: "API Error").take(26)
                    flashOverlayState(PillState.ERROR, shortErr)
                }
            )
        }
    }

    private fun flashOverlayState(state: PillState, message: String? = null) {
        if (state == PillState.IDLE) {
            overlay.setState(PillState.IDLE)
            refreshOverlayVisibility()
            return
        }
        overlay.setState(state, message)
        serviceScope.launch {
            delay(1300)
            if (!recorder.isRecording && !isProcessing) {
                overlay.setState(PillState.IDLE)
                refreshOverlayVisibility()
            }
        }
    }

    private fun hapticTick() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(
                    VibrationEffect.createOneShot(25, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                v?.vibrate(VibrationEffect.createOneShot(25, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val VOLUME_LONG_PRESS_MS = 400L

        @Volatile
        var instance: FlowAccessibilityService? = null
            private set
    }
}
