package com.craftandcode.voicenotes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Transcript shaping and the no-model fallback. Pure Kotlin: no Context, no native model. */
class MeetingNotesTest {

    private fun meeting(turns: List<MeetingTurn>, speakers: List<MeetingSpeaker>, durationMs: Long = 60_000) =
        Meeting(
            id = "m",
            audioJobId = "j",
            createdAt = 0,
            durationMs = durationMs,
            status = MeetingStatus.READY,
            turns = turns,
            speakers = speakers,
        )

    @Test fun `clock reads minutes and seconds, and adds hours only when needed`() {
        assertEquals("0:00", MeetingNotes.clock(0))
        assertEquals("0:07", MeetingNotes.clock(7_400))
        assertEquals("12:05", MeetingNotes.clock(725_000))
        assertEquals("1:00:00", MeetingNotes.clock(3_600_000))
    }

    @Test fun `transcript labels every turn with its speaker and time`() {
        val m = meeting(
            turns = listOf(
                MeetingTurn(0, 1000, 0, "first"),
                MeetingTurn(65_000, 66_000, 1, "second"),
            ),
            speakers = listOf(MeetingSpeaker(0, "Pratik"), MeetingSpeaker(1, "Speaker 1")),
        )
        val text = MeetingNotes.transcript(m)
        assertTrue(text.contains("Pratik (0:00): first"))
        assertTrue(text.contains("Speaker 1 (1:05): second"))
    }

    @Test fun `chunks never split a turn and respect the character budget`() {
        val turns = (0 until 20).map { MeetingTurn(it * 1000L, it * 1000L + 500, it % 2, "line $it " + "x".repeat(40)) }
        val m = meeting(turns, listOf(MeetingSpeaker(0, "A"), MeetingSpeaker(1, "B")))
        val chunks = MeetingNotes.chunks(m, maxChars = 300, maxChunks = 10)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.length <= 300 })
        assertEquals(turns.size, chunks.sumOf { c -> c.lines().count { it.isNotBlank() } })
    }

    @Test fun `chunking stops at the maximum number of calls`() {
        val turns = (0 until 200).map { MeetingTurn(it * 1000L, it * 1000L + 500, 0, "line $it " + "y".repeat(60)) }
        val m = meeting(turns, listOf(MeetingSpeaker(0, "A")))
        assertEquals(MeetingNotes.MAX_CHUNKS, MeetingNotes.chunks(m, maxChars = 200, maxChunks = MeetingNotes.MAX_CHUNKS).size)
    }

    @Test fun `the fallback digest names the voices and their talk time`() {
        val m = meeting(
            turns = listOf(
                MeetingTurn(0, 30_000, 0, "a"),
                MeetingTurn(30_000, 40_000, 1, "b"),
            ),
            speakers = listOf(MeetingSpeaker(0, "Pratik"), MeetingSpeaker(1, "Rahul")),
            durationMs = 40_000,
        )
        val notes = MeetingNotes.deterministic(m)
        assertTrue(notes.contains("Pratik: 0:30"))
        assertTrue(notes.contains("Rahul: 0:10"))
        assertTrue(notes.contains("Transcript:"))
    }

    @Test fun `talk time adds up per speaker across turns`() {
        val m = meeting(
            turns = listOf(
                MeetingTurn(0, 1000, 0, "a"),
                MeetingTurn(1000, 5000, 1, "b"),
                MeetingTurn(5000, 7000, 0, "c"),
            ),
            speakers = listOf(MeetingSpeaker(0, "A"), MeetingSpeaker(1, "B")),
        )
        val talk = m.talkTimeMs()
        assertEquals(3000L, talk[0])
        assertEquals(4000L, talk[1])
    }

    @Test fun `an unnamed speaker falls back to its number`() {
        val m = meeting(listOf(MeetingTurn(0, 1000, 2, "x")), emptyList())
        assertEquals("Speaker 3", m.nameOf(2))
    }
}
