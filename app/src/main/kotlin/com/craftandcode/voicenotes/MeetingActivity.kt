package com.craftandcode.voicenotes

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import java.util.UUID

/**
 * Meeting notes: record a room, get a transcript that says who spoke and a set of notes.
 *
 * Recording itself is [AudioRecorderService] (the same foreground recorder the "record now,
 * transcribe later" flow uses), so nothing new holds the microphone. What this screen adds is what
 * happens afterwards: the finished recording becomes a [Meeting] and [MeetingService] turns it
 * into a diarized transcript plus notes.
 *
 * The list refreshes by polling the on-disk meeting store once a second while visible, the same
 * cheap approach [AudioFilesActivity] uses, so a meeting that finishes while the screen is open
 * updates itself.
 */
class MeetingActivity : BaseSettingsActivity() {

    private lateinit var listContainer: LinearLayout
    private lateinit var recordSub: TextView
    private lateinit var modelSub: TextView
    private val ui = Handler(Looper.getMainLooper())

    /** True only for a recording this screen started, so a note recorded from Audio files is not
     *  silently turned into a meeting. */
    private var startedHere = false
    private var savedBeforeStart = 0
    private var pendingAfterPermission: (() -> Unit)? = null

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        val next = pendingAfterPermission
        pendingAfterPermission = null
        if (next == null) return@registerForActivityResult
        if (grants[Manifest.permission.RECORD_AUDIO] == false) toast(getString(R.string.meetings_mic_denied))
        else next()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AudioJobs.ensureRecovered(this)

        val root = vertical(0, 0)
        root.addView(TextView(this).apply {
            text = getString(R.string.meetings_title)
            textSize = 32f
            setPadding(dp(24), dp(64), dp(24), dp(24))
        })
        root.addView(TextView(this).apply {
            text = getString(R.string.meetings_intro)
            textSize = 14f
            setTextColor(attrColor(android.R.attr.textColorSecondary))
            setPadding(dp(24), 0, dp(24), dp(8))
        })

        val recordRow = settingsRow(getString(R.string.meetings_record), getString(R.string.meetings_record_sub)) { onRecordTapped() }
        recordSub = recordRow.findViewWithTag("subtitle")
        root.addView(recordRow)

        val modelRow = settingsRow(getString(R.string.meetings_model), "") { onModelTapped() }
        modelSub = modelRow.findViewWithTag("subtitle")
        root.addView(modelRow)

        root.addView(sectionHeader(getString(R.string.meetings_section)))
        listContainer = vertical(0, 0)
        root.addView(listContainer)

        setContentView(ScrollView(this).apply {
            setBackgroundColor(attrColor(android.R.attr.colorBackground))
            addView(root)
        })
        refresh()
    }

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 1_000)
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

    // ---- actions --------------------------------------------------------------------------------

    private fun hasPerm(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun onRecordTapped() {
        if (AudioRecorderService.state.recording) {
            startedHere = false
            AudioRecorderService.stop(this)
            refresh()
            return
        }
        val begin = {
            savedBeforeStart = AudioRecorderService.savedCount
            startedHere = true
            AudioRecorderService.start(this)
            refresh()
        }
        if (hasPerm(Manifest.permission.RECORD_AUDIO)) {
            begin()
        } else {
            pendingAfterPermission = begin
            askPermissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        }
    }

    private fun onModelTapped() {
        if (speakerModelReady()) {
            toast(getString(R.string.meetings_model_ready_toast))
            return
        }
        ModelDownloadWorker.enqueue(this, SPEAKER_EMBEDDING_MODEL)
        toast(getString(R.string.meetings_download_started))
        refresh()
    }

    private fun speakerModelReady(): Boolean =
        ModelDownloader.speakerModelFile(this, SPEAKER_EMBEDDING_MODEL) != null

    /** A recording that just finished becomes a meeting; the worker starts as soon as the voice
     *  model is on disk (it may still be downloading). */
    private fun onRecordingFinished() {
        startedHere = false
        val job = AudioJobs.store(this).all().lastOrNull { it.kind == JobKind.RECORDED }
        if (job == null) {
            toast(getString(R.string.meetings_not_saved))
            return
        }
        val meeting = Meeting(
            id = UUID.randomUUID().toString(),
            audioJobId = job.id,
            createdAt = System.currentTimeMillis(),
            durationMs = job.durationMs,
            status = MeetingStatus.QUEUED,
        )
        MeetingStore.forFilesDir(filesDir).save(meeting)
        if (!speakerModelReady()) {
            ModelDownloadWorker.enqueue(this, SPEAKER_EMBEDDING_MODEL)
            toast(getString(R.string.meetings_waiting_for_model))
        }
        maybeStartQueued()
        refresh()
    }

    /**
     * Starts the worker for the oldest queued meeting, but only when nothing else is being
     * processed: [MeetingService] runs one meeting at a time, so a second recording waits its
     * turn here and starts on a later tick once the first one is done.
     */
    private fun maybeStartQueued() {
        if (!speakerModelReady()) return
        val meetings = MeetingStore.forFilesDir(filesDir).list()
        if (meetings.any { it.status == MeetingStatus.PROCESSING }) return
        val queued = meetings.filter { it.status == MeetingStatus.QUEUED }.minByOrNull { it.createdAt } ?: return
        MeetingService.start(this, queued.id)
    }

    // ---- rendering ------------------------------------------------------------------------------

    private fun refresh() {
        val recording = AudioRecorderService.state.recording
        recordSub.text = if (recording) getString(R.string.meetings_record_stop) else getString(R.string.meetings_record_sub)
        modelSub.text = if (speakerModelReady()) getString(R.string.meetings_model_installed) else getString(R.string.meetings_model_missing)

        if (startedHere && !recording && AudioRecorderService.savedCount != savedBeforeStart) onRecordingFinished()

        val meetings = MeetingStore.forFilesDir(filesDir).list()
        listContainer.removeAllViews()
        if (meetings.isEmpty()) {
            listContainer.addView(explainer(getString(R.string.meetings_empty)))
            return
        }
        for (m in meetings) {
            listContainer.addView(settingsRow(titleFor(m), subtitleFor(m)) { openDetail(m.id) })
        }
        maybeStartQueued()
    }

    private fun titleFor(m: Meeting): String {
        val when_ = DateFormat.format("MMM d, h:mm a", m.createdAt).toString()
        val mins = (m.durationMs / 60_000L).coerceAtLeast(0L)
        return if (mins > 0) getString(R.string.meetings_row_title_args, when_, mins) else when_
    }

    private fun subtitleFor(m: Meeting): String = when (m.status) {
        MeetingStatus.QUEUED -> getString(R.string.meetings_status_queued)
        MeetingStatus.PROCESSING -> getString(R.string.meetings_status_processing)
        MeetingStatus.FAILED -> m.failure ?: getString(R.string.meetings_status_failed)
        MeetingStatus.READY -> {
            val voices = m.speakers.size
            val turns = m.turns.size
            getString(R.string.meetings_row_summary, voices, turns)
        }
    }

    private fun openDetail(id: String) {
        startActivity(
            Intent(this, MeetingDetailActivity::class.java)
                .putExtra(MeetingDetailActivity.EXTRA_MEETING_ID, id)
        )
    }

    companion object {
        fun open(context: Context) = context.startActivity(Intent(context, MeetingActivity::class.java))
    }
}
