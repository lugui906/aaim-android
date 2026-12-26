package com.chinai3.android.device

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 朗读 — Android's own TextToSpeech engine.
 *
 * The desktop used a host TTS binary; Android ships a proper engine, so this is
 * simply a thin wrapper. The engine is created lazily and asynchronously: init
 * can fail (no engine installed, unsupported locale) and the caller must not
 * block a request thread waiting for it.
 *
 * Language follows the device locale, falling back to Chinese then US English,
 * because the UI is Chinese-first.
 */
class Speaker(private val ctx: Context) {

    private var tts: TextToSpeech? = null
    private val ready = AtomicBoolean(false)
    private val pending = ArrayDeque<String>()

    @Volatile
    var lastError: String? = null
        private set

    val isReady: Boolean get() = ready.get()

    private fun ensure(): TextToSpeech? {
        if (tts != null) return tts
        return try {
            val engine = TextToSpeech(ctx) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val e = tts
                    if (e != null) {
                        val locale = pickLocale(e)
                        runCatching { e.language = locale }
                        e.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {}
                            override fun onDone(utteranceId: String?) {}
                            @Deprecated("deprecated in API 21")
                            override fun onError(utteranceId: String?) {}
                            override fun onError(utteranceId: String?, errorCode: Int) {
                                lastError = "TTS error $errorCode"
                            }
                        })
                        ready.set(true)
                        lastError = null
                        // Flush anything requested before the engine came up.
                        while (pending.isNotEmpty()) speakNow(e, pending.removeFirst())
                    }
                } else {
                    lastError = "TTS init failed ($status)"
                    Log.w(TAG, "TextToSpeech init failed: $status")
                }
            }
            tts = engine
            engine
        } catch (t: Throwable) {
            lastError = "TTS unavailable: ${t.message}"
            Log.w(TAG, "TextToSpeech construction failed", t)
            null
        }
    }

    private fun pickLocale(e: TextToSpeech): Locale {
        val device = Locale.getDefault()
        val available = runCatching { e.isLanguageAvailable(device) }.getOrDefault(-1)
        if (available >= TextToSpeech.LANG_AVAILABLE) return device
        for (cand in listOf(Locale.SIMPLIFIED_CHINESE, Locale.CHINA, Locale.US)) {
            val ok = runCatching { e.isLanguageAvailable(cand) }.getOrDefault(-1)
            if (ok >= TextToSpeech.LANG_AVAILABLE) return cand
        }
        return Locale.US
    }

    /**
     * @param voiceCall route the audio into the call path (earpiece/headset)
     *   instead of normal media output. Set from each call, never left sticky —
     *   a leaked attribute would send ordinary 朗读 to the earpiece.
     */
    fun speak(text: String, voiceCall: Boolean = false): String {
        val body = text.trim()
        if (body.isEmpty()) return "ERROR: 没有可朗读的文字"
        val e = ensure()
        if (e == null) return "ERROR: ${lastError ?: "系统没有可用的语音引擎"}"
        if (!ready.get()) {
            // Queue it; init is still in flight.
            if (pending.size < 8) pending.addLast(body)
            return "正在准备语音引擎，稍等一下就会朗读"
        }
        applyAudioAttributes(e, voiceCall)
        speakNow(e, body)
        return "正在朗读"
    }

    private fun applyAudioAttributes(e: TextToSpeech, voiceCall: Boolean) {
        runCatching {
            val usage = if (voiceCall) {
                AudioAttributes.USAGE_VOICE_COMMUNICATION
            } else {
                AudioAttributes.USAGE_MEDIA
            }
            e.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
        }
    }

    private fun speakNow(e: TextToSpeech, body: String) {
        // Long replies would be read forever; cap what we hand to the engine.
        val clipped = if (body.length > MAX_CHARS) body.take(MAX_CHARS) + "……" else body
        runCatching {
            e.speak(clipped, TextToSpeech.QUEUE_FLUSH, null, "chinai3-${System.currentTimeMillis()}")
        }.onFailure { lastError = "朗读失败：${it.message}" }
    }

    fun stop(): String {
        runCatching { tts?.stop() }
        pending.clear()
        return "已停止朗读"
    }

    fun shutdown() {
        runCatching { tts?.shutdown() }
        tts = null
        ready.set(false)
    }

    private companion object {
        const val TAG = "Speaker"
        const val MAX_CHARS = 3000
    }
}
