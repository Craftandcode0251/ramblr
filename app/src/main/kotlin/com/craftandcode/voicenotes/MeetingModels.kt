package com.craftandcode.voicenotes

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * One stretch of speech in a meeting: what was said, when, and which voice said it.
 * [speaker] is an index into [Meeting.speakers]; times are milliseconds from the start of the
 * recording.
 */
data class MeetingTurn(
    val startMs: Long,
    val endMs: Long,
    val speaker: Int,
    val text: String,
)

/** A voice in a meeting. [index] is the turn's [MeetingTurn.speaker]; [name] is what the user
 *  called it ("Pratik", "Rahul") or the placeholder "Speaker 1" it starts as. */
data class MeetingSpeaker(
    val index: Int,
    val name: String,
    /** The voice's centroid, kept so renaming a speaker can remember that voice for next time.
     *  Empty when the extractor never produced a usable embedding for this cluster. */
    val embedding: List<Float> = emptyList(),
)

enum class MeetingStatus {
    /** Recorded and waiting for the worker. */
    QUEUED,
    PROCESSING,
    READY,
    FAILED,
}

/**
 * A processed meeting: the diarized transcript plus the notes generated from it. Stored one JSON
 * file per meeting so a meeting survives app restarts, the process being killed, and a failed
 * run being retried.
 */
data class Meeting(
    val id: String,
    val audioJobId: String,
    val createdAt: Long,
    val durationMs: Long,
    val status: MeetingStatus,
    val turns: List<MeetingTurn> = emptyList(),
    val speakers: List<MeetingSpeaker> = emptyList(),
    val notes: String = "",
    val failure: String? = null,
) {
    fun nameOf(speaker: Int): String =
        speakers.firstOrNull { it.index == speaker }?.name ?: "Speaker ${speaker + 1}"

    /** Total speech time per speaker, in the order they first spoke. */
    fun talkTimeMs(): Map<Int, Long> {
        val out = LinkedHashMap<Int, Long>()
        for (t in turns) out[t.speaker] = (out[t.speaker] ?: 0L) + (t.endMs - t.startMs)
        return out
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("audioJobId", audioJobId)
        put("createdAt", createdAt)
        put("durationMs", durationMs)
        put("status", status.name)
        put("notes", notes)
        if (failure != null) put("failure", failure)
        put("turns", JSONArray().apply {
            for (t in turns) put(JSONObject().apply {
                put("startMs", t.startMs)
                put("endMs", t.endMs)
                put("speaker", t.speaker)
                put("text", t.text)
            })
        })
        put("speakers", JSONArray().apply {
            for (s in speakers) put(JSONObject().apply {
                put("index", s.index)
                put("name", s.name)
                if (s.embedding.isNotEmpty()) put("embedding", JSONArray().apply { for (v in s.embedding) put(v.toDouble()) })
            })
        })
    }

    companion object {
        fun fromJson(o: JSONObject): Meeting = Meeting(
            id = o.optString("id"),
            audioJobId = o.optString("audioJobId"),
            createdAt = o.optLong("createdAt"),
            durationMs = o.optLong("durationMs"),
            status = runCatching { MeetingStatus.valueOf(o.optString("status")) }.getOrDefault(MeetingStatus.FAILED),
            turns = o.optJSONArray("turns")?.let { a ->
                (0 until a.length()).map { i ->
                    val t = a.getJSONObject(i)
                    MeetingTurn(
                        startMs = t.optLong("startMs"),
                        endMs = t.optLong("endMs"),
                        speaker = t.optInt("speaker"),
                        text = t.optString("text"),
                    )
                }
            } ?: emptyList(),
            speakers = o.optJSONArray("speakers")?.let { a ->
                (0 until a.length()).map { i ->
                    val s = a.getJSONObject(i)
                    MeetingSpeaker(
                        index = s.optInt("index"),
                        name = s.optString("name"),
                        embedding = s.optJSONArray("embedding")?.let { e ->
                            (0 until e.length()).map { e.optDouble(it, 0.0).toFloat() }
                        } ?: emptyList(),
                    )
                }
            } ?: emptyList(),
            notes = o.optString("notes"),
            failure = o.optString("failure").takeIf { it.isNotEmpty() },
        )
    }
}

