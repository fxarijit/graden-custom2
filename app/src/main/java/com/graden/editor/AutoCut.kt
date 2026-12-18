package com.graden.editor

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToLong

/** How automatic cut points are generated inside [AutoCut]. */
enum class AutoCutMode(val label: String) {
    SILENCE("Silence"),
    BEATS("Beats"),
    INTERVAL("Interval"),
}

/**
 * Editable result of auto-cut detection in clip-local microseconds (`0..durationUs`).
 *
 * [cutsUs] are strictly increasing internal split points (`MIN_CLIP_US <= t <= durationUs - MIN_CLIP_US`).
 * They divide `[0, durationUs]` into `cutsUs.size + 1` segments.
 * [removed] has length `cutsUs.size + 1`; `removed[i] == true` marks segment `i` to be cut/removed
 * when ripple-deleting.
 */
data class AutoCutPlan(
    val durationUs: Long,
    val cutsUs: List<Long>,
    val removed: List<Boolean>,
) {
    init {
        require(removed.size == cutsUs.size + 1) { "removed must match segment count" }
    }

    /** Segment boundaries `[startLocalUs, endLocalUs]` in order. */
    fun segments(): List<Pair<Long, Long>> {
        val out = ArrayList<Pair<Long, Long>>(cutsUs.size + 1)
        var start = 0L
        for (c in cutsUs) {
            out += start to c
            start = c
        }
        out += start to durationUs
        return out
    }

    /** Total kept duration when removed segments are dropped. */
    fun keptDurationUs(): Long {
        var total = 0L
        val segs = segments()
        for (i in segs.indices) if (!removed[i]) total += (segs[i].second - segs[i].first)
        return total
    }

    /** Total duration marked for removal. */
    fun removedDurationUs(): Long = (durationUs - keptDurationUs()).coerceAtLeast(0L)

    /** Toggle keep/remove for segment [index]. Ensures at least one segment remains kept. */
    fun toggleSegment(index: Int): AutoCutPlan {
        if (index !in removed.indices) return this
        val next = removed.toMutableList()
        if (!next[index] && next.count { !it } <= 1) return this
        next[index] = !next[index]
        return copy(removed = next)
    }

    /** Add a manual cut at [localUs] if it respects [minClipUs] on both sides. */
    fun addCut(localUs: Long, minClipUs: Long = MIN_CLIP_US): AutoCutPlan {
        val t = localUs.coerceIn(minClipUs, (durationUs - minClipUs).coerceAtLeast(minClipUs))
        if (durationUs < minClipUs * 2L) return this
        if (cutsUs.any { abs(it - t) < minClipUs }) return this
        val insertAt = cutsUs.indexOfFirst { it > t }.let { if (it < 0) cutsUs.size else it }
        val nextCuts = cutsUs.toMutableList().apply { add(insertAt, t) }
        val segRemoved = removed[insertAt]
        val nextRemoved = removed.toMutableList().apply { add(insertAt + 1, segRemoved) }
        return copy(cutsUs = nextCuts, removed = nextRemoved)
    }

    /** Move cut handle [index] to [targetLocalUs], clamped between neighboring cuts and clip bounds. */
    fun moveCut(index: Int, targetLocalUs: Long, minClipUs: Long = MIN_CLIP_US): AutoCutPlan {
        if (index !in cutsUs.indices) return this
        val lo = (if (index == 0) 0L else cutsUs[index - 1]) + minClipUs
        val hi = (if (index == cutsUs.lastIndex) durationUs else cutsUs[index + 1]) - minClipUs
        if (hi < lo) return this
        val clamped = targetLocalUs.coerceIn(lo, hi)
        if (clamped == cutsUs[index]) return this
        val nextCuts = cutsUs.toMutableList().apply { set(index, clamped) }
        return copy(cutsUs = nextCuts)
    }

    /** Remove cut handle [index], merging the two adjacent segments (keeping the segment if either was kept). */
    fun removeCut(index: Int): AutoCutPlan {
        if (index !in cutsUs.indices) return this
        val nextCuts = cutsUs.toMutableList().apply { removeAt(index) }
        val mergedRemoved = removed[index] && removed[index + 1]
        val nextRemoved = removed.toMutableList().apply {
            set(index, mergedRemoved)
            removeAt(index + 1)
        }
        return copy(cutsUs = nextCuts, removed = nextRemoved)
    }

    /** Keep every segment (useful before choosing Split only). */
    fun keepAll(): AutoCutPlan = copy(removed = List(cutsUs.size + 1) { false })

    /**
     * Split a [Clip] using [halves] according to this plan.
     *
     * When [rippleDelete] is true, segments with `removed[i] == true` are dropped and the kept
     * pieces are packed seamlessly starting at [clip.startUs]. Otherwise every piece stays in place.
     */
    fun applyToClip(
        clip: Clip,
        rippleDelete: Boolean,
        minClipUs: Long = MIN_CLIP_US,
        halves: (Clip, Long) -> Pair<Clip, Clip>,
    ): List<Clip> {
        val validCuts = cutsUs.filter { it >= minClipUs && it <= clip.durationUs - minClipUs }.sorted()
        if (validCuts.isEmpty()) return listOf(clip)

        val pieces = ArrayList<Clip>(validCuts.size + 1)
        var current = clip
        var prevLocal = 0L
        for (cut in validCuts) {
            val localInCurrent = cut - prevLocal
            if (localInCurrent >= minClipUs && current.durationUs - localInCurrent >= minClipUs) {
                val (left, right) = halves(current, localInCurrent)
                pieces += left
                current = right
                prevLocal = cut
            }
        }
        pieces += current

        if (!rippleDelete || pieces.size != removed.size) return pieces

        val kept = ArrayList<Clip>(pieces.size)
        var cursorUs = clip.startUs
        for (i in pieces.indices) {
            if (removed[i]) continue
            val p = pieces[i]
            kept += p.copy(startUs = cursorUs)
            cursorUs += p.durationUs
        }
        return if (kept.isEmpty()) listOf(clip) else kept
    }
}

