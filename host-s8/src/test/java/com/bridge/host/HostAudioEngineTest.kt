package com.bridge.host

import android.media.MediaRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class HostAudioEngineTest {

    @Test
    fun candidateSourcesWithRootPrefersVoiceCallThenSpeakerphoneFallbacks() {
        val sources = HostAudioEngine.candidateSources(useRootVoiceCallSource = true)
        assertEquals(
            listOf(
                MediaRecorder.AudioSource.VOICE_DOWNLINK,
                MediaRecorder.AudioSource.VOICE_CALL,
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.DEFAULT,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.CAMCORDER,
            ),
            sources,
        )
    }

    @Test
    fun candidateSourcesWithoutRootOmitsVoiceCallAndStartsWithMic() {
        val sources = HostAudioEngine.candidateSources(useRootVoiceCallSource = false)
        assertFalse(sources.contains(MediaRecorder.AudioSource.VOICE_CALL))
        assertEquals(
            listOf(
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.DEFAULT,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.CAMCORDER,
            ),
            sources,
        )
    }

    @Test
    fun candidateProfilesWithRootPrefersVoiceCall16kThenFallbackProfiles() {
        val profiles = HostAudioEngine.candidateProfiles(useRootVoiceCallSource = true)
        assertEquals(
            HostAudioEngine.CaptureProfile(MediaRecorder.AudioSource.VOICE_DOWNLINK, 16000),
            profiles.first(),
        )
        assertEquals(16, profiles.size)
        assertEquals(
            HostAudioEngine.CaptureProfile(MediaRecorder.AudioSource.VOICE_CALL, 16000),
            profiles[1],
        )
        assertEquals(
            HostAudioEngine.CaptureProfile(MediaRecorder.AudioSource.MIC, 48000),
            profiles[6],
        )
    }

    @Test
    fun candidateProfilesWithoutRootOmitsVoiceCallAndStartsWithMic48k() {
        val profiles = HostAudioEngine.candidateProfiles(useRootVoiceCallSource = false)
        assertFalse(profiles.any { it.audioSource == MediaRecorder.AudioSource.VOICE_CALL })
        assertEquals(
            listOf(
                HostAudioEngine.CaptureProfile(MediaRecorder.AudioSource.MIC, 48000),
                HostAudioEngine.CaptureProfile(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 48000),
                HostAudioEngine.CaptureProfile(MediaRecorder.AudioSource.MIC, 8000),
                HostAudioEngine.CaptureProfile(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 8000),
                HostAudioEngine.CaptureProfile(MediaRecorder.AudioSource.MIC, 16000),
                HostAudioEngine.CaptureProfile(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000),
                HostAudioEngine.CaptureProfile(MediaRecorder.AudioSource.DEFAULT, 48000),
                HostAudioEngine.CaptureProfile(MediaRecorder.AudioSource.DEFAULT, 16000),
                HostAudioEngine.CaptureProfile(MediaRecorder.AudioSource.VOICE_RECOGNITION, 48000),
                HostAudioEngine.CaptureProfile(MediaRecorder.AudioSource.CAMCORDER, 48000),
            ),
            profiles,
        )
    }

    @Test
    fun resampleTo16kDownsamples48kFrameTo640Bytes() {
        val input = ByteArray(1920)
        // First 3 samples: 300, 600, 900 -> avg = 600
        writeSampleLe(input, 0, 300)
        writeSampleLe(input, 2, 600)
        writeSampleLe(input, 4, 900)
        // Next 3 samples: -300, -600, -900 -> avg = -600
        writeSampleLe(input, 6, -300)
        writeSampleLe(input, 8, -600)
        writeSampleLe(input, 10, -900)

        val output = HostAudioEngine.resampleTo16k(input, input.size, 48000)
        assertEquals(640, output.size)
        assertEquals(600, readSampleLe(output, 0))
        assertEquals(-600, readSampleLe(output, 2))
    }

    @Test
    fun resampleTo16kUpsamples8kFrameTo640Bytes() {
        val input = ByteArray(320)
        // First two samples: 100, 300 -> emits 100, 200, 300, ...
        writeSampleLe(input, 0, 100)
        writeSampleLe(input, 2, 300)
        // Last sample: -400 -> emits -400, -400
        writeSampleLe(input, 318, -400)

        val output = HostAudioEngine.resampleTo16k(input, input.size, 8000)
        assertEquals(640, output.size)
        assertEquals(100, readSampleLe(output, 0))
        assertEquals(200, readSampleLe(output, 2))
        assertEquals(300, readSampleLe(output, 4))
        assertEquals(-400, readSampleLe(output, 636))
        assertEquals(-400, readSampleLe(output, 638))
    }

    @Test
    fun resampleTo16kPassesThrough16kFrame() {
        val input = ByteArray(640)
        writeSampleLe(input, 0, 1234)
        val output = HostAudioEngine.resampleTo16k(input, input.size, 16000)
        assertEquals(640, output.size)
        assertEquals(1234, readSampleLe(output, 0))
    }

    private fun writeSampleLe(bytes: ByteArray, offset: Int, sample: Int) {
        bytes[offset] = (sample and 0xFF).toByte()
        bytes[offset + 1] = ((sample ushr 8) and 0xFF).toByte()
    }

    private fun readSampleLe(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset + 1].toInt() shl 8) or (bytes[offset].toInt() and 0xFF)).toShort().toInt()
}
