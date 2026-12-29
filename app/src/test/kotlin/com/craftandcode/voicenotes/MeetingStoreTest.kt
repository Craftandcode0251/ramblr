package com.craftandcode.voicenotes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** Meeting and named-voice persistence: the part that has to survive the app being closed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MeetingStoreTest {

    private val filesDir: File get() = RuntimeEnvironment.getApplication().filesDir
    private val store by lazy { MeetingStore.forFilesDir(filesDir) }

    private fun meeting(id: String, createdAt: Long, status: MeetingStatus = MeetingStatus.READY) = Meeting(
        id = id,
        audioJobId = "job-$id",
        createdAt = createdAt,
        durationMs = 90_000,
        status = status,
        turns = listOf(MeetingTurn(0, 1000, 0, "hello")),
        speakers = listOf(MeetingSpeaker(0, "Pratik", listOf(1f, 0f, 0f))),
        notes = "notes",
    )

    @Test fun `a meeting round-trips through disk`() {
        store.save(meeting("a", 1))
        val back = store.get("a")!!
        assertEquals("notes", back.notes)
        assertEquals(MeetingStatus.READY, back.status)
        assertEquals(1, back.turns.size)
        assertEquals("hello", back.turns[0].text)
        assertEquals("Pratik", back.speakers[0].name)
        assertEquals(listOf(1f, 0f, 0f), back.speakers[0].embedding)
    }

    @Test fun `the list is newest first`() {
        store.save(meeting("old", 100))
        store.save(meeting("new", 200))
        assertEquals(listOf("new", "old"), store.list().map { it.id })
    }

    @Test fun `update rewrites only the fields it changes`() {
        store.save(meeting("u", 5, MeetingStatus.QUEUED))
        store.update("u") { it.copy(status = MeetingStatus.READY, notes = "done") }
        val back = store.get("u")!!
        assertEquals(MeetingStatus.READY, back.status)
        assertEquals("done", back.notes)
        assertEquals("job-u", back.audioJobId)
    }

    @Test fun `a corrupt meeting file is skipped instead of taking the list down`() {
        store.save(meeting("good", 10))
        File(File(filesDir, "meetings"), "broken.json").writeText("{not json")
        assertEquals(listOf("good"), store.list().map { it.id })
    }

    @Test fun `deleting removes it from the list`() {
        store.save(meeting("gone", 1))
        store.delete("gone")
        assertNull(store.get("gone"))
        assertTrue(store.list().isEmpty())
    }

    @Test fun `a voice named once is matched again`() {
        val people = PeopleStore.forFilesDir(filesDir)
        people.remember("Pratik", floatArrayOf(1f, 0f, 0f))
        assertEquals("Pratik", people.match(floatArrayOf(0.98f, 0.02f, 0f)))
    }

    @Test fun `a different voice is not matched`() {
        val people = PeopleStore.forFilesDir(filesDir)
        people.remember("Pratik", floatArrayOf(1f, 0f, 0f))
        assertNull(people.match(floatArrayOf(0f, 1f, 0f)))
    }

    @Test fun `renaming a known voice replaces its embedding rather than adding a second entry`() {
        val people = PeopleStore.forFilesDir(filesDir)
        people.remember("Pratik", floatArrayOf(1f, 0f, 0f))
        people.remember("pratik", floatArrayOf(0.9f, 0.1f, 0f))
        assertEquals(1, people.all().size)
    }

    @Test fun `forgetting a name drops it`() {
        val people = PeopleStore.forFilesDir(filesDir)
        people.remember("Pratik", floatArrayOf(1f, 0f, 0f))
        people.forget("Pratik")
        assertTrue(people.all().isEmpty())
        assertNull(people.match(floatArrayOf(1f, 0f, 0f)))
    }
}
