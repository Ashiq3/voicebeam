package com.ashiqe.voicebeam

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Recognizes speech on the phone with the system [SpeechRecognizer] (offline language
 * packs preferred) and sends only text to the paired PC: partial results feed /v1/preview,
 * and the final transcript is delivered through [Callback.onResult] for /v1/send.
 * No audio ever leaves the phone.
 *
 * The system recognizer is built for short utterances: during long continuous speech it
 * endpoints after a few seconds and returns only that fragment. To dictate for a minute or
 * more, each recognized fragment is kept as a segment and the recognizer is restarted
 * immediately, so the whole utterance is accumulated. The session ends when the speaker
 * pauses (tap mode), on [stop] (hold release / Stop & send), or at the duration backstop.
 *
 * [stop] asks the recognizer to finalize and delivers the full transcript; [cancel] drops
 * the utterance without a result. All callbacks arrive on the main thread.
 */
internal class SpeechSession(
    private val context: Context,
    private val languageMode: String,
    private val outputMode: String,
    private val autoStopOnSilence: Boolean,
) {
    interface Callback {
        /** Voice was detected, so a hold release may finalize the utterance. */
        fun onSpeech()

        /** Final transcript as recognized on the phone; empty when nothing was recognized. */
        fun onResult(text: String)

        fun onError(message: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val previewWorker: ExecutorService = Executors.newSingleThreadExecutor()

    @Volatile
    private var cancelled = false

    @Volatile
    private var finished = false

    private var recognizer: SpeechRecognizer? = null
    private var callback: Callback? = null
    private var speechHeard = false

    /** Set once the user (or a timeout) asks to finish; the next result delivers, not chains. */
    private var stopping = false

    /** Offline packs are preferred until a language-unavailable error forces one online retry. */
    private var preferOffline = true

    /** Guards the single online retry when the offline language pack is unavailable. */
    private var offlineFallbackDone = false

    /** Accumulated finalized segments for the whole utterance. */
    private val transcript = StringBuilder()

    // Some speech services (e.g. Google on-device) return an empty final result after good
    // partials; the last partial is then the only transcript we have for that segment.
    private var lastPartial = ""

    /** True after onEndOfSpeech until a result/error arrives; guards a recognizer that hangs. */
    private var awaitingResult = false

    /** True while a delayed chained restart is queued (no active listening session). */
    private var restartPending = false

    /** Consecutive transient recognizer errors; reset whenever speech or a result arrives. */
    private var transientErrors = 0

    private val previewPending = AtomicReference<String?>(null)
    private val previewQueued = AtomicBoolean(false)

    /** Tap mode: end the utterance after a trailing pause with no new speech. */
    private val silenceEnd = Runnable {
        if (!finished && !stopping) finalizeNow()
    }

    /** Restart listening if the recognizer endpoints but never delivers a result. */
    private val endWatchdog = Runnable {
        if (!awaitingResult || finished) return@Runnable
        if (stopping) deliver() else chainRestart()
    }

    /** Backstop so a recognizer that never endpoint cannot hold the mic forever. */
    private val maxDuration = Runnable { finalizeNow() }

    /** Force a segment boundary periodically so long speech is captured even when the
     *  recognizer would otherwise buffer it and return only a short fragment. */
    private val segmentTick = Runnable {
        if (!finished && !stopping && !awaitingResult && !restartPending) recognizer?.stopListening()
    }

    /** Delayed chained restart: avoids ERROR_RECOGNIZER_BUSY/ERROR_CLIENT from restarting
     *  inside the onResults/onError callback on the same recognizer instance. */
    private val restartRunnable = Runnable {
        restartPending = false
        if (finished || stopping || cancelled) return@Runnable
        startListeningNow()
    }

    fun start(callback: Callback) {
        mainHandler.post { begin(callback) }
    }

    /** Finish the utterance and deliver the accumulated transcript through [Callback.onResult]. */
    fun stop() {
        mainHandler.post {
            if (!finished) {
                stopping = true
                mainHandler.removeCallbacks(silenceEnd)
                if (restartPending) {
                    // Between chained segments: nothing is listening, so deliver directly.
                    restartPending = false
                    mainHandler.removeCallbacks(restartRunnable)
                    deliver()
                } else {
                    recognizer?.stopListening() ?: deliver()
                }
            }
        }
    }

    /** Drop the utterance; no callback is delivered. */
    fun cancel() {
        cancelled = true
        mainHandler.post {
            finished = true
            releaseRecognizer()
        }
    }

    private fun begin(callback: Callback) {
        if (cancelled || finished) return
        this.callback = callback
        val connection = SecureConnectionStore(context).load()
        if (connection == null) {
            fail(callback, "Not paired with a PC. Open VoiceBeam to pair.")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            fail(callback, "This phone has no speech recognition service. Install Google or another speech service, then try again.")
            return
        }
        launchRecognizer(callback, connection, preferOffline = true)
    }

    /**
     * Offline packs are preferred, but EXTRA_PREFER_OFFLINE alone makes some speech services
     * reject a language whose offline pack is missing instead of falling back. When that happens
     * we retry once with online recognition allowed so dictation still works without the pack.
     */
    private fun launchRecognizer(callback: Callback, connection: PcConnection, preferOffline: Boolean) {
        val recognizer = try {
            SpeechRecognizer.createSpeechRecognizer(context)
        } catch (_: Exception) {
            null
        }
        if (recognizer == null) {
            finished = true
            releaseRecognizer()
            fail(callback, "Could not start the phone's speech recognizer. Try again.")
            return
        }
        this.recognizer = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit

            override fun onBeginningOfSpeech() {
                markSpeech(callback)
                resetSilence()
            }

            override fun onRmsChanged(rmsdB: Float) = Unit

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                // The recognizer may deliver a result next, or hang; the watchdog covers the hang.
                awaitingResult = true
                mainHandler.removeCallbacks(endWatchdog)
                mainHandler.postDelayed(endWatchdog, RESULT_WATCHDOG_MS)
            }

            override fun onError(error: Int) {
                if (cancelled || finished) return
                awaitingResult = false
                mainHandler.removeCallbacks(endWatchdog)
                val languageUnavailable =
                    error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                if (languageUnavailable && !offlineFallbackDone) {
                    offlineFallbackDone = true
                    this@SpeechSession.preferOffline = false
                    // Commit whatever was heard, then restart through the delayed path so the
                    // service finishes tearing down the failed session first.
                    appendSegment(lastPartial)
                    lastPartial = ""
                    if (stopping) deliver() else chainRestart()
                    return
                }
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                        // A segment with no speech: commit any partial, then keep listening or finish.
                        if (stopping) {
                            appendSegment(lastPartial)
                            lastPartial = ""
                            deliver()
                        } else {
                            transientErrors = 0
                            chainRestart()
                        }
                    }
                    // Transient recognizer errors must not end a long dictation: keep the text
                    // captured so far and restart with backoff. A chained restart racing the
                    // previous session commonly yields RECOGNIZER_BUSY / CLIENT; treating those
                    // as fatal is what truncated long dictations to the first segment.
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                    SpeechRecognizer.ERROR_CLIENT,
                    SpeechRecognizer.ERROR_SERVER,
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> {
                        appendSegment(lastPartial)
                        lastPartial = ""
                        if (stopping) {
                            deliver()
                        } else if (transientErrors < MAX_TRANSIENT_RETRIES) {
                            transientErrors += 1
                            chainRestart(delayMs = RESTART_BACKOFF_MS * transientErrors)
                        } else if (transcript.isNotEmpty()) {
                            deliver()
                        } else {
                            fail(callback, friendly(error))
                        }
                    }
                    else -> {
                        // Fatal (permissions, audio, language): send what we have.
                        appendSegment(lastPartial)
                        lastPartial = ""
                        if (transcript.isNotEmpty()) deliver() else fail(callback, friendly(error))
                    }
                }
            }

            override fun onResults(results: Bundle?) {
                if (cancelled || finished) return
                awaitingResult = false
                transientErrors = 0
                mainHandler.removeCallbacks(endWatchdog)
                val segment = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (stopping) {
                    appendSegment(segment.ifEmpty { lastPartial })
                    lastPartial = ""
                    deliver()
                } else {
                    // Keep the mic open for the next fragment of a long utterance.
                    chainRestart(segment)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (cancelled || finished) return
                // A late partial after onEndOfSpeech means the recognizer is still working;
                // leave the watchdog armed so a missing final result still restarts the chain.
                if (!awaitingResult) mainHandler.removeCallbacks(endWatchdog)
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (text.isEmpty()) return
                lastPartial = text
                markSpeech(callback)
                resetSilence()
                previewPending.set(previewText())
                schedulePreview(connection)
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        try {
            recognizer.startListening(buildIntent(preferOffline))
            resetSilence(RESTART_SILENCE_GRACE_MS)
            armSegmentTick()
            mainHandler.postDelayed(maxDuration, MAX_DURATION_MS)
        } catch (_: Exception) {
            finished = true
            releaseRecognizer()
            fail(callback, "Could not start the phone's speech recognizer. Try again.")
        }
    }

    private fun buildIntent(preferOffline: Boolean): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, preferOffline)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            // The English output lock means the utterance is English, whatever the language row says.
            when (if (outputMode == "english") "en" else languageMode) {
                "bn" -> putExtra(RecognizerIntent.EXTRA_LANGUAGE, "bn-BD")
                "en" -> putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            }
            val silence = if (autoStopOnSilence) SILENCE_FINALIZE_MS else HOLD_SILENCE_MS
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silence)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, silence)
        }

    /** Append a finalized fragment, keeping a single space between segments. */
    private fun appendSegment(segment: String) {
        val clean = segment.trim()
        if (clean.isEmpty()) return
        if (transcript.isNotEmpty()) transcript.append(' ')
        transcript.append(clean)
    }

    /**
     * Commit [finalizedSegment] (or the last partial) and schedule a restart for the next
     * fragment. The restart is delayed: calling startListening synchronously from inside
     * onResults/onError on the same recognizer races the previous session and commonly yields
     * ERROR_RECOGNIZER_BUSY / ERROR_CLIENT, which used to end long dictations early.
     */
    private fun chainRestart(finalizedSegment: String = "", delayMs: Long = RESTART_DELAY_MS) {
        if (finished || stopping || cancelled) return
        appendSegment(finalizedSegment.ifEmpty { lastPartial })
        lastPartial = ""
        awaitingResult = false
        mainHandler.removeCallbacks(endWatchdog)
        mainHandler.removeCallbacks(restartRunnable)
        restartPending = true
        mainHandler.postDelayed(restartRunnable, delayMs)
    }

    /** Actually start the next listening segment after the restart delay. */
    private fun startListeningNow() {
        if (finished || stopping || cancelled) return
        try {
            recognizer?.startListening(buildIntent(preferOffline))
            restartPending = false
            // Tap mode: allow the restarted recognizer time to bind and emit its first partial
            // before the silence auto-stop can finalize the utterance.
            resetSilence(RESTART_SILENCE_GRACE_MS)
            armSegmentTick()
        } catch (_: Exception) {
            restartPending = false
            // The recognizer died mid-utterance; deliver whatever was captured.
            if (transcript.isNotEmpty()) deliver() else fail(callback, "The phone's speech recognizer stopped. Try again.")
        }
    }

    /** Ask the recognizer to finalize; the next result/error delivers the transcript. */
    private fun finalizeNow() {
        if (finished) return
        stopping = true
        mainHandler.removeCallbacks(silenceEnd)
        if (restartPending) {
            restartPending = false
            mainHandler.removeCallbacks(restartRunnable)
            deliver()
        } else {
            recognizer?.stopListening() ?: deliver()
        }
    }

    private fun deliver() {
        if (finished) return
        finished = true
        appendSegment(lastPartial)
        lastPartial = ""
        val text = transcript.toString().trim()
        val cb = callback
        releaseRecognizer()
        mainHandler.post { if (!cancelled) cb?.onResult(text) }
    }

    /** Tap mode only: a trailing pause with no new speech ends the utterance. */
    private fun resetSilence(delayMs: Long = SILENCE_FINALIZE_MS) {
        if (!autoStopOnSilence) return
        mainHandler.removeCallbacks(silenceEnd)
        mainHandler.postDelayed(silenceEnd, delayMs)
    }

    /** Chop continuous speech into captured segments even without a natural endpoint. */
    private fun armSegmentTick() {
        mainHandler.removeCallbacks(segmentTick)
        mainHandler.postDelayed(segmentTick, SEGMENT_MS)
    }

    private fun previewText(): String {
        val base = transcript.toString().trim()
        val partial = lastPartial.trim()
        return when {
            base.isEmpty() -> partial
            partial.isEmpty() -> base
            else -> "$base $partial"
        }
    }

    private fun markSpeech(callback: Callback) {
        if (speechHeard) return
        speechHeard = true
        mainHandler.post {
            if (!cancelled && !finished) callback.onSpeech()
        }
    }

    /** Latest-only coalescing: at most one preview in flight; newer partials replace older ones. */
    private fun schedulePreview(connection: PcConnection) {
        if (!previewQueued.compareAndSet(false, true)) return
        try {
            previewWorker.execute {
                val latest = previewPending.getAndSet(null)
                previewQueued.set(false)
                if (latest != null && !cancelled && !finished) {
                    try {
                        postJson(
                            connection.host, connection.port, connection.fingerprint,
                            "/v1/preview",
                            JSONObject().put("text", latest).put("output", outputMode),
                            connection.sessionToken,
                        )
                    } catch (_: Exception) {
                        // Preview is best effort; the final transcript still gets sent.
                    }
                }
                if (previewPending.get() != null) schedulePreview(connection)
            }
        } catch (_: RejectedExecutionException) {
            previewQueued.set(false)
        }
    }

    private fun releaseRecognizer() {
        mainHandler.removeCallbacks(maxDuration)
        mainHandler.removeCallbacks(silenceEnd)
        mainHandler.removeCallbacks(endWatchdog)
        mainHandler.removeCallbacks(segmentTick)
        mainHandler.removeCallbacks(restartRunnable)
        restartPending = false
        recognizer?.destroy()
        recognizer = null
        previewPending.set(null)
        previewWorker.shutdownNow()
    }

    private fun fail(callback: Callback?, message: String) {
        mainHandler.post {
            if (!cancelled) callback?.onError(message)
        }
    }

    private fun friendly(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            "Speech recognition has no offline pack for this language and no internet. Install the offline pack in your phone's speech settings, or connect to the internet."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            "Microphone permission is required. Tap to open VoiceBeam and allow it."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
            "The phone's speech recognizer is busy. Wait a moment and try again."
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            "The phone's speech service does not support the selected language. Choose another language or install its offline pack."
        SpeechRecognizer.ERROR_AUDIO ->
            "Could not read the microphone. Another app may be using it."
        else ->
            "The phone's speech recognition failed (error $error). Try again."
    }

    companion object {
        /** Tap mode: finalize after a short trailing pause. */
        private const val SILENCE_FINALIZE_MS = 1800L

        /** Tap mode: after a chained restart, give the recognizer time to bind before auto-stop. */
        private const val RESTART_SILENCE_GRACE_MS = 4500L

        /** Hold mode: the release finalizes, so tolerate long thinking pauses. */
        private const val HOLD_SILENCE_MS = 60_000L

        /** Restart if the recognizer endpoints but delivers nothing within this window. */
        private const val RESULT_WATCHDOG_MS = 2500L

        /** Force a segment boundary at this interval during continuous speech. */
        private const val SEGMENT_MS = 9000L

        /** Delay before restarting the recognizer so the previous session finishes tearing down. */
        private const val RESTART_DELAY_MS = 120L

        /** Base backoff for retries after a transient recognizer error. */
        private const val RESTART_BACKOFF_MS = 300L

        /** How many consecutive transient errors to retry before delivering what we have. */
        private const val MAX_TRANSIENT_RETRIES = 4

        /** Keeps a session under the audio cap even if silence detection never fires. */
        private const val MAX_DURATION_MS = 170_000L
    }
}