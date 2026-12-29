package com.craftandcode.voicenotes

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import java.io.File

/**
 * One meeting: the notes, who was in the room, and the transcript with each turn attributed.
 *
 * Naming a voice here is the whole "introduce them once" contract: saving a name writes that
 * voice's embedding to [PeopleStore], so the next meeting recognises it before the user is asked
 * anything.
 */
class MeetingDetailActivity : BaseSettingsActivity() {

    private lateinit var container: LinearLayout
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var meetingId: String
    private var startRequested = false

    private val store by lazy { MeetingStore.forFilesDir(filesDir) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        meetingId = intent.getStringExtra(EXTRA_MEETING_ID) ?: ""
        container = vertical(0, 0)
        setContentView(ScrollView(this).apply {
            setBackgroundColor(attrColor(android.R.attr.colorBackground))
            addView(container)
        })
        if (meetingId.isEmpty() || store.get(meetingId) == null) {
            toast(getString(R.string.meetings_missing))
            finish()
            return
        }
        render()
    }

    /** Polls only while the meeting is still being worked on, so a finished meeting's screen
     *  stops rebuilding itself under the reader. */
    private val tick = object : Runnable {
        override fun run() {
            val m = store.get(meetingId)
            if (m == null || m.status == MeetingStatus.READY || m.status == MeetingStatus.FAILED) return
            render()
            ui.postDelayed(this, 2_000)
        }
    }

    override fun onResume() {
        super.onResume()
        ui.post(tick)
    }

    override fun onPause() {
        ui.removeCallbacks(tick)
        super.onPause()
    }

    private fun render() {
        val meeting = store.get(meetingId) ?: run { finish(); return }
        container.removeAllViews()

        container.addView(TextView(this).apply {
            text = DateFormat.format("EEEE, MMM d, h:mm a", meeting.createdAt).toString()
            textSize = 26f
            setPadding(dp(24), dp(64), dp(24), dp(6))
        })
        container.addView(TextView(this).apply {
            text = getString(
                R.string.meetings_detail_subtitle,
                MeetingNotes.clock(meeting.durationMs),
                meeting.speakers.size,
                meeting.turns.size,
            )
            textSize = 14f
            setTextColor(attrColor(android.R.attr.textColorSecondary))
            setPadding(dp(24), 0, dp(24), dp(12))
        })

        when (meeting.status) {
            MeetingStatus.QUEUED -> {
                container.addView(explainer(getString(R.string.meetings_status_queued)))
                // The list screen normally starts this; opening the meeting directly (or coming
                // back to it) has to work too.
                if (!startRequested) {
                    startRequested = true
                    MeetingService.start(this, meetingId)
                }
                ui.removeCallbacks(tick)
                ui.postDelayed(tick, 2_000)
                return
            }
            MeetingStatus.PROCESSING -> {
                container.addView(explainer(getString(R.string.meetings_status_processing)))
                ui.removeCallbacks(tick)
                ui.postDelayed(tick, 2_000)
                return
            }
            MeetingStatus.FAILED -> {
                container.addView(explainer(meeting.failure ?: getString(R.string.meetings_status_failed)))
                container.addView(settingsRow(getString(R.string.meetings_detail_retry), "") {
                    store.update(meetingId) { it.copy(status = MeetingStatus.QUEUED, failure = null) }
                    MeetingService.start(this, meetingId)
                    render()
                })
                ui.removeCallbacks(tick)
                return
            }
            MeetingStatus.READY -> Unit
        }
        ui.removeCallbacks(tick)

        container.addView(sectionHeader(getString(R.string.meetings_detail_notes)))
        container.addView(TextView(this).apply {
            text = meeting.notes.ifBlank { getString(R.string.meetings_no_notes) }
            textSize = 15f
            setTextIsSelectable(true)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(24), dp(4), dp(24), dp(16))
        })

        container.addView(sectionHeader(getString(R.string.meetings_detail_speakers)))
        val talk = meeting.talkTimeMs()
        for (s in meeting.speakers) {
            container.addView(
                settingsRow(s.name, getString(R.string.meetings_speaker_talk, MeetingNotes.clock(talk[s.index] ?: 0L))) {
                    askName(meeting, s)
                }
            )
        }

        container.addView(sectionHeader(getString(R.string.meetings_detail_transcript)))
        for (t in meeting.turns) {
            container.addView(
                settingsRow(
                    getString(R.string.meetings_turn_title, meeting.nameOf(t.speaker), MeetingNotes.clock(t.startMs)),
                    t.text,
                )
            )
        }
    }

    /** "Who is this?" -- the only place a voice gets a name, and the moment it is remembered. */
    private fun askName(meeting: Meeting, speaker: MeetingSpeaker) {
        val input = EditText(this).apply {
            hint = getString(R.string.meetings_rename_hint)
            setText(if (speaker.name.startsWith("Speaker ")) "" else speaker.name)
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.meetings_rename_title))
            .setView(input)
            .setPositiveButton(getString(R.string.meetings_rename_save)) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                val embedding = speaker.embedding.toFloatArray()
                if (embedding.isNotEmpty()) {
                    runCatching { PeopleStore.forFilesDir(filesDir).remember(name, embedding) }
                }
                store.update(meetingId) { m ->
                    m.copy(speakers = m.speakers.map { if (it.index == speaker.index) it.copy(name = name) else it })
                }
                render()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    companion object {
        const val EXTRA_MEETING_ID = "com.craftandcode.voicenotes.extra.MEETING_DETAIL_ID"
    }
}
