package com.graden.editor.ui

import android.net.Uri
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.graden.editor.AutoCut
import com.graden.editor.AutoCutMode
import com.graden.editor.AutoCutPlan
import com.graden.editor.EditorViewModel
import com.graden.editor.MIN_CLIP_US
import com.graden.editor.WaveformCache
import com.graden.editor.timecode
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private val CutRed = Color(0xFFE5484D)
private val CutRedSoft = Color(0x3DE5484D)
private val KeepWave = Color(0xFF68B6FF)
private val CutWave = Color(0x66FF7B74)

/**
 * Full-screen Auto Cut tool with an interactive, manually adjustable waveform timeline.
 *
 * Users can auto-detect cuts by Silence, Beats, or Fixed Interval, then drag any cut handle,
 * tap segments to toggle Keep vs Cut, add/remove cuts at the playhead, preview playback
 * (skipping removed segments), and apply everything as a single undoable timeline edit.
 */
@Composable
fun AutoCutPage(vm: EditorViewModel) {
    val clipId = vm.autoCutClipId ?: return
    val located = remember(clipId, vm.tracks) { vm.locate(clipId) } ?: return
    val clip = located.clip
    val asset = vm.assets[clip.assetId] ?: return
    val durationUs = clip.durationUs.coerceAtLeast(MIN_CLIP_US)
    val context = LocalContext.current

    // Ensure waveform is requested and redraws when ready.
    val waveVersion = vm.waves.version
    LaunchedEffect(asset.uri) { vm.waves.request(asset) }

    val slicedWave = remember(asset.uri, clip.inUs, clip.outUs, durationUs, waveVersion) {
        val full = vm.waves.get(asset)
        if (full != null && full.isNotEmpty()) {
            AutoCut.sliceWaveSamples(full, WaveformCache.PEAKS_PER_SEC, clip.inUs, clip.outUs, durationUs)
        } else {
            ByteArray(0) to WaveformCache.PEAKS_PER_SEC
        }
    }

    val hasAudio = asset.hasAudio && slicedWave.first.isNotEmpty()
    val clipBeatLocals = remember(clipId, vm.beats) {
        (vm.beats[clipId] ?: emptyList())
            .map { clip.localOfSrc(it.srcUs) }
            .filter { it >= MIN_CLIP_US && it <= durationUs - MIN_CLIP_US }
            .sorted()
    }

    var mode by remember(clipId) { mutableStateOf(if (asset.hasAudio) AutoCutMode.SILENCE else AutoCutMode.INTERVAL) }
    var thresholdDb by remember(clipId) { mutableFloatStateOf(-32f) }
    var minPauseMs by remember(clipId) { mutableIntStateOf(450) }
    var padMs by remember(clipId) { mutableIntStateOf(80) }
    var beatStep by remember(clipId) { mutableIntStateOf(1) }
    var intervalMs by remember(clipId) { mutableIntStateOf(2000) }
    var rippleDelete by remember(clipId) { mutableStateOf(true) }
    var skipRemovedInPreview by remember(clipId) { mutableStateOf(true) }
    var zoom by remember(clipId) { mutableFloatStateOf(1f) }
    var playheadLocalUs by remember(clipId) { mutableLongStateOf(0L) }
    var selectedCutIdx by remember(clipId) { mutableStateOf<Int?>(null) }

    fun recomputePlan(): AutoCutPlan = when (mode) {
        AutoCutMode.SILENCE -> AutoCut.detectSilence(
            samples = slicedWave.first,
            samplesPerSec = slicedWave.second,
            durationUs = durationUs,
            thresholdDb = thresholdDb,
            minPauseMs = minPauseMs,
            padMs = padMs,
        )
        AutoCutMode.BEATS -> AutoCut.fromBeats(clipBeatLocals, durationUs, everyN = beatStep)
        AutoCutMode.INTERVAL -> AutoCut.fromInterval(durationUs, intervalMs.toLong())
    }

    var plan by remember(clipId) { mutableStateOf(recomputePlan()) }
    var autoDirty by remember(clipId) { mutableStateOf(false) }

    // Run detection automatically when parameters change (unless user dragged cuts manually).
    LaunchedEffect(mode, thresholdDb, minPauseMs, padMs, beatStep, intervalMs, hasAudio) {
        if (!autoDirty) {
            plan = recomputePlan()
            selectedCutIdx = null
        }
    }

    // Preview player scoped to this clip's source range.
    var isPlaying by remember(clipId) { mutableStateOf(false) }
    val player = remember(asset.uri) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.parse(asset.uri)))
            prepare()
            seekTo((clip.inUs / 1000L).coerceAtLeast(0L))
            repeatMode = Player.REPEAT_MODE_OFF
        }
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    fun seekPreview(localUs: Long) {
        val clamped = localUs.coerceIn(0L, durationUs)
        playheadLocalUs = clamped
        val srcMs = (clip.srcAt(clamped) / 1000L).coerceAtLeast(0L)
        player.seekTo(srcMs)
    }

    // Keep playhead synced and optionally skip removed segments while playing.
    LaunchedEffect(player, isPlaying, plan, skipRemovedInPreview, rippleDelete) {
        while (isPlaying) {
            val srcUs = player.currentPosition * 1000L
            val localUs = clip.localOfSrc(srcUs).coerceIn(0L, durationUs)
            if (localUs >= durationUs - 15_000L) {
                player.pause()
                seekPreview(0L)
                break
            }
            if (skipRemovedInPreview && rippleDelete) {
                val segs = plan.segments()
                val idx = segs.indexOfFirst { localUs >= it.first && localUs < it.second }
                if (idx >= 0 && plan.removed.getOrNull(idx) == true) {
                    val nextKept = ((idx + 1) until segs.size).firstOrNull { !plan.removed[it] }
                    if (nextKept != null) {
                        seekPreview(segs[nextKept].first)
                        continue
                    } else {
                        player.pause()
                        seekPreview(0L)
                        break
                    }
                }
            }
            playheadLocalUs = localUs
            delay(33L)
        }
    }

    val keptUs = if (rippleDelete) plan.keptDurationUs() else durationUs
    val removedCount = if (rippleDelete) plan.removed.count { it } else 0

    Column(
        Modifier
            .fillMaxSize()
            .background(Kit.Bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // Top Bar
        Row(
            Modifier
                .fillMaxWidth()
                .height(54.dp)
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .clickable {
                        player.pause()
                        vm.closeAutoCut()
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Lucide.X, "Close", tint = Kit.Text, modifier = Modifier.size(20.dp))
            }
            Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                Text("Auto cut", color = Kit.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                Text(
                    "${plan.cutsUs.size} cuts · ${timecode(durationUs)} → ${timecode(keptUs)}" +
                        if (removedCount > 0) " (-$removedCount)" else "",
                    color = Kit.Dim,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                Modifier
                    .clip(RoundedCornerShape(18.dp))
                    .background(Kit.Primary)
                    .clickable(enabled = plan.cutsUs.isNotEmpty()) {
                        player.pause()
                        vm.applyAutoCut(clipId, plan, rippleDelete)
                    }
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "Apply",
                    color = if (plan.cutsUs.isNotEmpty()) Kit.Ink else Kit.Ink.copy(alpha = 0.4f),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        // Video / Audio Preview Area
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 14.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            if (asset.isAudio) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Lucide.AudioLines, null, tint = Kit.Accent, modifier = Modifier.size(40.dp))
                    Text(asset.name, color = Kit.Text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            } else {
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            this.player = player
                            useController = false
                            layoutParams = FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // Status pill if playhead is currently inside a cut segment
            val curSegIdx = plan.segments().indexOfFirst { playheadLocalUs >= it.first && playheadLocalUs <= it.second }
            if (rippleDelete && curSegIdx >= 0 && plan.removed.getOrNull(curSegIdx) == true) {
                Box(
                    Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 10.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(CutRed)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text("WILL BE CUT", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                }
            }

            // Play / Pause pill bottom center
            Row(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 10.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color.Black.copy(alpha = 0.65f))
                    .border(1.dp, Kit.Hair, RoundedCornerShape(20.dp))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(Kit.Accent)
                        .clickable {
                            if (isPlaying) player.pause() else {
                                if (playheadLocalUs >= durationUs - 50_000L) seekPreview(0L)
                                player.play()
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(if (isPlaying) Lucide.Pause else Lucide.Play, "Play", tint = Kit.Ink, modifier = Modifier.size(14.dp))
                }
                Text(
                    "${timecode(playheadLocalUs)} / ${timecode(durationUs)}",
                    color = Color.White,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        // Interactive Manually Adjustable Timeline
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 6.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Kit.Group)
                .border(1.dp, Kit.Hair, RoundedCornerShape(14.dp))
                .padding(vertical = 8.dp),
        ) {
            // Toolbar: add cut, remove selected cut, zoom
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MiniActionChip(Lucide.Scissors, "Add cut") {
                    autoDirty = true
                    plan = plan.addCut(playheadLocalUs)
                    selectedCutIdx = plan.cutsUs.indexOfFirst { abs(it - playheadLocalUs) < 5_000L }.takeIf { it >= 0 }
                }
                MiniActionChip(
                    Lucide.Trash,
                    "Remove",
                    enabled = selectedCutIdx != null,
                    tint = CutRed,
                ) {
                    selectedCutIdx?.let { idx ->
                        autoDirty = true
                        plan = plan.removeCut(idx)
                        selectedCutIdx = null
                    }
                }
                Spacer(Modifier.weight(1f))
                Text("${zoom.roundToInt()}×", color = Kit.Dim, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                MiniActionChip(Lucide.Minus, "", enabled = zoom > 1f) { zoom = (zoom - 1f).coerceAtLeast(1f) }
                MiniActionChip(Lucide.Plus, "", enabled = zoom < 6f) { zoom = (zoom + 1f).coerceAtMost(6f) }
            }

            Spacer(Modifier.height(6.dp))

            val scroll = rememberScrollState()
            BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
                val baseWidthDp = maxWidth
                val totalWidthDp = baseWidthDp * zoom
                val density = LocalDensity.current
                val totalWidthPx = with(density) { totalWidthDp.toPx() }.coerceAtLeast(1f)
                val trackHeight = 96.dp
                val trackHeightPx = with(density) { trackHeight.toPx() }
                val handleHitW = 24.dp

                Box(Modifier.fillMaxWidth().horizontalScroll(scroll)) {
                    Box(
                        Modifier
                            .width(totalWidthDp)
                            .height(trackHeight + 22.dp),
                    ) {
                        // Waveform + segments + threshold canvas
                        Canvas(
                            Modifier
                                .fillMaxWidth()
                                .height(trackHeight)
                                .align(Alignment.BottomStart)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFF101116))
                                .pointerInput(plan, durationUs, totalWidthPx) {
                                    detectTapGestures { pos ->
                                        val tappedUs = ((pos.x / totalWidthPx) * durationUs).roundToLong().coerceIn(0L, durationUs)
                                        seekPreview(tappedUs)
                                        // Tap in bottom 65% toggles keep/cut for that segment; top 35% only scrubs playhead.
                                        if (pos.y > trackHeightPx * 0.35f) {
                                            val segIdx = plan.segments().indexOfFirst { tappedUs >= it.first && tappedUs <= it.second }
                                            if (segIdx >= 0) {
                                                autoDirty = true
                                                plan = plan.toggleSegment(segIdx)
                                            }
                                        }
                                    }
                                },
                        ) {
                            val w = size.width
                            val h = size.height
                            val midY = h / 2f
                            val segs = plan.segments()

                            // Segment tint bands
                            for (i in segs.indices) {
                                val x0 = (segs[i].first.toFloat() / durationUs) * w
                                val x1 = (segs[i].second.toFloat() / durationUs) * w
                                val isCut = plan.removed.getOrNull(i) == true
                                if (isCut) {
                                    drawRect(CutRedSoft, Offset(x0, 0f), Size((x1 - x0).coerceAtLeast(1f), h))
                                } else {
                                    drawRect(Color(0x164CD787), Offset(x0, 0f), Size((x1 - x0).coerceAtLeast(1f), h))
                                }
                            }

                            // Waveform bars
                            val wave = slicedWave.first
                            if (wave.isNotEmpty()) {
                                val bars = minOf(w.toInt().coerceAtLeast(1), 400)
                                val barW = w / bars
                                for (b in 0 until bars) {
                                    val wi = (b * wave.size / bars).coerceIn(0, wave.lastIndex)
                                    val amp = (wave[wi].toInt() and 0xFF) / 255f
                                    val bh = (amp * h * 0.84f).coerceAtLeast(2f)
                                    val tUs = ((b.toFloat() / bars) * durationUs).roundToLong()
                                    val segIdx = segs.indexOfFirst { tUs >= it.first && tUs <= it.second }
                                    val isCut = segIdx >= 0 && plan.removed.getOrNull(segIdx) == true
                                    drawRoundRect(
                                        color = if (isCut) CutWave else KeepWave,
                                        topLeft = Offset(b * barW, midY - bh / 2f),
                                        size = Size((barW * 0.68f).coerceAtLeast(1.5f), bh),
                                        cornerRadius = CornerRadius(2f, 2f),
                                    )
                                }
                            }

                            // Threshold guide lines in Silence mode
                            if (mode == AutoCutMode.SILENCE && hasAudio) {
                                val thrFrac = AutoCut.dbToLevel(thresholdDb) / 255f
                                val dy = thrFrac * h * 0.42f
                                val dash = PathEffect.dashPathEffect(floatArrayOf(8f, 6f))
                                drawLine(Kit.Accent.copy(alpha = 0.8f), Offset(0f, midY - dy), Offset(w, midY - dy), 1.5f, pathEffect = dash)
                                drawLine(Kit.Accent.copy(alpha = 0.8f), Offset(0f, midY + dy), Offset(w, midY + dy), 1.5f, pathEffect = dash)
                            }

                            // Playhead line
                            val px = (playheadLocalUs.toFloat() / durationUs) * w
                            drawLine(Color.White, Offset(px, 0f), Offset(px, h), 2.5f)
                        }

                        // Draggable Cut Handles
                        plan.cutsUs.forEachIndexed { idx, cutUs ->
                            val xPx = (cutUs.toFloat() / durationUs) * totalWidthPx
                            val isSelected = selectedCutIdx == idx
                            val hitPx = with(density) { handleHitW.toPx() }
                            Box(
                                Modifier
                                    .offset { IntOffset((xPx - hitPx / 2f).roundToInt(), 0) }
                                    .width(handleHitW)
                                    .fillMaxHeight()
                                    .pointerInput(idx, durationUs, totalWidthPx) {
                                        detectTapGestures {
                                            selectedCutIdx = if (selectedCutIdx == idx) null else idx
                                            seekPreview(cutUs)
                                        }
                                    }
                                    .pointerInput(idx, durationUs, totalWidthPx) {
                                        detectDragGestures(
                                            onDragStart = { selectedCutIdx = idx },
                                            onDrag = { change, drag ->
                                                change.consume()
                                                autoDirty = true
                                                val deltaUs = (drag.x / totalWidthPx * durationUs).roundToLong()
                                                val currentCut = plan.cutsUs.getOrNull(idx) ?: return@detectDragGestures
                                                plan = plan.moveCut(idx, currentCut + deltaUs)
                                                plan.cutsUs.getOrNull(idx)?.let(::seekPreview)
                                            },
                                        )
                                    },
                                contentAlignment = Alignment.TopCenter,
                            ) {
                                // Grab pill on top
                                Box(
                                    Modifier
                                        .size(width = 12.dp, height = 18.dp)
                                        .clip(RoundedCornerShape(5.dp))
                                        .background(if (isSelected) Color.White else Kit.Accent)
                                        .border(1.dp, Kit.Ink, RoundedCornerShape(5.dp)),
                                )
                                // Vertical cut line
                                Box(
                                    Modifier
                                        .padding(top = 18.dp)
                                        .width(if (isSelected) 3.dp else 2.dp)
                                        .fillMaxHeight()
                                        .background(if (isSelected) Color.White else Kit.Accent),
                                )
                            }
                        }
                    }
                }
            }

            Text(
                "Drag orange handles to adjust cuts · Tap a segment to toggle keep / cut",
                color = Kit.Dim,
                fontSize = 10.5.sp,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }

        // Controls Panel
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp)
                .padding(bottom = 10.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Kit.Group)
                .border(1.dp, Kit.Hair, RoundedCornerShape(14.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Mode selector chips
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AutoCutMode.entries.forEach { m ->
                    val on = mode == m
                    Box(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (on) Kit.Accent else Kit.Raised)
                            .clickable {
                                mode = m
                                autoDirty = false
                            }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            m.label,
                            color = if (on) Kit.Ink else Kit.Text,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }

            when (mode) {
                AutoCutMode.SILENCE -> {
                    if (!hasAudio) {
                        Text(
                            if (asset.hasAudio) "Reading audio waveform…" else "This clip has no audio track. Use Interval or Beats mode.",
                            color = Kit.Dim,
                            fontSize = 12.sp,
                        )
                    } else {
                        LabeledSlider("Threshold", "${thresholdDb.roundToInt()} dB", thresholdDb, -56f..-8f) {
                            thresholdDb = it
                            autoDirty = false
                        }
                        LabeledSlider("Min pause", "${minPauseMs} ms", minPauseMs.toFloat(), 150f..2000f) {
                            minPauseMs = it.roundToInt()
                            autoDirty = false
                        }
                        LabeledSlider("Padding", "${padMs} ms", padMs.toFloat(), 0f..350f) {
                            padMs = it.roundToInt()
                            autoDirty = false
                        }
                    }
                }
                AutoCutMode.BEATS -> {
                    if (clipBeatLocals.isEmpty()) {
                        Text("No beat markers in this clip yet. Mark beats first or use Interval mode.", color = Kit.Dim, fontSize = 12.sp)
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Cut every", color = Kit.Text, fontSize = 12.sp, modifier = Modifier.weight(1f))
                            listOf(1, 2, 4).forEach { step ->
                                val on = beatStep == step
                                Text(
                                    if (step == 1) "Beat" else "$step beats",
                                    color = if (on) Kit.Ink else Kit.Text,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(if (on) Kit.Accent else Kit.Raised)
                                        .clickable {
                                            beatStep = step
                                            autoDirty = false
                                        }
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                }
                AutoCutMode.INTERVAL -> {
                    LabeledSlider(
                        "Cut every",
                        String.format("%.1f s", intervalMs / 1000f),
                        intervalMs.toFloat(),
                        500f..10000f,
                    ) {
                        intervalMs = (it / 100f).roundToInt() * 100
                        autoDirty = false
                    }
                }
            }

            // Ripple delete vs split only + Reset
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Ripple delete cut sections", color = Kit.Text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                    Text(
                        if (rippleDelete) "Removes red segments and closes gaps" else "Keeps all segments split on timeline",
                        color = Kit.Dim,
                        fontSize = 10.5.sp,
                    )
                }
                Switch(
                    checked = rippleDelete,
                    onCheckedChange = { rippleDelete = it },
                    colors = SwitchDefaults.colors(checkedThumbColor = Kit.Ink, checkedTrackColor = Kit.Accent),
                )
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MiniActionChip(Lucide.RotateCcw, "Reset cuts") {
                    autoDirty = false
                    selectedCutIdx = null
                    plan = recomputePlan()
                }
                if (rippleDelete) {
                    MiniActionChip(
                        if (skipRemovedInPreview) Lucide.EyeOff else Lucide.Eye,
                        if (skipRemovedInPreview) "Skip cuts: On" else "Skip cuts: Off",
                    ) {
                        skipRemovedInPreview = !skipRemovedInPreview
                    }
                }
            }
        }
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
) {
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = Kit.Dim, fontSize = 11.5.sp, modifier = Modifier.weight(1f))
            Text(valueText, color = Kit.Text, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace)
        }
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = range,
            modifier = Modifier.height(26.dp),
            colors = SliderDefaults.colors(
                thumbColor = Kit.Accent,
                activeTrackColor = Kit.Accent,
                inactiveTrackColor = Kit.Raised,
            ),
        )
    }
}

@Composable
private fun MiniActionChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    enabled: Boolean = true,
    tint: Color = Kit.Text,
    onClick: () -> Unit,
) {
    val c = if (enabled) tint else tint.copy(alpha = 0.35f)
    Row(
        Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Kit.Raised)
            .border(1.dp, Kit.Hair, RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(icon, label.ifEmpty { "action" }, tint = c, modifier = Modifier.size(13.dp))
        if (label.isNotEmpty()) Text(label, color = c, fontSize = 11.sp, fontWeight = FontWeight.Medium)
    }
}
