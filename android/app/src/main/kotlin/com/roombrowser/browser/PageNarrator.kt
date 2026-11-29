package com.roombrowser.browser

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * Reads a page's text aloud through the device's TextToSpeech engine.
 *
 * WHY A DEDICATED CLASS. The TTS contract is awkward: [TextToSpeech] init is
 * asynchronous, its queue is global to the instance, and pause support is
 * engine-dependent — some engines implement [TextToSpeech.stop] mid-utterance,
 * others swallow it. The narrator therefore owns the awkwardness and exposes a
 * plain state machine the ViewModel can mirror into Compose:
 *
 * - Text is CHUNKED into sentence-bounded pieces below 3500 chars. Long pages
 *   cannot go in as one utterance (engines silently drop oversized text), and
 *   chunk boundaries are what makes pause/resume deterministic: pause stops
 *   the queue and records WHICH chunk was speaking; resume re-queues from that
 *   chunk. Granularity is per-chunk, not mid-sentence — every engine honors
 *   that.
 * - Every utterance carries an id ("chunk-N"); [UtteranceProgressListener] is
 *   how the narrator learns where playback actually is, because reading
 *   `isSpeaking()` polls and races.
 *
 * TTS callbacks arrive on the thread that created the engine — the ViewModel
 * constructs this on the main thread, so Compose state writes from the
 * callbacks are legal.
 *
 * @param context any context — the engine outlives the screen it started
 *   from, so the application context is the right one to pass.
 * @param onStateChange called with the new state after every transition;
 *   `null` means the narration ended (finished, stopped, or failed to start).
 */
class PageNarrator(
    context: Context,
    private val onStateChange: (State?) -> Unit
) {

    /** The bar's whole world: whether it shows, and what its controls do. */
    data class State(
        val isPaused: Boolean,
        /** The chunk currently being spoken, 0-based. */
        val chunkIndex: Int,
        val chunkCount: Int
    )

    private var tts: TextToSpeech? = null

    /** TTS engines boot asynchronously; nothing speaks until this flips. */
    private var ready: Boolean = false

    /** A [start] that arrived before the engine finished booting. */
    private var pendingText: String? = null

    private var chunks: List<String> = emptyList()

    /** The chunk the engine is (or was last) speaking — pause resumes here. */
    private var currentChunk: Int = 0

    private var paused: Boolean = false

    private val listener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            currentChunk = utteranceId?.removePrefix("chunk-")?.toIntOrNull() ?: currentChunk
            onStateChange(activeState())
        }

        override fun onDone(utteranceId: String?) {
            val index = utteranceId?.removePrefix("chunk-")?.toIntOrNull() ?: return
            if (index >= chunks.lastIndex) {
                // The last chunk finished on its own — the bar has no reason
                // to exist over a silent page.
                reset()
                onStateChange(null)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            // An engine giving up mid-read must not leave a stuck bar: end
            // the narration the same way a natural finish does.
            reset()
            onStateChange(null)
        }
    }

    init {
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                // The device's default locale is the honest choice for a page
                // we have not classified: a language switch mid-page is worse
                // than the engine's own fallback.
                tts?.language = Locale.getDefault()
                ready = true
                pendingText?.let { text ->
                    pendingText = null
                    begin(text)
                }
            } else {
                ready = false
                pendingText = null
                onStateChange(null)
            }
        }
        tts?.setOnUtteranceProgressListener(listener)
    }

    /** The state the bar renders, or null when nothing is going on. */
    fun state(): State? = if (paused || chunks.isNotEmpty()) activeState() else null

    /**
     * Begin reading [text]. Safe to call before the engine finished booting —
     * the text parks until the engine answers, then plays.
     */
    fun start(text: String) {
        if (!ready) {
            pendingText = text
            return
        }
        begin(text)
    }

    private fun begin(text: String) {
        paused = false
        currentChunk = 0
        chunks = splitIntoChunks(text)
        speakFrom(0)
    }

    fun pause() {
        if (paused || chunks.isEmpty()) return
        paused = true
        // stop() flushes the queue; the recorded [currentChunk] is where the
        // resume picks up. That is the whole pause implementation.
        runCatching { tts?.stop() }
        onStateChange(activeState())
    }

    fun resume() {
        if (!paused) return
        paused = false
        speakFrom(currentChunk)
    }

    fun stop() {
        reset()
        runCatching { tts?.stop() }
        onStateChange(null)
    }

    /** The engine belongs to this object's lifetime — released by the owner's onCleared. */
    fun shutdown() {
        reset()
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
    }

    private fun speakFrom(fromIndex: Int) {
        val engine = tts ?: return
        chunks.drop(fromIndex).forEachIndexed { offset, chunk ->
            val params = android.os.Bundle()
            engine.speak(
                chunk,
                if (offset == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD,
                params,
                "chunk-${fromIndex + offset}"
            )
        }
        onStateChange(activeState())
    }

    private fun activeState() = State(
        isPaused = paused,
        chunkIndex = currentChunk,
        chunkCount = chunks.size
    )

    private fun reset() {
        paused = false
        currentChunk = 0
        chunks = emptyList()
    }

    /**
     * Sentence-bounded chunks under [MAX_CHUNK]. Splitting on sentence ends
     * keeps a pause from landing mid-word; joining short sentences up to the
     * cap keeps the queue from becoming one utterance per line (some engines
     * add a pause between utterances).
     */
    private fun splitIntoChunks(text: String): List<String> {
        val normalized = text.replace(Regex("\\s+"), " ").trim()
        if (normalized.isEmpty()) return emptyList()
        val sentences = normalized.split(Regex("(?<=[.!?])\\s+"))
        val out = mutableListOf<String>()
        val current = StringBuilder()
        for (sentence in sentences) {
            var piece = sentence
            // A single monster sentence (URLs, no punctuation) gets a hard
            // cut — never hand the engine an oversized utterance.
            while (piece.length > MAX_CHUNK) {
                if (current.isNotEmpty()) {
                    out.add(current.toString().trim())
                    current.setLength(0)
                }
                out.add(piece.substring(0, MAX_CHUNK))
                piece = piece.substring(MAX_CHUNK)
            }
            if (current.length + piece.length + 1 > MAX_CHUNK) {
                out.add(current.toString().trim())
                current.setLength(0)
            }
            if (current.isNotEmpty()) current.append(' ')
            current.append(piece)
        }
        if (current.isNotBlank()) {
            out.add(current.toString().trim())
        }
        return out.filter { it.isNotBlank() }
    }

    companion object {
        /** Comfortably under every engine's utterance limit (~4000). */
        private const val MAX_CHUNK = 3500
    }
}
