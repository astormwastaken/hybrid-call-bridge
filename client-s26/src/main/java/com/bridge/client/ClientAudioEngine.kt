package com.bridge.client

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Process
import android.telecom.CallAudioState
import android.util.Log
import androidx.core.content.ContextCompat
import com.bridge.shared.audio.AudioConfig
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs

class ClientAudioEngine(private val context: Context) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val running = AtomicBoolean(false)
    private val playbackQueue = LinkedBlockingQueue<ByteArray>(MAX_PLAYBACK_QUEUE_FRAMES)

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null
    private var previousAudioMode: Int? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var speakerphoneEnabled: Boolean = false
    @Volatile
    private var muted: Boolean = false

    @Synchronized
    @SuppressLint("MissingPermission")
    fun start(onAudioCaptured: (ByteArray) -> Unit) {
        if (running.get()) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "RECORD_AUDIO permission not granted; cannot start ClientAudioEngine")
            return
        }

        val minRecordBuf = AudioRecord.getMinBufferSize(
            AudioConfig.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(AudioConfig.FRAME_SIZE_BYTES * 4)

        val minTrackBuf = AudioTrack.getMinBufferSize(
            AudioConfig.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(AudioConfig.FRAME_SIZE_BYTES * 4)

        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            AudioConfig.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minRecordBuf,
        )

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

        if (record.state != AudioRecord.STATE_INITIALIZED || track.state != AudioTrack.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord or AudioTrack failed to initialize")
            runCatching { record.release() }
            runCatching { track.release() }
            return
        }

        val currentMode = audioManager.mode
        if (currentMode != AudioManager.MODE_IN_COMMUNICATION) {
            previousAudioMode = currentMode
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        } else {
            previousAudioMode = null
        }

        val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .build()
        val focusResult = audioManager.requestAudioFocus(focusRequest)
        audioFocusRequest = if (focusResult == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) focusRequest else null
        Log.d(TAG, "Audio focus request result=$focusResult (mode=$currentMode)")

        track.setVolume(AudioTrack.getMaxVolume())

        if (AcousticEchoCanceler.isAvailable()) {
            runCatching {
                AcousticEchoCanceler.create(record.audioSessionId)?.apply {
                    enabled = true
                }
            }.onSuccess { aec ->
                echoCanceler = aec
                Log.d(TAG, "AcousticEchoCanceler attached: enabled=${aec?.enabled}")
            }.onFailure {
                Log.w(TAG, "Failed to attach AcousticEchoCanceler", it)
            }
        }

        audioRecord = record
        audioTrack = track
        playbackQueue.clear()
        muted = false
        running.set(true)

        record.startRecording()
        track.play()

        captureThread = thread(start = true, name = "ClientAudioCapture") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buffer = ByteArray(AudioConfig.FRAME_SIZE_BYTES)
            var txFrames = 0L
            var txAvgAbsSum = 0L
            while (running.get()) {
                var offset = 0
                var readFailed = false
                while (offset < buffer.size && running.get()) {
                    val read = try {
                        record.read(buffer, offset, buffer.size - offset)
                    } catch (e: Exception) {
                        Log.d(TAG, "AudioRecord read stopped", e)
                        readFailed = true
                        break
                    }
                    if (read <= 0) {
                        readFailed = true
                        break
                    }
                    offset += read
                }
                if (readFailed) break
                if (offset == buffer.size && running.get()) {
                    val outFrame = if (muted) ByteArray(buffer.size) else buffer.copyOf()
                    txFrames++
                    txAvgAbsSum += computeMeanAbsPcm16(outFrame)
                    if (txFrames % STATS_LOG_INTERVAL_FRAMES == 0L) {
                        Log.d(TAG, "TX frames=$txFrames, avgAbs=${txAvgAbsSum / STATS_LOG_INTERVAL_FRAMES}")
                        txAvgAbsSum = 0L
                    }
                    onAudioCaptured(outFrame)
                }
            }
        }

        playbackThread = thread(start = true, name = "ClientAudioPlayback") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            var rxFrames = 0L
            var rxAvgAbsSum = 0L
            while (running.get()) {
                val frame = try {
                    playbackQueue.poll(50, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue
                if (running.get()) {
                    rxFrames++
                    rxAvgAbsSum += computeMeanAbsPcm16(frame)
                    if (rxFrames % STATS_LOG_INTERVAL_FRAMES == 0L) {
                        Log.d(TAG, "RX frames=$rxFrames, avgAbs=${rxAvgAbsSum / STATS_LOG_INTERVAL_FRAMES}")
                        rxAvgAbsSum = 0L
                    }
                    try {
                        track.write(frame, 0, frame.size)
                    } catch (e: Exception) {
                        Log.d(TAG, "AudioTrack write stopped", e)
                        break
                    }
                }
            }
        }
        Log.i(TAG, "ClientAudioEngine started")
    }

    fun playAudioFrame(pcm: ByteArray) {
        if (!running.get()) return
        if (!playbackQueue.offer(pcm)) {
            playbackQueue.poll()
            playbackQueue.offer(pcm)
        }
    }

    fun setMuted(isMuted: Boolean) {
        muted = isMuted
    }

    @Suppress("DEPRECATION")
    fun applyTelecomAudioRoute(route: Int, bluetoothAddress: String?) {
        val devices = audioManager.availableCommunicationDevices
        val targetDevice = when (route) {
            CallAudioState.ROUTE_SPEAKER ->
                devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }

            CallAudioState.ROUTE_BLUETOOTH -> {
                val btTypes = setOf(
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_HEARING_AID,
                )
                devices.firstOrNull {
                    it.type in btTypes &&
                        !bluetoothAddress.isNullOrBlank() &&
                        it.address.equals(bluetoothAddress, ignoreCase = true)
                } ?: devices.firstOrNull { it.type in btTypes }
            }

            CallAudioState.ROUTE_WIRED_HEADSET ->
                devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }

            CallAudioState.ROUTE_EARPIECE ->
                devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }

            else -> null
        }

        if (targetDevice != null) {
            val ok = runCatching { audioManager.setCommunicationDevice(targetDevice) }.getOrDefault(false)
            speakerphoneEnabled = (route == CallAudioState.ROUTE_SPEAKER) && ok
            Log.d(
                TAG,
                "applyTelecomAudioRoute(route=$route, bt=$bluetoothAddress) -> ${targetDevice.productName} (type=${targetDevice.type}) ok=$ok",
            )
        } else {
            Log.d(TAG, "applyTelecomAudioRoute(route=$route, bt=$bluetoothAddress): no matching communication device")
        }
    }

    fun setSpeakerphone(enabled: Boolean) {
        if (enabled) {
            val speakerDevice = audioManager.availableCommunicationDevices
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (speakerDevice != null) {
                val ok = audioManager.setCommunicationDevice(speakerDevice)
                speakerphoneEnabled = ok
                Log.d(TAG, "setCommunicationDevice(BUILTIN_SPEAKER) = $ok")
            } else {
                Log.w(TAG, "No TYPE_BUILTIN_SPEAKER found in availableCommunicationDevices")
            }
        } else {
            audioManager.clearCommunicationDevice()
            speakerphoneEnabled = false
            Log.d(TAG, "clearCommunicationDevice()")
        }
    }

    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) return
        captureThread?.interrupt()
        playbackThread?.interrupt()
        runCatching { captureThread?.join(300) }
        runCatching { playbackThread?.join(300) }
        captureThread = null
        playbackThread = null
        playbackQueue.clear()
        muted = false

        runCatching {
            echoCanceler?.release()
        }
        echoCanceler = null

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

        runCatching { audioManager.clearCommunicationDevice() }
        speakerphoneEnabled = false

        audioFocusRequest?.let { req ->
            runCatching { audioManager.abandonAudioFocusRequest(req) }
        }
        audioFocusRequest = null

        previousAudioMode?.let { mode ->
            runCatching { audioManager.mode = mode }
        }
        previousAudioMode = null

        Log.i(TAG, "ClientAudioEngine stopped and buffers released")
    }

    private fun computeMeanAbsPcm16(pcm: ByteArray): Int {
        val sampleCount = pcm.size / 2
        if (sampleCount == 0) return 0
        var sum = 0L
        var i = 0
        while (i + 1 < pcm.size) {
            val sample = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
            sum += abs(sample)
            i += 2
        }
        return (sum / sampleCount).toInt()
    }

    companion object {
        private const val TAG = "ClientAudioEngine"
        private const val MAX_PLAYBACK_QUEUE_FRAMES = 25
        private const val STATS_LOG_INTERVAL_FRAMES = 100L
    }
}