/** Pure detection helpers for [AutoCutPlan]. */
object AutoCut {

    /**
     * Convert a dBFS threshold (e.g. `-32f`) into the `0..255` byte scale used by [WaveformCache].
     */
    fun dbToLevel(db: Float): Int {
        val amp = 10.0.pow(db.toDouble() / 20.0)
        return (amp * 255.0).roundToLong().toInt().coerceIn(1, 255)
    }

    /**
     * Detect pauses/silences from a clip's waveform samples ([samples], spaced at [samplesPerSec]).
     *
     * @param durationUs clip duration in microseconds.
     * @param thresholdDb amplitude threshold in dBFS (negative, e.g. -32f).
     * @param minPauseMs minimum quiet duration to mark as a pause.
     * @param padMs breathing room kept around loud parts on each side of a cut.
     */
    fun detectSilence(
        samples: ByteArray,
        samplesPerSec: Int,
        durationUs: Long,
        thresholdDb: Float = -32f,
        minPauseMs: Int = 450,
        padMs: Int = 80,
        minClipUs: Long = MIN_CLIP_US,
    ): AutoCutPlan {
        if (samples.isEmpty() || samplesPerSec <= 0 || durationUs < minClipUs * 2L) {
            return AutoCutPlan(durationUs, emptyList(), listOf(false))
        }
        val level = dbToLevel(thresholdDb)
        val minPauseSamples = ((minPauseMs.toLong() * samplesPerSec) / 1000L).toInt().coerceAtLeast(1)
        val padUs = padMs.coerceAtLeast(0).toLong() * 1000L

        val rawSilences = ArrayList<Pair<Long, Long>>()
        var runStart = -1
        for (i in samples.indices) {
            val v = samples[i].toInt() and 0xFF
            val silent = v <= level
            if (silent && runStart < 0) runStart = i
            else if (!silent && runStart >= 0) {
                if (i - runStart >= minPauseSamples) {
                    val sUs = runStart.toLong() * 1_000_000L / samplesPerSec + padUs
                    val eUs = i.toLong() * 1_000_000L / samplesPerSec - padUs
                    if (eUs - sUs >= minClipUs) rawSilences += sUs.coerceIn(0L, durationUs) to eUs.coerceIn(0L, durationUs)
                }
                runStart = -1
            }
        }
        if (runStart >= 0 && samples.size - runStart >= minPauseSamples) {
            val sUs = runStart.toLong() * 1_000_000L / samplesPerSec + padUs
            val eUs = durationUs
            if (eUs - sUs >= minClipUs) rawSilences += sUs.coerceIn(0L, durationUs) to eUs
        }

        // Convert silence ranges into cut points + removed flags, dropping tiny slivers.
        val cuts = ArrayList<Long>()
        val removed = ArrayList<Boolean>()
        var cursor = 0L
        for ((sRaw, eRaw) in rawSilences) {
            val s = sRaw.coerceAtLeast(cursor)
            val e = eRaw.coerceAtMost(durationUs)
            if (e - s < minClipUs) continue
            if (s - cursor >= minClipUs) {
                removed += false
                cuts += s
                cursor = s
            }
            if (e < durationUs && durationUs - e >= minClipUs && e - cursor >= minClipUs) {
                removed += true
                cuts += e
                cursor = e
            } else if (e >= durationUs - minClipUs && cuts.isNotEmpty()) {
                removed += true
                cursor = durationUs
                break
            }
        }
        if (removed.size < cuts.size + 1) {
            val tailIsSilent = rawSilences.lastOrNull()?.let { it.second >= durationUs - minClipUs && it.first <= cursor } == true
            removed += tailIsSilent
        }
        if (cuts.isEmpty()) return AutoCutPlan(durationUs, emptyList(), listOf(false))
        // Never mark every single segment as removed by default.
        val safeRemoved = if (removed.all { it }) List(removed.size) { false } else removed
        return AutoCutPlan(durationUs, cuts, safeRemoved)
    }

