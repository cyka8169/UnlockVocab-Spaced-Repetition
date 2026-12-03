package com.huy.unlockvocab.audio

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale

/**
 * Process-wide self-healing TextToSpeech manager shared across UnlockService overlay
 * and MainActivity screens. Automatically detects dead/unbound TTS service binders
 * (e.g. when com.google.android.tts restarts after long uptime), rebinds, and replays
 * the pending utterance seamlessly.
 */
class TtsSpeaker private constructor(context: Context) {
    private enum class State {
        IDLE,
        INITIALIZING,
        READY
    }

    private data class SpeakRequest(
        val word: String,
        val tagPrefix: String,
        val retriesLeft: Int,
        val onFailure: ((String) -> Unit)?
    )

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var tts: TextToSpeech? = null
    private var state: State = State.IDLE
    private var initStartedAtMs: Long = 0L
    private var initGeneration: Long = 0L
    private var activeLocale: Locale = Locale.US
    private var pendingRequest: SpeakRequest? = null
    private var retryRunnable: Runnable? = null
    private val activeRequests = LinkedHashMap<String, SpeakRequest>()

    fun warmUp() {
        ensureHealthy()
    }

    fun ensureHealthy() {
        runOnMain {
            when (state) {
                State.IDLE -> reinitializeEngineLocked("warmup_idle")
                State.INITIALIZING -> {
                    val elapsed = SystemClock.elapsedRealtime() - initStartedAtMs
                    if (elapsed > INIT_TIMEOUT_MS) {
                        Log.w(TAG, "TTS initialization timed out (${elapsed}ms), reinitializing")
                        reinitializeEngineLocked("warmup_timeout")
                    }
                }
                State.READY -> {
                    val engine = tts
                    val healthy = try {
                        engine != null && engine.isLanguageAvailable(activeLocale) >= TextToSpeech.LANG_AVAILABLE
                    } catch (_: Exception) {
                        false
                    }
                    if (!healthy) {
                        Log.w(TAG, "TTS binder unhealthy on probe, rebinding proactively")
                        reinitializeEngineLocked("probe_unhealthy")
                    }
                }
            }
        }
    }

    fun speak(word: String, tagPrefix: String = "tts", onFailure: ((String) -> Unit)? = null) {
        val cleanWord = word.trim()
        if (cleanWord.isEmpty()) return

        runOnMain {
            cancelScheduledRetryLocked()
            val request = SpeakRequest(
                word = cleanWord,
                tagPrefix = tagPrefix,
                retriesLeft = 1,
                onFailure = onFailure
            )
            speakInternalLocked(request)
        }
    }

    fun cancelPendingAndStop() {
        runOnMain {
            pendingRequest = null
            cancelScheduledRetryLocked()
            activeRequests.clear()
            if (state == State.READY) {
                try {
                    tts?.stop()
                } catch (_: Exception) {
                }
            }
        }
    }

