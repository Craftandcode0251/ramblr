package com.craftandcode.voicenotes

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread

/**
 * Keeps the phone awake long enough to turn a recording into a meeting.
 *
 * Processing is minutes of decoding and native inference on a long recording, so it cannot ride on
 * an Activity that the user will leave. `dataSync` is the honest type for it: the work is local
 * file processing, not media playback, and the app already declares that permission for
 * [AudioTranscriptionService].
 *
 * Started only from a visible screen (the Meetings list or a meeting's detail), so the
 * background-start restriction never applies. Not exported.
 */
class MeetingService : Service() {

    @Volatile private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(EXTRA_MEETING_ID)
        if (id.isNullOrEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY // one meeting at a time; the caller re-queues
        running = true
        enterForeground()
        thread(name = "meeting-$id") {
            try {
                MeetingProcessor(applicationContext).process(id) { percent, stage ->
                    notifyProgress(percent, stage)
                }
            } catch (t: Throwable) {
                // MeetingProcessor already records its own failures on the meeting; this is only
                // so a bug there cannot take the process down silently.
                android.util.Log.w(TAG, "Meeting worker stopped: ${t.javaClass.simpleName}")
            } finally {
                running = false
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun enterForeground() {
        ensureChannel()
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(getString(R.string.meetings_working_title))
            .setContentText(getString(R.string.meetings_working_text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, true)
            .build()
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
            )
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Couldn't enter foreground: ${e.javaClass.simpleName}")
        }
    }

    private fun notifyProgress(percent: Int, stage: String) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(getString(R.string.meetings_working_title))
            .setContentText(stage)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent.coerceIn(0, 100), false)
            .build()
        runCatching { NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification) }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.meetings_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.meetings_channel_description)
                setShowBadge(false)
            }
        )
    }

    companion object {
        private const val TAG = "MeetingService"
        const val EXTRA_MEETING_ID = "com.craftandcode.voicenotes.extra.MEETING_ID"
        private const val CHANNEL_ID = "meetings"
        private const val NOTIFICATION_ID = 7311

        fun start(ctx: Context, meetingId: String) {
            runCatching {
                ContextCompat.startForegroundService(
                    ctx,
                    Intent(ctx, MeetingService::class.java).putExtra(EXTRA_MEETING_ID, meetingId),
                )
            }
        }
    }
}
