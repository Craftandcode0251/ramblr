package com.craftandcode.voicenotes

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File

/**
 * Turns a finished recording into a meeting: transcript with timestamps, voices grouped and named,
 * and notes.
 *
 * One sequential pass over the decoded PCM, reusing the dictation pipeline's own pieces:
 * [AudioFileDecoder] for the audio, [SherpaVadHandle] + [SpeechSegmenter] for utterance boundaries
 * (which is what keeps peak memory bounded on a long recording -- the same reason
 * [LocalTranscriber.transcribeSegmented] exists), [LocalTranscriber] for the words, and
 * [SpeakerEmbeddingExtractor] for one voice embedding per utterance.
 *
 * Blocking; runs on the meeting worker's thread. Nothing here is cloud: a meeting is transcribed
 * and grouped on the phone, and the audio never leaves it.
 */
class MeetingProcessor(private val context: Context) {

    /** Progress is coarse on purpose: the screen shows a stage name and a percentage, nothing
     *  derived from audio content. */
    fun process(meetingId: String, onProgress: (Int, String) -> Unit = { _, _ -> }): Meeting? {
        val store = MeetingStore.forFilesDir(context.filesDir)
        val meeting = store.get(meetingId) ?: return null
        store.save(meeting.copy(status = MeetingStatus.PROCESSING, failure = null))

        val pcm = File(AudioJobFiles.workDir(context.cacheDir), "$meetingId.pcm")
        var vad: SherpaVadHandle? = null
        var transcriber: LocalTranscriber? = null
        var extractor: SpeakerEmbeddingExtractor? = null
        return try {
            val source = AudioJobFiles.sourceFile(context.filesDir, meeting.audioJobId)
            if (!source.isFile) return fail(store, meeting, "The recording is gone.")

            onProgress(0, "Reading the audio")
            val decoded = try {
                AudioFileDecoder.decode(
                    source = source,
                    dest = pcm,
                    isCancelled = { false },
                    onProgress = { f -> onProgress((f * 15).toInt().coerceIn(0, 15), "Reading the audio") },
                )
            } catch (e: Exception) {
                Log.w(TAG, "Decode failed: ${e.javaClass.simpleName}")
                return fail(store, meeting, "This recording could not be read.")
            }

            val vadFile = ModelDownloader.vadModelFile(context, SILERO_VAD_MODEL)
                ?: return fail(store, meeting, "The silence-detection model is missing. Open Settings, Transcription, and install it.")
            val modelName = resolveModelName()
                ?: return fail(store, meeting, "No on-device transcription model is installed. Install one in Settings, Transcription, then try again.")
            val speakerModel = ModelDownloader.speakerModelFile(context, SPEAKER_EMBEDDING_MODEL)
                ?: return fail(store, meeting, "The voice model is not downloaded yet. It downloads from the Meetings screen; try again once it has finished.")

            val t = LocalTranscriber.create(context, modelName)
                ?: return fail(store, meeting, "The on-device model could not be loaded.")
            transcriber = t
            vad = SherpaVadHandle.create(vadFile)
                ?: return fail(store, meeting, "The silence-detection model could not be loaded.")
            extractor = try {
                SpeakerEmbeddingExtractor(
                    assetManager = null,
                    config = SpeakerEmbeddingExtractorConfig(model = speakerModel.absolutePath, numThreads = 2),
                )
            } catch (e: Exception) {
                Log.w(TAG, "Speaker model failed to load: ${e.javaClass.simpleName}")
                return fail(store, meeting, "The voice model could not be loaded.")
            }

            onProgress(15, "Listening for voices")
            val segmenter = SpeechSegmenter(vad, preRollSamples = SpeechSegmenter.PRE_ROLL_SAMPLES)
            val raw = ArrayList<MeetingTurn>()
            val embeddings = ArrayList<FloatArray>()
            val totalSamples = (decoded.pcmBytes / 2).coerceAtLeast(1L)

            val collect: (EmittedSegment) -> Unit = { seg ->
                val text = runCatching { t.transcribe(seg.samples, SAMPLE_RATE) }.getOrDefault("")
                val startMs = seg.preRollStart.toLong() * 1000L / SAMPLE_RATE
                val endMs = seg.vadEnd.toLong() * 1000L / SAMPLE_RATE
                raw.add(MeetingTurn(startMs = startMs, endMs = endMs, speaker = 0, text = text))
                embeddings.add(embed(extractor, seg.samples))
                val done = (seg.vadEnd.toLong() * 100 / totalSamples).toInt().coerceIn(15, 92)
                onProgress(done, "Transcribing and telling voices apart")
            }
            PcmFileBuffer.forEachChunk(pcm, CHUNK_SAMPLES) { chunk -> segmenter.acceptDetailed(chunk, collect) }
            segmenter.finishDetailed(collect)

            if (raw.isEmpty()) return fail(store, meeting, "No speech was found in this recording.")

            onProgress(94, "Naming the voices")
            val labels = MeetingClustering.cluster(embeddings)
            val speakers = nameSpeakers(meeting, labels, embeddings)
            val labelled = raw.mapIndexed { i, turn -> turn.copy(speaker = labels.getOrElse(i) { 0 }) }
            val turns = MeetingClustering.mergeTurns(labelled)

            val withTurns = meeting.copy(
                durationMs = if (decoded.durationMs > 0) decoded.durationMs else meeting.durationMs,
                turns = turns,
                speakers = speakers,
            )

            onProgress(96, "Writing the notes")
            val notes = MeetingNotes.generate(context, withTurns)
            val done = withTurns.copy(status = MeetingStatus.READY, notes = notes)
            store.save(done)
            onProgress(100, "Done")
            done
        } catch (e: Exception) {
            Log.w(TAG, "Meeting processing failed: ${e.javaClass.simpleName}")
            fail(store, meeting, "Processing stopped before it finished.")
        } finally {
            runCatching { transcriber?.release() }
            runCatching { vad?.close() }
            runCatching { extractor?.release() }
            pcm.delete()
        }
    }