    fun shutdown() {
        runOnMain {
            pendingRequest = null
            cancelScheduledRetryLocked()
            activeRequests.clear()
            teardownEngineLocked()
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun cancelScheduledRetryLocked() {
        retryRunnable?.let { mainHandler.removeCallbacks(it) }
        retryRunnable = null
    }

    private fun speakInternalLocked(req: SpeakRequest) {
        when (state) {
            State.READY -> {
                val engine = tts
                if (engine == null) {
                    pendingRequest = req
                    reinitializeEngineLocked("engine_null")
                    return
                }
                val utteranceId = "${req.tagPrefix}_${System.nanoTime()}"
                if (activeRequests.size > 16) {
                    val firstKey = activeRequests.keys.firstOrNull()
                    if (firstKey != null) activeRequests.remove(firstKey)
                }
                activeRequests[utteranceId] = req

                val result = try {
                    engine.speak(req.word, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
                } catch (e: Exception) {
                    Log.w(TAG, "TTS speak exception: ${e.message}")
                    TextToSpeech.ERROR
                }

                if (result != TextToSpeech.SUCCESS) {
                    activeRequests.remove(utteranceId)
                    Log.w(TAG, "TTS speak failed (code=$result) for '${req.word}', rebinding engine")
                    if (req.retriesLeft > 0) {
                        pendingRequest = req.copy(retriesLeft = req.retriesLeft - 1)
                        reinitializeEngineLocked("speak_failed_$result")
                    } else {
                        teardownEngineLocked()
                        req.onFailure?.invoke("Không thể phát âm lúc này, hãy thử bấm Nghe lại.")
                    }
                }
            }
            State.INITIALIZING -> {
                pendingRequest = req
                val elapsed = SystemClock.elapsedRealtime() - initStartedAtMs
                if (elapsed > INIT_TIMEOUT_MS) {
                    Log.w(TAG, "TTS initialization stalled (${elapsed}ms) on speak, rebinding")
                    reinitializeEngineLocked("init_timeout")
                }
            }
            State.IDLE -> {
                pendingRequest = req
                reinitializeEngineLocked("idle_on_speak")
            }
        }
    }

    private fun reinitializeEngineLocked(reason: String) {
        teardownEngineLocked()
        val gen = initGeneration
        state = State.INITIALIZING
        initStartedAtMs = SystemClock.elapsedRealtime()
        Log.d(TAG, "TTS initializing (gen=$gen, reason=$reason)")

        try {
            tts = TextToSpeech(appContext) { status ->
                mainHandler.post {
                    handleInitCompleted(gen, status)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "TTS creation failed: ${e.message}")
            teardownEngineLocked()
            val pending = pendingRequest
            pendingRequest = null
            pending?.onFailure?.invoke("Không khởi tạo được bộ phát âm trên máy.")
        }
    }

    private fun handleInitCompleted(gen: Long, status: Int) {
        if (gen != initGeneration) return

        if (status != TextToSpeech.SUCCESS) {
            Log.w(TAG, "TTS init failed (gen=$gen, status=$status)")
            teardownEngineLocked()
            val pending = pendingRequest
            if (pending != null && pending.retriesLeft > 0) {
                val decremented = pending.copy(retriesLeft = pending.retriesLeft - 1)
                pendingRequest = decremented
                cancelScheduledRetryLocked()
                val runnable = Runnable {
                    retryRunnable = null
                    if (pendingRequest != null && state == State.IDLE) {
                        reinitializeEngineLocked("retry_after_init_error")
                    }
                }
                retryRunnable = runnable
                mainHandler.postDelayed(runnable, RETRY_DELAY_MS)
            } else if (pending != null) {
                pendingRequest = null
                pending.onFailure?.invoke("Không kết nối được bộ phát âm tiếng Anh trên máy.")
            }
            return
        }

        val engine = tts ?: return
        try {
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
        } catch (_: Exception) {
        }

        val chosen = listOf(Locale.US, Locale.UK, Locale.ENGLISH).firstOrNull { locale ->
            val res = try {
                engine.setLanguage(locale)
            } catch (_: Exception) {
                TextToSpeech.LANG_NOT_SUPPORTED
            }
            res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
        }

        if (chosen == null) {
            Log.w(TAG, "TTS missing English voice data (gen=$gen)")
            teardownEngineLocked()
            val pending = pendingRequest
            pendingRequest = null
            pending?.onFailure?.invoke("Máy chưa có dữ liệu giọng đọc tiếng Anh offline.")
            return
        }

        activeLocale = chosen
        state = State.READY

        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) {
                if (utteranceId == null) return
                mainHandler.post {
                    if (gen == initGeneration) {
                        activeRequests.remove(utteranceId)
                    }
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                onError(utteranceId, TextToSpeech.ERROR)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                mainHandler.post {
                    if (gen != initGeneration) return@post
                    val req = if (utteranceId != null) activeRequests.remove(utteranceId) else null
                    Log.w(TAG, "TTS utterance error code=$errorCode id=$utteranceId")
                    if (req != null && req.retriesLeft > 0 && pendingRequest == null) {
                        pendingRequest = req.copy(retriesLeft = req.retriesLeft - 1)
                        reinitializeEngineLocked("utterance_error_$errorCode")
                    } else {
                        if (errorCode == TextToSpeech.ERROR_SERVICE ||
                            errorCode == TextToSpeech.ERROR_SYNTHESIS ||
                            errorCode == TextToSpeech.ERROR_OUTPUT
                        ) {
                            teardownEngineLocked()
                        }
                        req?.onFailure?.invoke("Không thể phát âm lúc này, hãy thử bấm Nghe lại.")
                    }
                }
            }
        })

        Log.d(TAG, "TTS ready (gen=$gen, locale=$chosen)")
        val pending = pendingRequest
        if (pending != null) {
            pendingRequest = null
            speakInternalLocked(pending)
        }
    }

    private fun teardownEngineLocked() {
        initGeneration++
        state = State.IDLE
        initStartedAtMs = 0L
        val existing = tts
        tts = null
        if (existing != null) {
            try {
                existing.setOnUtteranceProgressListener(null)
            } catch (_: Exception) {
            }
            try {
                existing.stop()
            } catch (_: Exception) {
            }
            try {
                existing.shutdown()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "UnlockVocab"
        private const val INIT_TIMEOUT_MS = 4_000L
        private const val RETRY_DELAY_MS = 350L

        @Volatile
        private var INSTANCE: TtsSpeaker? = null

        fun getInstance(context: Context): TtsSpeaker =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: TtsSpeaker(context).also { INSTANCE = it }
            }
    }
}
