package com.bridge.host

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import com.bridge.shared.audio.AudioConfig
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class HostAudioEngine(
    private val context: Context,
) {
    data class CaptureProfile(
        val audioSource: Int,
        val sampleRate: Int,
    )

    private data class RecorderInitResult(
        val recorder: AudioRecord,
        val profile: CaptureProfile,
        val usedRootSource: Boolean,
        val profileIndex: Int,
    )

    private val audioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val running = AtomicBoolean(false)
    @Volatile
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var recordThread: Thread? = null
    private var playThread: Thread? = null
    private var speakerReassertThread: Thread? = null

    private val playbackQueue = ArrayBlockingQueue<ByteArray>(PLAYBACK_QUEUE_CAPACITY)
    private var previousSpeakerphoneState: Boolean = false
    private var speakerphoneEnabledByEngine: Boolean = false
    private var callForwardingEnabledByEngine: Boolean = false
    private var previousVoiceCallVolume: Int? = null

    @SuppressLint("MissingPermission")
    @Synchronized
    fun start(
        useRootVoiceCallSource: Boolean,
        onStatusChanged: (String) -> Unit = {},
        onCapturedFrame: (ByteArray) -> Unit,
    ) {
        if (running.get()) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "RECORD_AUDIO permission not granted; cannot start audio engine")
            onStatusChanged("Audio failed: RECORD_AUDIO permission missing")
            return
        }

        val hasCaptureAudioOutput = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAPTURE_AUDIO_OUTPUT,
        ) == PackageManager.PERMISSION_GRANTED
        val effectiveUseRoot = useRootVoiceCallSource || hasCaptureAudioOutput
        Log.i(
            TAG,
            "HostAudioEngine.start(useRootFlag=$useRootVoiceCallSource, hasCaptureAudioOutput=$hasCaptureAudioOutput)",
        )

        val profiles = candidateProfiles(effectiveUseRoot)
        val recorderResult = createAndStartAudioRecord(profiles, startIndex = 0)
        if (recorderResult == null) {
            Log.e(TAG, "All AudioRecord candidate profiles failed to initialize")
            onStatusChanged("Audio failed: Unable to initialize AudioRecord")
            return
        }

        val initialRecorder = recorderResult.recorder
        val initialProfile = recorderResult.profile
        val initialProfileIndex = recorderResult.profileIndex
        val usedRootSource = recorderResult.usedRootSource

        if (!usedRootSource) {
            previousSpeakerphoneState = audioManager?.isSpeakerphoneOn ?: false
            audioManager?.isSpeakerphoneOn = true
            speakerphoneEnabledByEngine = true
            callForwardingEnabledByEngine = false
            previousVoiceCallVolume = null
        } else {
            speakerphoneEnabledByEngine = false
            runCatching {
                audioManager?.isSpeakerphoneOn = false
                audioManager?.isMicrophoneMute = false
                previousVoiceCallVolume = audioManager?.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
                val minVol = audioManager?.getStreamMinVolume(AudioManager.STREAM_VOICE_CALL) ?: 0
                audioManager?.setStreamVolume(AudioManager.STREAM_VOICE_CALL, minVol, 0)
                audioManager?.setParameters("spectro=on")
                callForwardingEnabledByEngine = true
                Log.i(TAG, "Enabled Samsung spectro=on (AP Rx -> CP Tx) and minimized S8+ earpiece volume")
            }.onFailure {
                Log.w(TAG, "Failed to enable spectro=on", it)
            }
        }

        val minTrackBuf = AudioTrack.getMinBufferSize(
            AudioConfig.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(AudioConfig.FRAME_SIZE_BYTES * 4)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(AudioConfig.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(minTrackBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            Log.e(TAG, "AudioTrack failed to initialize")
            runCatching { initialRecorder.stop() }
            initialRecorder.release()
            track.release()
            restoreSpeakerphone()
            onStatusChanged("Audio failed: Unable to initialize AudioTrack")
            return
        }

        track.setVolume(AudioTrack.getMaxVolume())

        audioRecord = initialRecorder
        audioTrack = track
        playbackQueue.clear()
        running.set(true)

        track.play()

        speakerReassertThread = Thread({
            try {
                Thread.sleep(SPEAKERPHONE_REASSERT_DELAY_MS)
                if (running.get()) {
                    if (!usedRootSource) {
                        audioManager?.isSpeakerphoneOn = true
                    } else {
                        runCatching {
                            audioManager?.isSpeakerphoneOn = false
                            audioManager?.isMicrophoneMute = false
                            audioManager?.setParameters("spectro=on")
                            Log.i(TAG, "Re-asserted Samsung spectro=on")
                        }
                    }
                }
            } catch (_: InterruptedException) {
                // Stopped before re-assert delay elapsed.
            }
        }, "HostSpeakerReassert").apply {
            isDaemon = true
            start()
        }

        recordThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            var currentRecorder = initialRecorder
            var currentProfile = initialProfile
            var currentProfileIndex = initialProfileIndex
            var rawBuffer = ByteArray(frameSizeBytesForRate(currentProfile.sampleRate))
            var rawOffset = 0
            var framesReadForCurrentProfile = 0L
            var profileStartMs = System.currentTimeMillis()
            var txFrames = 0L
            var txAvgAbsSum = 0L
            while (running.get()) {
                var readException = false
                val read = try {
                    currentRecorder.read(
                        rawBuffer,
                        rawOffset,
                        rawBuffer.size - rawOffset,
                        AudioRecord.READ_NON_BLOCKING,
                    )
                } catch (e: Exception) {
                    if (running.get()) {
                        Log.w(
                            TAG,
                            "AudioRecord read exception (${sourceName(currentProfile.audioSource)}@${currentProfile.sampleRate}Hz): ${e.message}",
                        )
                    }
                    readException = true
                    -1
                }
                if (read > 0) {
                    rawOffset += read
                    if (rawOffset == rawBuffer.size) {
                        if (framesReadForCurrentProfile == 0L) {
                            Log.i(
                                TAG,
                                "First TX audio frame captured from ${sourceName(currentProfile.audioSource)}@${currentProfile.sampleRate}Hz",
                            )
                        }
                        framesReadForCurrentProfile++
                        val frame16k = resampleTo16k(rawBuffer, rawBuffer.size, currentProfile.sampleRate)
                        rawOffset = 0
                        onCapturedFrame(frame16k)
                        txFrames++
                        txAvgAbsSum += computeAvgAbsPcm16(frame16k, frame16k.size)
                        if (txFrames % STATS_LOG_INTERVAL_FRAMES == 0L) {
                            Log.d(TAG, "TX frames=$txFrames, avgAbs=${txAvgAbsSum / STATS_LOG_INTERVAL_FRAMES}")
                            txAvgAbsSum = 0L
                        }
                    }
                } else {
                    if (!running.get()) break
                    if (read == 0 && !readException) {
                        try {
                            Thread.sleep(5)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                    val stalled = framesReadForCurrentProfile == 0L &&
                        (System.currentTimeMillis() - profileStartMs > SOURCE_STALL_TIMEOUT_MS)
                    if (read < 0 || readException || stalled) {
                        Log.w(
                            TAG,
                            "Profile ${sourceName(currentProfile.audioSource)}@${currentProfile.sampleRate}Hz stalled/failed (read=$read, frames=$framesReadForCurrentProfile); trying next profile",
                        )
                        runCatching { currentRecorder.stop() }
                        runCatching { currentRecorder.release() }
                        if (audioRecord === currentRecorder) {
                            audioRecord = null
                        }

                        val nextResult = createAndStartAudioRecord(profiles, startIndex = currentProfileIndex + 1)
                        if (nextResult == null) {
                            Log.e(TAG, "All AudioRecord candidate profiles failed or stalled; stopping capture")
                            onStatusChanged("Audio failed: All audio sources failed or stalled")
                            break
                        }
                        if (!running.get()) {
                            runCatching { nextResult.recorder.stop() }
                            runCatching { nextResult.recorder.release() }
                            break
                        }

                        currentRecorder = nextResult.recorder
                        currentProfile = nextResult.profile
                        currentProfileIndex = nextResult.profileIndex
                        audioRecord = currentRecorder
                        rawBuffer = ByteArray(frameSizeBytesForRate(currentProfile.sampleRate))
                        rawOffset = 0
                        framesReadForCurrentProfile = 0L
                        profileStartMs = System.currentTimeMillis()

                        if (!nextResult.usedRootSource && !speakerphoneEnabledByEngine) {
                            previousSpeakerphoneState = audioManager?.isSpeakerphoneOn ?: false
                            audioManager?.isSpeakerphoneOn = true
                            speakerphoneEnabledByEngine = true
                        }
                        val fallbackStatus =
                            "Audio active: Speakerphone fallback (source=${sourceName(currentProfile.audioSource)}@${currentProfile.sampleRate}Hz)"
                        onStatusChanged(fallbackStatus)
                        Log.i(TAG, "Switched TX audio profile ($fallbackStatus)")
                    }
                }
            }
        }, "HostAudioRecord").apply { start() }

        playThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            var rxFrames = 0L
            var rxAvgAbsSum = 0L
            while (running.get()) {
                val frame = try {
                    playbackQueue.poll(50, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                }
                if (frame != null && running.get()) {
                    val written = try {
                        track.write(frame, 0, frame.size)
                    } catch (e: Exception) {
                        if (running.get()) {
                            Log.w(TAG, "AudioTrack write exception: ${e.message}")
                        }
                        break
                    }
                    if (written < 0) {
                        if (running.get()) {
                            Log.w(TAG, "AudioTrack write error: $written")
                        }
                        break
                    }
                    rxFrames++
                    rxAvgAbsSum += computeAvgAbsPcm16(frame, frame.size)
                    if (rxFrames % STATS_LOG_INTERVAL_FRAMES == 0L) {
                        Log.d(TAG, "RX frames=$rxFrames, avgAbs=${rxAvgAbsSum / STATS_LOG_INTERVAL_FRAMES}")
                        rxAvgAbsSum = 0L
                    }
                }
            }
        }, "HostAudioPlay").apply { start() }

        val status = if (usedRootSource) {
            "Audio active: Root VOICE_CALL"
        } else {
            "Audio active: Speakerphone fallback (source=${sourceName(initialProfile.audioSource)}@${initialProfile.sampleRate}Hz)"
        }
        onStatusChanged(status)
        Log.i(TAG, "HostAudioEngine started ($status)")
    }

    @SuppressLint("MissingPermission")
    private fun createAndStartAudioRecord(
        profiles: List<CaptureProfile>,
        startIndex: Int,
    ): RecorderInitResult? {
        for (index in startIndex until profiles.size) {
            val profile = profiles[index]
            val frameBytes = frameSizeBytesForRate(profile.sampleRate)
            val minRecordBuf = AudioRecord.getMinBufferSize(
                profile.sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(frameBytes * 4)

            Log.i(TAG, "Trying capture profile ${sourceName(profile.audioSource)}@${profile.sampleRate}Hz")
            var recorder: AudioRecord? = null
            try {
                recorder = AudioRecord(
                    profile.audioSource,
                    profile.sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minRecordBuf,
                )
                if (recorder.state == AudioRecord.STATE_INITIALIZED) {
                    recorder.startRecording()
                    val isRootCallSource = profile.audioSource == MediaRecorder.AudioSource.VOICE_CALL ||
                        profile.audioSource == MediaRecorder.AudioSource.VOICE_DOWNLINK
                    return RecorderInitResult(
                        recorder = recorder,
                        profile = profile,
                        usedRootSource = isRootCallSource,
                        profileIndex = index,
                    )
                }
                recorder.release()
            } catch (e: Exception) {
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
                if (profile.audioSource != MediaRecorder.AudioSource.VOICE_CALL) {
                    Log.w(
                        TAG,
                        "Capture profile ${sourceName(profile.audioSource)}@${profile.sampleRate}Hz failed: ${e.message}",
                    )
                }
            }

            if (profile.audioSource == MediaRecorder.AudioSource.VOICE_CALL) {
                Log.w(
                    TAG,
                    "VOICE_CALL unavailable (requires root/CAPTURE_AUDIO_OUTPUT); falling back to speakerphone mode",
                )
            } else {
                Log.w(
                    TAG,
                    "AudioRecord failed to initialize (profile=${sourceName(profile.audioSource)}@${profile.sampleRate}Hz)",
                )
            }
        }
        return null
    }

    fun enqueuePlaybackFrame(frame: ByteArray) {
        if (!running.get()) return
        if (!playbackQueue.offer(frame)) {
            playbackQueue.poll()
            playbackQueue.offer(frame)
        }
    }

    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) return

        speakerReassertThread?.interrupt()
        speakerReassertThread = null

        recordThread?.interrupt()
        playThread?.interrupt()
        runCatching { recordThread?.join(300) }
        runCatching { playThread?.join(300) }
        recordThread = null
        playThread = null

        playbackQueue.clear()

        runCatching {
            audioRecord?.stop()
            audioRecord?.release()
        }
        audioRecord = null

        runCatching {
            audioTrack?.stop()
            audioTrack?.release()
        }
        audioTrack = null

        restoreSpeakerphone()
        Log.i(TAG, "HostAudioEngine stopped")
    }

    private fun restoreSpeakerphone() {
        if (callForwardingEnabledByEngine) {
            runCatching { audioManager?.setParameters("spectro=off") }
            callForwardingEnabledByEngine = false
            Log.i(TAG, "Disabled Samsung spectro=off")
        }
        previousVoiceCallVolume?.let { vol ->
            runCatching { audioManager?.setStreamVolume(AudioManager.STREAM_VOICE_CALL, vol, 0) }
        }
        previousVoiceCallVolume = null
        if (speakerphoneEnabledByEngine) {
            audioManager?.isSpeakerphoneOn = previousSpeakerphoneState
            speakerphoneEnabledByEngine = false
        }
    }

    private fun computeAvgAbsPcm16(bytes: ByteArray, length: Int): Int {
        val sampleCount = length / 2
        if (sampleCount == 0) return 0
        var sum = 0L
        var i = 0
        while (i + 1 < length) {
            val sample = ((bytes[i + 1].toInt() shl 8) or (bytes[i].toInt() and 0xFF)).toShort().toInt()
            sum += abs(sample)
            i += 2
        }
        return (sum / sampleCount).toInt()
    }

    companion object {
        private const val TAG = "HostAudioEngine"
        private const val PLAYBACK_QUEUE_CAPACITY = 20
        private const val SPEAKERPHONE_REASSERT_DELAY_MS = 600L
        private const val STATS_LOG_INTERVAL_FRAMES = 100L
        private const val SOURCE_STALL_TIMEOUT_MS = 1200L

        private val UNROOTED_CANDIDATE_SOURCES = listOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.DEFAULT,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.CAMCORDER,
        )

        private val UNROOTED_CANDIDATE_PROFILES = listOf(
            CaptureProfile(MediaRecorder.AudioSource.MIC, 48000),
            CaptureProfile(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 48000),
            CaptureProfile(MediaRecorder.AudioSource.MIC, 8000),
            CaptureProfile(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 8000),
            CaptureProfile(MediaRecorder.AudioSource.MIC, 16000),
            CaptureProfile(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000),
            CaptureProfile(MediaRecorder.AudioSource.DEFAULT, 48000),
            CaptureProfile(MediaRecorder.AudioSource.DEFAULT, 16000),
            CaptureProfile(MediaRecorder.AudioSource.VOICE_RECOGNITION, 48000),
            CaptureProfile(MediaRecorder.AudioSource.CAMCORDER, 48000),
        )

        private val ROOT_CALL_PROFILES = listOf(
            CaptureProfile(MediaRecorder.AudioSource.VOICE_DOWNLINK, 16000),
            CaptureProfile(MediaRecorder.AudioSource.VOICE_CALL, 16000),
            CaptureProfile(MediaRecorder.AudioSource.VOICE_DOWNLINK, 48000),
            CaptureProfile(MediaRecorder.AudioSource.VOICE_CALL, 48000),
            CaptureProfile(MediaRecorder.AudioSource.VOICE_DOWNLINK, 8000),
            CaptureProfile(MediaRecorder.AudioSource.VOICE_CALL, 8000),
        )

        fun candidateSources(useRootVoiceCallSource: Boolean): List<Int> =
            if (useRootVoiceCallSource) {
                listOf(
                    MediaRecorder.AudioSource.VOICE_DOWNLINK,
                    MediaRecorder.AudioSource.VOICE_CALL,
                ) + UNROOTED_CANDIDATE_SOURCES
            } else {
                UNROOTED_CANDIDATE_SOURCES
            }

        fun candidateProfiles(useRootVoiceCallSource: Boolean): List<CaptureProfile> =
            if (useRootVoiceCallSource) {
                ROOT_CALL_PROFILES + UNROOTED_CANDIDATE_PROFILES
            } else {
                UNROOTED_CANDIDATE_PROFILES
            }

        fun frameSizeBytesForRate(sampleRate: Int): Int = (sampleRate / 50) * 2

        fun resampleTo16k(pcm: ByteArray, length: Int, sourceSampleRate: Int): ByteArray =
            when (sourceSampleRate) {
                16000 -> pcm.copyOf(length)
                48000 -> {
                    val totalSamples = length / 2
                    val outSamples = totalSamples / 3
                    val out = ByteArray(outSamples * 2)
                    for (i in 0 until outSamples) {
                        val base = i * 6
                        val s0 = readPcm16Le(pcm, base)
                        val s1 = readPcm16Le(pcm, base + 2)
                        val s2 = readPcm16Le(pcm, base + 4)
                        writePcm16Le(out, i * 2, (s0 + s1 + s2) / 3)
                    }
                    out
                }
                8000 -> {
                    val inSamples = length / 2
                    val out = ByteArray(inSamples * 4)
                    for (i in 0 until inSamples) {
                        val s0 = readPcm16Le(pcm, i * 2)
                        val s1 = if (i + 1 < inSamples) readPcm16Le(pcm, (i + 1) * 2) else s0
                        writePcm16Le(out, i * 4, s0)
                        writePcm16Le(out, i * 4 + 2, (s0 + s1) / 2)
                    }
                    out
                }
                else -> pcm.copyOf(length)
            }

        private fun readPcm16Le(bytes: ByteArray, offset: Int): Int =
            ((bytes[offset + 1].toInt() shl 8) or (bytes[offset].toInt() and 0xFF)).toShort().toInt()

        private fun writePcm16Le(bytes: ByteArray, offset: Int, sample: Int) {
            bytes[offset] = (sample and 0xFF).toByte()
            bytes[offset + 1] = ((sample ushr 8) and 0xFF).toByte()
        }

        private fun sourceName(source: Int): String = when (source) {
            MediaRecorder.AudioSource.VOICE_DOWNLINK -> "VOICE_DOWNLINK"
            MediaRecorder.AudioSource.VOICE_CALL -> "VOICE_CALL"
            MediaRecorder.AudioSource.MIC -> "MIC"
            MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
            MediaRecorder.AudioSource.DEFAULT -> "DEFAULT"
            MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
            MediaRecorder.AudioSource.CAMCORDER -> "CAMCORDER"
            else -> source.toString()
        }
    }
}