    /**
     * One name per cluster: a voice this phone has already been introduced to keeps its name, the
     * rest become "Speaker 1", "Speaker 2" ... in the order they first spoke.
     */
    private fun nameSpeakers(meeting: Meeting, labels: List<Int>, embeddings: List<FloatArray>): List<MeetingSpeaker> {
        val people = PeopleStore.forFilesDir(context.filesDir)
        val count = (labels.maxOrNull() ?: -1) + 1
        if (count <= 0) return emptyList()
        val out = ArrayList<MeetingSpeaker>(count)
        var unknown = 0
        for (cluster in 0 until count) {
            val members = embeddings.filterIndexed { i, e -> labels.getOrNull(i) == cluster && e.isNotEmpty() }
            val centroid = MeetingClustering.centroid(members)
            val known = if (centroid.isEmpty()) null else people.match(centroid)
            if (known != null) {
                out.add(MeetingSpeaker(cluster, known, centroid.toList()))
            } else {
                unknown++
                out.add(MeetingSpeaker(cluster, "Speaker $unknown", centroid.toList()))
            }
        }
        return out
    }

    private fun embed(extractor: SpeakerEmbeddingExtractor, samples: FloatArray): FloatArray {
        val stream = extractor.createStream()
        return try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            if (extractor.isReady(stream)) extractor.compute(stream) else FloatArray(0)
        } catch (e: Exception) {
            FloatArray(0)
        } finally {
            runCatching { stream.release() }
        }
    }

    private fun resolveModelName(): String? {
        val prefs = context.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
        val pref = prefs.getString("model_name", "") ?: ""
        if (pref.isNotEmpty() && File(context.filesDir, "models/$pref").isDirectory) return pref
        return LocalTranscriber.availableModels(context).firstOrNull()
    }

    private fun fail(store: MeetingStore, meeting: Meeting, message: String): Meeting {
        val failed = meeting.copy(status = MeetingStatus.FAILED, failure = message)
        store.save(failed)
        return failed
    }

    companion object {
        private const val TAG = "MeetingProcessor"
        private const val SAMPLE_RATE = 16_000
        private const val CHUNK_SAMPLES = 16_000 * 5
    }
}