/**
 * Meeting list on disk: one `<id>.json` per meeting under [dir]. Plain [File] I/O and [JSONObject]
 * only, so the round-trip and ordering rules are unit-testable without Android (the same pattern
 * as [AudioJobStore]).
 */
class MeetingStore(private val dir: File) {

    private fun fileFor(id: String) = File(dir, "$id.json")

    fun save(meeting: Meeting) {
        dir.mkdirs()
        val target = fileFor(meeting.id)
        val tmp = File(dir, "${meeting.id}.json.tmp")
        tmp.writeText(meeting.toJson().toString())
        if (!tmp.renameTo(target)) {
            target.writeText(tmp.readText())
            tmp.delete()
        }
    }

    fun get(id: String): Meeting? {
        val f = fileFor(id)
        if (!f.isFile) return null
        return runCatching { Meeting.fromJson(JSONObject(f.readText())) }.getOrNull()
    }

    /** Newest first. A corrupt file is skipped rather than taking the whole list down. */
    fun list(): List<Meeting> {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return emptyList()
        return files.mapNotNull { f ->
            runCatching { Meeting.fromJson(JSONObject(f.readText())) }.getOrNull()
        }.sortedByDescending { it.createdAt }
    }

    fun delete(id: String) {
        fileFor(id).delete()
    }

    fun update(id: String, transform: (Meeting) -> Meeting): Meeting? {
        val current = get(id) ?: return null
        val next = transform(current)
        save(next)
        return next
    }

    companion object {
        fun forFilesDir(filesDir: File) = MeetingStore(File(filesDir, "meetings"))
    }
}

/** A voice this phone has heard before, stored as its speaker embedding so a later meeting can
 *  recognise it without the user naming it again. */
data class KnownPerson(val name: String, val embedding: FloatArray) {
    // FloatArray needs explicit equals/hashCode; only the name is meaningful for set membership.
    override fun equals(other: Any?): Boolean = other is KnownPerson && other.name == name
    override fun hashCode(): Int = name.hashCode()
}

/**
 * Named voices, persisted as one JSON file. Matching is cosine similarity against the stored
 * embedding, thresholded the same way [MeetingClustering] groups unknown voices, so "name them
 * once and it sticks" is one comparison, not a model.
 */
class PeopleStore(private val file: File) {

    fun all(): List<KnownPerson> {
        if (!file.isFile) return emptyList()
        val root = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("people") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val name = o.optString("name").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val e = o.optJSONArray("embedding") ?: return@mapNotNull null
            KnownPerson(name, FloatArray(e.length()) { e.optDouble(it, 0.0).toFloat() })
        }
    }

    private fun write(people: List<KnownPerson>) {
        file.parentFile?.mkdirs()
        val arr = JSONArray()
        for (p in people) {
            arr.put(JSONObject().apply {
                put("name", p.name)
                put("embedding", JSONArray().apply { for (v in p.embedding) put(v.toDouble()) })
            })
        }
        val tmp = File(file.absolutePath + ".tmp")
        tmp.writeText(JSONObject().put("people", arr).toString())
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
        }
    }

    /** The stored name whose voice best matches [embedding], or null when nobody is close enough. */
    fun match(embedding: FloatArray, threshold: Float = MeetingClustering.DEFAULT_SIMILARITY_THRESHOLD): String? {
        if (embedding.isEmpty()) return null
        var best: String? = null
        var bestSim = -2f
        for (p in all()) {
            if (p.embedding.size != embedding.size) continue
            val sim = MeetingClustering.cosine(embedding, p.embedding)
            if (sim > bestSim) { bestSim = sim; best = p.name }
        }
        return best?.takeIf { bestSim >= threshold }
    }

    /** Records (or refreshes) a name's voice. An existing name keeps one embedding, replaced by
     *  the newer sample, so a renamed voice cannot drift into two entries. */
    fun remember(name: String, embedding: FloatArray) {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || embedding.isEmpty()) return
        val people = all().filterNot { it.name.equals(trimmed, ignoreCase = true) }
        write(people + KnownPerson(trimmed, embedding))
    }

    fun forget(name: String) = write(all().filterNot { it.name.equals(name, ignoreCase = true) })

    companion object {
        fun forFilesDir(filesDir: File) = PeopleStore(File(filesDir, "people.json"))
    }
}
