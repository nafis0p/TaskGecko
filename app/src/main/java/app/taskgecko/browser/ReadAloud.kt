package app.taskgecko.browser

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.taskgecko.data.DebugLog
import java.util.Locale

/**
 * Reads selected page text aloud with Android's built-in text-to-speech engine. The engine is
 * created on first use, long selections are split into engine-sized parts, and starting a new
 * selection stops the previous one. State changes happen on the main thread.
 */
class ReadAloud(context: Context) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ready = false
    private var initializing = false
    private var failed = false
    private var pending: String? = null
    private var generation = 0
    private var currentPrefix = ""
    private var lastUtteranceId = ""

    /** True while selected text is being read (or the speech engine is starting). */
    var speaking by mutableStateOf(false)
        private set

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) {
            main.post {
                if (utteranceId != null && utteranceId == lastUtteranceId) {
                    speaking = false
                    currentPrefix = ""
                    lastUtteranceId = ""
                    DebugLog.i(TAG, "Finished")
                }
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            onSpeechError(utteranceId)
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            onSpeechError(utteranceId)
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            main.post {
                if (isCurrent(utteranceId)) {
                    speaking = false
                    currentPrefix = ""
                    lastUtteranceId = ""
                }
            }
        }
    }

    private fun onSpeechError(utteranceId: String?) {
        main.post {
            if (!isCurrent(utteranceId)) return@post
            speaking = false
            currentPrefix = ""
            lastUtteranceId = ""
            DebugLog.w(TAG, "Speech engine reported an error")
            runCatching { tts?.stop() }
            toast("Could not read this text aloud")
        }
    }

    private fun isCurrent(utteranceId: String?): Boolean =
        utteranceId != null && currentPrefix.isNotEmpty() && utteranceId.startsWith(currentPrefix)

    private fun toast(message: String) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
        } else {
            main.post { Toast.makeText(appContext, message, Toast.LENGTH_LONG).show() }
        }
    }

    private fun ensureEngine(): TextToSpeech? {
        if (failed) return null
        tts?.let { return it }
        if (initializing) return null
        initializing = true
        val created = runCatching {
            TextToSpeech(appContext) { status ->
                main.post { handleInit(status) }
            }
        }.getOrNull()
        tts = created
        if (created == null) {
            initializing = false
            failed = true
            DebugLog.w(TAG, "Text-to-speech engine could not be created")
            toast("Read aloud is not available on this device")
        }
        return created
    }

    private fun handleInit(status: Int) {
        initializing = false
        if (status != TextToSpeech.SUCCESS) {
            ready = false
            failed = true
            pending = null
            speaking = false
            runCatching { tts?.shutdown() }
            tts = null
            DebugLog.w(TAG, "Text-to-speech engine failed to start (status=$status)")
            toast("Read aloud is not available on this device")
            return
        }
        val engine = tts
        if (engine == null) {
            ready = false
            failed = true
            pending = null
            speaking = false
            return
        }
        ready = true
        runCatching {
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            engine.setOnUtteranceProgressListener(progressListener)
        }
        chooseLanguage(engine)
        val text = pending
        pending = null
        if (text != null) {
            speakNow(text, engine)
        } else {
            speaking = false
        }
    }

    private fun chooseLanguage(engine: TextToSpeech) {
        val default = Locale.getDefault()
        val result = runCatching { engine.setLanguage(default) }
            .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            val fallback = runCatching { engine.setLanguage(Locale.US) }
                .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            if (fallback == TextToSpeech.LANG_MISSING_DATA || fallback == TextToSpeech.LANG_NOT_SUPPORTED) {
                DebugLog.w(TAG, "No installed voice matches the device language or English")
            }
        }
    }

    /** Reads [text] aloud, stopping any speech that is already playing. */
    fun speak(text: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { speak(text) }
            return
        }
        val clean = text.trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return
        if (ready) {
            val engine = tts
            if (engine == null) {
                failed = true
                speaking = false
                toast("Read aloud is not available on this device")
                return
            }
            speakNow(clean, engine)
            return
        }
        pending = clean
        speaking = true
        val engine = ensureEngine()
        if (engine == null && !initializing) {
            // ensureEngine already reported a failure.
            pending = null
            speaking = false
        }
    }

    private fun speakNow(text: String, engine: TextToSpeech) {
        val pieces = splitForSpeech(text)
        if (pieces.isEmpty()) {
            speaking = false
            return
        }
        generation++
        val prefix = "$ID_PREFIX$generation-"
        currentPrefix = prefix
        lastUtteranceId = prefix + pieces.lastIndex
        var started = false
        var error = false
        for ((index, piece) in pieces.withIndex()) {
            val id = prefix + index
            val params = Bundle().apply {
                putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, id)
            }
            val result = runCatching {
                engine.speak(
                    piece,
                    if (index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD,
                    params,
                    id,
                )
            }.getOrDefault(TextToSpeech.ERROR)
            if (result != TextToSpeech.SUCCESS) {
                error = true
                break
            }
            started = true
        }
        if (!started || error) {
            runCatching { engine.stop() }
            speaking = false
            currentPrefix = ""
            lastUtteranceId = ""
            DebugLog.w(TAG, "Could not start reading aloud")
            toast("Could not read this text aloud")
            return
        }
        speaking = true
        DebugLog.i(TAG, "Started (" + text.length + " characters, " + pieces.size + " parts)")
    }

    /** Long selections are split at sentence or word boundaries under the engine's size limit. */
    private fun splitForSpeech(text: String): List<String> {
        val max = TextToSpeech.getMaxSpeechInputLength().coerceAtLeast(400)
        val limit = (max - 64).coerceAtLeast(300)
        if (text.length <= limit) return listOf(text)
        val out = ArrayList<String>()
        var rest = text
        while (rest.length > limit) {
            var cut = limit
            val boundary = rest.lastIndexOfAny(charArrayOf('.', '!', '?', '\n', ';'), limit - 1)
            if (boundary >= limit / 2) {
                cut = boundary + 1
            } else {
                val space = rest.lastIndexOf(' ', limit - 1)
                if (space >= limit / 2) cut = space
            }
            if (cut <= 0) cut = limit
            val part = rest.substring(0, cut).trim()
            if (part.isNotEmpty()) out.add(part)
            rest = rest.substring(cut).trimStart()
        }
        if (rest.isNotBlank()) out.add(rest.trim())
        return out
    }

    /** Stops reading aloud. Keeps the speech engine ready for the next selection. */
    fun stop() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { stop() }
            return
        }
        val wasSpeaking = speaking
        pending = null
        generation++
        currentPrefix = ""
        lastUtteranceId = ""
        speaking = false
        runCatching { tts?.stop() }
        if (wasSpeaking) DebugLog.i(TAG, "Stopped")
    }

    /** Frees the Android text-to-speech engine. The activity calls this when it is destroyed. */
    fun release() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { release() }
            return
        }
        stop()
        ready = false
        initializing = false
        val engine = tts
        tts = null
        runCatching { engine?.shutdown() }
    }

    private companion object {
        const val TAG = "ReadAloud"
        const val ID_PREFIX = "taskgecko-read-"
    }
}
