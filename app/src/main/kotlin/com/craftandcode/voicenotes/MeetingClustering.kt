package com.craftandcode.voicenotes

import kotlin.math.sqrt

/**
 * Groups per-utterance speaker embeddings into "who spoke when" clusters.
 *
 * This is the naming version of diarization, deliberately: no model decides who is who, it only
 * groups voices that sound alike, and the user supplies the names. A voice already named in an
 * earlier meeting is matched by [PeopleStore] before any clustering label reaches the screen.
 *
 * Greedy incremental clustering (each utterance joins the closest existing centroid, or opens a
 * new one) rather than the offline agglomerative algorithm sherpa-onnx's own diarizer uses: a
 * meeting is transcribed sequentially and this keeps the decision for utterance N independent of
 * what comes after it, which is what lets the whole pass stay one streaming loop over the audio.
 *
 * Pure functions only -- no Android, no native code -- so the grouping rules are unit-tested.
 */
object MeetingClustering {

    /**
     * Cosine similarity above which two embeddings are treated as the same voice.
     *
     * 0.55 rather than the ~0.7 a speaker-verification system would use: those thresholds are
     * tuned to reject impostors, while a meeting wants two halves of one person's voice (different
     * distance from the phone, different sentence) to land together. Over-splitting shows up as an
     * extra "Speaker 3" the user can rename; under-splitting silently attributes one person's
     * words to another, which is the worse failure, so the threshold errs towards splitting.
     */
    const val DEFAULT_SIMILARITY_THRESHOLD = 0.55f

    /** Two or three people was the ask; the cap stops a noisy room turning into a dozen speakers. */
    const val MAX_SPEAKERS = 6

    fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || a.size != b.size) return 0f
        var dot = 0f
        var na = 0f
        var nb = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        if (na <= 0f || nb <= 0f) return 0f
        val sim = dot / (sqrt(na) * sqrt(nb))
        return if (sim.isNaN()) 0f else sim.coerceIn(-1f, 1f)
    }

    /** Mean of the given vectors, or an empty array for no input. */
    fun centroid(vectors: List<FloatArray>): FloatArray {
        if (vectors.isEmpty()) return FloatArray(0)
        val dim = vectors.first().size
        val sum = FloatArray(dim)
        var n = 0
        for (v in vectors) {
            if (v.size != dim) continue
            for (i in 0 until dim) sum[i] += v[i]
            n++
        }
        if (n == 0) return FloatArray(0)
        for (i in 0 until dim) sum[i] /= n.toFloat()
        return sum
    }

    /**
     * Cluster label per input embedding, numbered by first appearance (0, 1, 2 ...).
     *
     * An empty embedding (a segment too short for the extractor to be ready) is labelled -1, which
     * callers resolve to "the previous speaker" -- silence or a cough in the middle of someone's
     * sentence should not invent a new voice.
     */
    fun cluster(
        embeddings: List<FloatArray>,
        threshold: Float = DEFAULT_SIMILARITY_THRESHOLD,
        maxSpeakers: Int = MAX_SPEAKERS,
    ): List<Int> {
        if (embeddings.isEmpty()) return emptyList()
        val members = ArrayList<MutableList<FloatArray>>()
        val raw = IntArray(embeddings.size) { -1 }
        for ((i, e) in embeddings.withIndex()) {
            if (e.isEmpty()) continue
            var best = -1
            var bestSim = -2f
            for (c in members.indices) {
                val sim = cosine(e, centroid(members[c]))
                if (sim > bestSim) { bestSim = sim; best = c }
            }
            when {
                best >= 0 && bestSim >= threshold -> { members[best].add(e); raw[i] = best }
                members.size < maxSpeakers -> { members.add(mutableListOf(e)); raw[i] = members.size - 1 }
                best >= 0 -> { members[best].add(e); raw[i] = best }
            }
        }
        // Renumber to first-appearance order, and give empty-embedding utterances the label of
        // whichever speaker was talking before them (or the first speaker, if one opens the meeting).
        val remap = HashMap<Int, Int>()
        val out = IntArray(embeddings.size) { -1 }
        for (i in raw.indices) {
            val r = raw[i]
            if (r < 0) continue
            val label = remap.getOrPut(r) { remap.size }
            out[i] = label
        }
        var last = out.firstOrNull { it >= 0 } ?: 0
        for (i in out.indices) {
            if (out[i] < 0) out[i] = last else last = out[i]
        }
        return out.toList()
    }

    /**
     * Joins consecutive segments from the same speaker into one turn, and drops turns that carry no
     * text (a cough, a door). Timings span the whole merged run, so the turn still points at where
     * in the recording it happened.
     */
    fun mergeTurns(segments: List<MeetingTurn>): List<MeetingTurn> {
        val out = ArrayList<MeetingTurn>()
        for (s in segments) {
            if (s.text.isBlank()) continue
            val last = out.lastOrNull()
            if (last != null && last.speaker == s.speaker) {
                out[out.size - 1] = last.copy(
                    endMs = s.endMs,
                    text = (last.text.trimEnd() + " " + s.text.trim()).trim(),
                )
            } else {
                out.add(s.copy(text = s.text.trim()))
            }
        }
        return out
    }
}
