package com.graden.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoCutTest {

    @Test
    fun detectSilenceMarksMiddlePause() {
        // 4 seconds at 10 samples/sec: loud 0..1s, silent 1..2.5s, loud 2.5..4s
        val rate = 10
        val samples = ByteArray(40) { i ->
            if (i in 10 until 25) 2 else 180.toByte()
        }
        val plan = AutoCut.detectSilence(
            samples = samples,
            samplesPerSec = rate,
            durationUs = 4_000_000L,
            thresholdDb = -20f,
            minPauseMs = 400,
            padMs = 0,
        )
        assertEquals(2, plan.cutsUs.size)
        assertEquals(1_000_000L, plan.cutsUs[0])
        assertEquals(2_500_000L, plan.cutsUs[1])
        assertEquals(listOf(false, true, false), plan.removed)
        assertEquals(2_500_000L, plan.keptDurationUs())
    }

    @Test
    fun moveAndToggleAndRemoveCutStayValid() {
        val initial = AutoCut.fromInterval(durationUs = 6_000_000L, intervalMs = 2_000L)
        assertEquals(listOf(2_000_000L, 4_000_000L), initial.cutsUs)

        // Move first cut right
        val moved = initial.moveCut(0, 2_500_000L)
        assertEquals(2_500_000L, moved.cutsUs[0])

        // Clamp against second cut
        val clamped = moved.moveCut(0, 5_000_000L)
        assertTrue(clamped.cutsUs[0] <= 4_000_000L - MIN_CLIP_US)

        // Toggle middle segment to cut
        val toggled = moved.toggleSegment(1)
        assertTrue(toggled.removed[1])

        // Remove first cut merges segments 0 (keep) and 1 (cut) -> keep
        val merged = toggled.removeCut(0)
        assertEquals(1, merged.cutsUs.size)
        assertFalse(merged.removed[0])
    }

    @Test
    fun addCutInsertsInOrderAndSplitsSegmentFlag() {
        val plan = AutoCutPlan(
            durationUs = 5_000_000L,
            cutsUs = listOf(2_000_000L),
            removed = listOf(false, true),
        )
        val added = plan.addCut(3_500_000L)
        assertEquals(listOf(2_000_000L, 3_500_000L), added.cutsUs)
        assertEquals(listOf(false, true, true), added.removed)
    }

    @Test
    fun fromBeatsRespectsStep() {
        val beats = listOf(500_000L, 1_000_000L, 1_500_000L, 2_000_000L, 2_500_000L)
        val plan = AutoCut.fromBeats(beats, durationUs = 3_000_000L, everyN = 2)
        assertEquals(listOf(500_000L, 1_500_000L, 2_500_000L), plan.cutsUs)
    }

    @Test
    fun applyToClipRippleDeletesAndPacks() {
        val clip = Clip(id = 1L, assetId = 1, startUs = 1_000_000L, inUs = 0L, outUs = 4_000_000L)
        val plan = AutoCutPlan(
            durationUs = 4_000_000L,
            cutsUs = listOf(1_000_000L, 2_500_000L),
            removed = listOf(false, true, false),
        )
        var nextId = 2L
        val out = plan.applyToClip(clip, rippleDelete = true) { c, local ->
            val cutSrc = c.inUs + local
            c.copy(outUs = cutSrc) to c.copy(id = nextId++, inUs = cutSrc, startUs = c.startUs + local)
        }
        assertEquals(2, out.size)
        assertEquals(1_000_000L, out[0].startUs)
        assertEquals(1_000_000L, out[0].durationUs)
        assertEquals(2_000_000L, out[1].startUs)
        assertEquals(1_500_000L, out[1].durationUs)
    }
}