    /**
     * Slice a clip's [samples] array to match `[inUs, outUs]` source range, resampled onto the clip's
     * local timeline duration (accounting for constant speed).
     */
    fun sliceWaveSamples(
        fullSamples: ByteArray,
        fullSamplesPerSec: Int,
        inUs: Long,
        outUs: Long,
        clipDurationUs: Long,
    ): Pair<ByteArray, Int> {
        if (fullSamples.isEmpty() || fullSamplesPerSec <= 0 || outUs <= inUs || clipDurationUs <= 0L) {
            return ByteArray(0) to fullSamplesPerSec
        }
        val i0 = (inUs * fullSamplesPerSec / 1_000_000L).toInt().coerceIn(0, fullSamples.size - 1)
        val i1 = (outUs * fullSamplesPerSec / 1_000_000L).toInt().coerceIn(i0 + 1, fullSamples.size)
        val slice = fullSamples.copyOfRange(i0, i1)
        val effectiveRate = ((slice.size.toDouble() * 1_000_000.0) / clipDurationUs.toDouble()).roundToLong().toInt().coerceAtLeast(1)
        return slice to effectiveRate
    }

    /** Generate cuts aligned to project/clip beat timestamps (already converted to clip-local microseconds). */
    fun fromBeats(
        beatLocalsUs: List<Long>,
        durationUs: Long,
        everyN: Int = 1,
        minClipUs: Long = MIN_CLIP_US,
    ): AutoCutPlan {
        val step = everyN.coerceAtLeast(1)
        val sorted = beatLocalsUs.filter { it >= minClipUs && it <= durationUs - minClipUs }.sorted()
        val cuts = ArrayList<Long>()
        var last = 0L
        sorted.forEachIndexed { idx, t ->
            if (idx % step == 0 && t - last >= minClipUs && durationUs - t >= minClipUs) {
                cuts += t
                last = t
            }
        }
        return AutoCutPlan(durationUs, cuts, List(cuts.size + 1) { false })
    }

    /** Generate evenly spaced cuts every [intervalMs]. */
    fun fromInterval(
        durationUs: Long,
        intervalMs: Long,
        minClipUs: Long = MIN_CLIP_US,
    ): AutoCutPlan {
        val stepUs = (intervalMs * 1000L).coerceAtLeast(minClipUs)
        val cuts = ArrayList<Long>()
        var t = stepUs
        while (t <= durationUs - minClipUs) {
            cuts += t
            t += stepUs
        }
        return AutoCutPlan(durationUs, cuts, List(cuts.size + 1) { false })
    }
}
