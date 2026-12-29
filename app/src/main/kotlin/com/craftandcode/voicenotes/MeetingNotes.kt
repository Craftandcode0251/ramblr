package com.craftandcode.voicenotes

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Turns a diarized transcript into notes.
 *
 * The on-device cleanup model does the writing when one is installed: it is the only model this
 * app ships that runs without a key and without sending a room's conversation anywhere. When no
 * model is installed (or generation fails) [deterministic] produces a plain but honest digest --
 * who was there, who spoke how long, and the transcript -- rather than an empty screen.
 *
 * Long meetings are handled in chunks and then merged: the local model's context is small
 * ([LlamaCppInference.DEFAULT_CONTEXT_SIZE] tokens), so a 40-minute transcript cannot be one
 * prompt. Each chunk is a fresh model instance, because the native conversation keeps history
 * between completions and a second chunk would otherwise be answered against the first.
 *
 * Everything here is language-agnostic: the prompt asks for the notes in the language(s) spoken
 * and never asks for a translation.
 */
object MeetingNotes {

    private const val TAG = "MeetingNotes"

    /** Prompt budget per call: ~4500 characters is roughly 1100 tokens of a 2048-token context,
     *  leaving room for the system prompt and the reply. */
    const val MAX_CHUNK_CHARS = 4500

    /** Hard cap on model calls per meeting, so a 2-hour recording cannot spin for an hour. */
    const val MAX_CHUNKS = 6

    /** Per-call wall-clock budget. The phone is also recording/decoding; a chunk that blows this
     *  is dropped and the rest still run. */
    private const val CHUNK_DEADLINE_MS = 90_000L

    val SYSTEM_PROMPT: String = """
        You write meeting notes from a transcript of people talking in a room.

        Rules:
        1. Write in the language the meeting was mostly held in. If it was mixed, keep the mix: never translate Hindi, Hinglish or any other language into English.
        2. Use the speaker names exactly as the transcript labels them.
        3. Never invent decisions, names, numbers or action items. If something was not said, leave it out.
        4. Keep it short: bullets, not paragraphs.

        Output exactly these sections, and leave a section out when the meeting had nothing for it:
        Summary: 3-6 bullets on what was discussed.
        Decisions: what was actually agreed, one bullet each.
        Action items: one bullet each, starting with the person responsible.
        Open questions: what was left unresolved.
    """.trimIndent()

    private val MERGE_PROMPT: String = """
        You merge partial meeting notes into one set of notes.

        Rules:
        1. Keep the language(s) of the partial notes. Never translate.
        2. Keep speaker names exactly as written.
        3. Drop duplicates, keep everything that was actually said, and never add anything new.

        Output the same sections as the partial notes: Summary, Decisions, Action items, Open questions.
    """.trimIndent()

    /** One line per turn: `Name (m:ss): text`, which is what both the model and the reader get. */
    fun transcript(meeting: Meeting): String = buildString {
        for (t in meeting.turns) {
            append(meeting.nameOf(t.speaker))
            append(" (")
            append(clock(t.startMs))
            append("): ")
            appendLine(t.text)
        }
    }.trimEnd()

    fun clock(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    /** Splits the transcript on turn boundaries so no chunk starts mid-sentence. */
    fun chunks(meeting: Meeting, maxChars: Int = MAX_CHUNK_CHARS, maxChunks: Int = MAX_CHUNKS): List<String> {
        val out = ArrayList<String>()
        val current = StringBuilder()
        for (t in meeting.turns) {
            val line = "${meeting.nameOf(t.speaker)} (${clock(t.startMs)}): ${t.text}"
            if (current.isNotEmpty() && current.length + line.length + 1 > maxChars) {
                out.add(current.toString())
                current.setLength(0)
                if (out.size == maxChunks) return out
            }
            if (current.isNotEmpty()) current.append('\n')
            current.append(line)
        }
        if (current.isNotEmpty()) out.add(current.toString())
        return out
    }

    /** The always-available digest: no model, no invention, just the facts of the recording. */
    fun deterministic(meeting: Meeting): String = buildString {
        appendLine("Meeting, ${clock(meeting.durationMs)} long, ${meeting.speakers.size} voice${if (meeting.speakers.size == 1) "" else "s"}.")
        appendLine()
        appendLine("Who spoke:")
        val talk = meeting.talkTimeMs()
        for (s in meeting.speakers) {
            val ms = talk[s.index] ?: 0L
            appendLine("- ${s.name}: ${clock(ms)} (${meeting.turns.count { it.speaker == s.index }} turn${if (meeting.turns.count { it.speaker == s.index } == 1) "" else "s"})")
        }
        appendLine()
        appendLine("Transcript:")
        append(transcript(meeting))
    }

    /**
     * Notes for [meeting], from the on-device model when one is installed. Never throws: any
     * failure falls back to [deterministic] so a processed meeting always has something to read.
     */
    fun generate(
        context: Context,
        meeting: Meeting,
        isCancelled: () -> Boolean = { false },
    ): String {
        val modelFile: File = runCatching {
            ModelDownloader.localCleanupModelFile(context, LocalCleanupProvider.selectedModel(context))
        }.getOrNull() ?: return deterministic(meeting)
        if (!modelFile.isFile) return deterministic(meeting)

        val parts = chunks(meeting)
        if (parts.isEmpty()) return deterministic(meeting)

        val partials = ArrayList<String>(parts.size)
        for (part in parts) {
            if (isCancelled()) break
            val text = complete(modelFile, SYSTEM_PROMPT, part, isCancelled)
            if (!text.isNullOrBlank()) partials.add(text.trim())
        }
        if (partials.isEmpty()) return deterministic(meeting)
        if (partials.size == 1) return partials.first()

        val joined = partials.joinToString("\n\n")
        val merged = if (joined.length <= MAX_CHUNK_CHARS * 2) {
            complete(modelFile, MERGE_PROMPT, joined, isCancelled)
        } else {
            null
        }
        return (merged ?: joined).trim()
    }

    /** One completion on a freshly loaded model; null when the load or the generation failed. */
    private fun complete(
        modelFile: File,
        systemPrompt: String,
        userText: String,
        isCancelled: () -> Boolean,
    ): String? {
        val llama = LlamaCppInference()
        return try {
            llama.load(modelFile.absolutePath)
            val deadline = System.currentTimeMillis() + CHUNK_DEADLINE_MS
            llama.complete(systemPrompt, userText, deadlineAtMs = deadline, isCancelled = isCancelled)
        } catch (t: Throwable) {
            // A model that is too large for this phone's memory, a deadline abort, a thermal stop:
            // none of them should cost the user the transcript.
            Log.w(TAG, "Note generation failed: ${t.javaClass.simpleName}")
            null
        } finally {
            runCatching { llama.close() }
        }
    }
}
