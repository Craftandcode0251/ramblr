package com.craftandcode.voicenotes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Grouping rules for meeting voices. Pure Kotlin, so these run as plain JVM tests: the point is
 * that "who spoke" is decided by arithmetic that can be reasoned about, not by a model.
 */
class MeetingClusteringTest {

    private val a = floatArrayOf(1f, 0f, 0f, 0f)
    private val aClose = floatArrayOf(0.98f, 0.02f, 0f, 0f)
    private val b = floatArrayOf(0f, 1f, 0f, 0f)
    private val bClose = floatArrayOf(0.05f, 0.99f, 0f, 0f)

    @Test fun `cosine is 1 for the same direction and 0 for orthogonal vectors`() {
        assertEquals(1f, MeetingClustering.cosine(a, aClose), 0.001f)
        assertEquals(0f, MeetingClustering.cosine(a, b), 0.001f)
    }

    @Test fun `cosine ignores magnitude`() {
        assertEquals(1f, MeetingClustering.cosine(a, floatArrayOf(9f, 0f, 0f, 0f)), 0.001f)
    }

    @Test fun `cosine of mismatched or empty vectors is 0 rather than an exception`() {
        assertEquals(0f, MeetingClustering.cosine(a, floatArrayOf(1f)), 0f)
        assertEquals(0f, MeetingClustering.cosine(FloatArray(0), a), 0f)
    }

    @Test fun `two voices alternate and stay two voices`() {
        val labels = MeetingClustering.cluster(listOf(a, b, aClose, bClose, a, b))
        assertEquals(2, labels.distinct().size)
        assertEquals(labels[0], labels[2])
        assertEquals(labels[0], labels[4])
        assertEquals(labels[1], labels[3])
        assertEquals(labels[1], labels[5])
    }

    @Test fun `labels are numbered by first appearance`() {
        val labels = MeetingClustering.cluster(listOf(b, a, aClose))
        assertEquals(listOf(0, 1, 1), labels)
    }

    @Test fun `an utterance with no embedding inherits the previous speaker`() {
        val labels = MeetingClustering.cluster(listOf(a, FloatArray(0), b))
        assertEquals(listOf(0, 0, 1), labels)
    }

    @Test fun `a meeting that opens with no embedding takes the first speaker`() {
        val labels = MeetingClustering.cluster(listOf(FloatArray(0), a, b))
        assertEquals(0, labels[0])
        assertEquals(1, labels[2])
    }

    @Test fun `a noisy room is capped at the maximum speaker count`() {
        // Ten mutually orthogonal voices, so every one of them would otherwise be its own cluster.
        val voices = (0 until 10).map { i -> FloatArray(10) { j -> if (i == j) 1f else 0f } }
        val labels = MeetingClustering.cluster(voices, maxSpeakers = 3)
        assertTrue(labels.all { it in 0..2 })
        assertEquals(3, labels.distinct().size)
    }

    @Test fun `centroid of one vector is that vector`() {
        val c = MeetingClustering.centroid(listOf(a))
        assertEquals(1f, c[0], 0.001f)
        assertEquals(0f, c[1], 0.001f)
    }

    @Test fun `centroid averages equal-length vectors and skips the rest`() {
        val c = MeetingClustering.centroid(listOf(floatArrayOf(1f, 1f), floatArrayOf(3f, 1f), floatArrayOf(9f)))
        assertEquals(2f, c[0], 0.001f)
        assertEquals(1f, c[1], 0.001f)
    }

    @Test fun `consecutive turns from one speaker merge into one turn`() {
        val turns = listOf(
            MeetingTurn(0, 1000, 0, "hello"),
            MeetingTurn(1000, 2000, 0, "there"),
            MeetingTurn(2000, 3000, 1, "hi"),
        )
        val merged = MeetingClustering.mergeTurns(turns)
        assertEquals(2, merged.size)
        assertEquals("hello there", merged[0].text)
        assertEquals(0L, merged[0].startMs)
        assertEquals(2000L, merged[0].endMs)
        assertEquals(1, merged[1].speaker)
    }

    @Test fun `a turn with no words is dropped`() {
        val turns = listOf(
            MeetingTurn(0, 500, 0, "  "),
            MeetingTurn(500, 1000, 0, "real words"),
        )
        val merged = MeetingClustering.mergeTurns(turns)
        assertEquals(1, merged.size)
        assertEquals("real words", merged[0].text)
    }
}
