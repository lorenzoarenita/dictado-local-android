package dev.dictadolocal.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioChunkingTest {

    @Test
    fun shortTail_isMergedInsteadOfCreatingTinyOrphanChunk() {
        val sr = 16_000
        val samples = FloatArray(29 * sr) { 0.2f }
        assertEquals(samples.size, findAudioChunkSplitIndex(samples, offset = 0))
    }

    @Test
    fun longAudio_splitsInsideQuietPauseWindow() {
        val sr = 16_000
        val samples = FloatArray(36 * sr) { 0.3f }
        val pauseStart = 24 * sr
        val pauseEnd = 24 * sr + 2048
        for (i in pauseStart until pauseEnd) {
            samples[i] = 0.0f
        }
        val split = findAudioChunkSplitIndex(samples, offset = 0)
        assertTrue("Expected split inside pause [$pauseStart, $pauseEnd], got $split", split in pauseStart..pauseEnd)
    }
}
