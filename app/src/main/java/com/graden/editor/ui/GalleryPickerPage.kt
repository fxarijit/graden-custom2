package com.graden.editor.ui

import android.graphics.Bitmap
import android.net.Uri
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.graden.editor.DeviceGallery
import com.graden.editor.GalleryAlbum
import com.graden.editor.GalleryItem
import com.graden.editor.GalleryKind
import com.graden.editor.GalleryPermission
import kotlinx.coroutines.delay

/**
 * CapCut / KineMaster-style in-app gallery viewer.
 *
 * Lets users browse device albums (Video / Photos / Audio), tap any clip to preview and play it
 * directly inside the app before importing, multi-select clips in order (numbered badges), and
 * either import them into the project or fall back to Android's system file picker.
 */
@Composable
fun GalleryPickerPage(
    onClose: () -> Unit,
    onImport: (List<Uri>) -> Unit,
    onSystemPicker: () -> Unit,
) {
    val context = LocalContext.current
    var perm by remember { mutableStateOf(DeviceGallery.permissionState(context)) }
    var loading by remember { mutableStateOf(false) }
    var allItems by remember { mutableStateOf<List<GalleryItem>>(emptyList()) }
    var albums by remember { mutableStateOf<List<GalleryAlbum>>(emptyList()) }
    var selectedAlbumId by remember { mutableStateOf(DeviceGallery.ALL_ALBUM) }
    var albumMenuOpen by remember { mutableStateOf(false) }
    var kindFilter by remember { mutableStateOf<GalleryKind?>(null) }
    var previewItem by remember { mutableStateOf<GalleryItem?>(null) }
    val selected = remember { mutableStateListOf<GalleryItem>() }

    suspend fun reload() {
        perm = DeviceGallery.permissionState(context)
        if (perm == GalleryPermission.NONE) return
        loading = true
        val loaded = DeviceGallery.loadItems(context)
        allItems = loaded
        albums = DeviceGallery.buildAlbums(loaded)
        if (previewItem == null) previewItem = loaded.firstOrNull { it.kind == GalleryKind.VIDEO } ?: loaded.firstOrNull()
        loading = false
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        perm = DeviceGallery.permissionState(context)
    }

    LaunchedEffect(perm) {
        if (perm != GalleryPermission.NONE) reload()
    }

    val visibleItems = remember(allItems, selectedAlbumId, kindFilter) {
        allItems.filter { item ->
            (selectedAlbumId == DeviceGallery.ALL_ALBUM || item.bucketId == selectedAlbumId) &&
                (kindFilter == null || item.kind == kindFilter)
        }
    }

    // Dedicated ExoPlayer for pre-import video/audio preview.
    var isPlaying by remember { mutableStateOf(false) }
    var isMuted by remember { mutableStateOf(false) }
    var posMs by remember { mutableLongStateOf(0L) }
    var durMs by remember { mutableLongStateOf(0L) }

    val player = remember {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_ONE
        }
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) { isPlaying = playing }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) durMs = player.duration.coerceAtLeast(0L)
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    LaunchedEffect(previewItem) {
        val item = previewItem
        posMs = 0L
        durMs = item?.durationMs ?: 0L
        if (item != null && item.isPlayable) {
            player.setMediaItem(MediaItem.fromUri(item.uri))
            player.volume = if (isMuted) 0f else 1f
            player.prepare()
            player.playWhenReady = true
        } else {
            player.stop()
            player.clearMediaItems()
        }
    }

    LaunchedEffect(isMuted) { player.volume = if (isMuted) 0f else 1f }

    LaunchedEffect(isPlaying) {
        while (isPlaying) {
            posMs = player.currentPosition.coerceAtLeast(0L)
            if (player.duration > 0L) durMs = player.duration
            delay(100L)
        }
    }

    fun toggleSelect(item: GalleryItem) {
        val idx = selected.indexOfFirst { it.uri == item.uri }
        if (idx >= 0) selected.removeAt(idx) else selected.add(item)
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Kit.Bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // Top Header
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
                        onClose()
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Lucide.X, "Close", tint = Kit.Text, modifier = Modifier.size(20.dp))
            }

            // Album dropdown pill
            Box(Modifier.padding(start = 4.dp)) {
                val curAlbum = albums.firstOrNull { it.id == selectedAlbumId }?.name ?: "All media"
                Row(
                    Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(Kit.Raised)
                        .border(1.dp, Kit.Hair, RoundedCornerShape(16.dp))
                        .clickable(enabled = albums.isNotEmpty()) { albumMenuOpen = true }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(curAlbum, color = Kit.Text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Icon(Lucide.ChevronDown, "Albums", tint = Kit.Dim, modifier = Modifier.size(15.dp))
                }
                DropdownMenu(
                    expanded = albumMenuOpen,
                    onDismissRequest = { albumMenuOpen = false },
                    modifier = Modifier.background(Kit.Group),
                ) {
                    albums.forEach { album ->
                        DropdownMenuItem(
                            text = {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(album.name, color = if (album.id == selectedAlbumId) Kit.Accent else Kit.Text, fontSize = 13.sp)
                                    Spacer(Modifier.width(12.dp))
                                    Text("${album.count}", color = Kit.Dim, fontSize = 12.sp)
                                }
                            },
                            onClick = {
                                selectedAlbumId = album.id
                                albumMenuOpen = false
                            },
                        )
                    }
                }
            }

            Spacer(Modifier.weight(1f))

            // Fallback to original system file picker
            Row(
                Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(Kit.Raised)
                    .clickable {
                        player.pause()
                        onClose()
                        onSystemPicker()
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(Lucide.Folder, "Files", tint = Kit.Dim, modifier = Modifier.size(14.dp))
                Text("Files", color = Kit.Dim, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            }

            Spacer(Modifier.width(8.dp))

            // Import button
            val count = selected.size
            val canImport = count > 0 || previewItem != null
            Box(
                Modifier
                    .clip(RoundedCornerShape(18.dp))
                    .background(if (canImport) Kit.Primary else Brush.verticalGradient(listOf(Kit.Raised, Kit.Raised)))
                    .clickable(enabled = canImport) {
                        val uris = if (selected.isNotEmpty()) selected.map { it.uri } else listOfNotNull(previewItem?.uri)
                        if (uris.isNotEmpty()) {
                            player.pause()
                            onImport(uris)
                            onClose()
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
            ) {
                Text(
                    if (count > 0) "Add ($count)" else "Add",
                    color = if (canImport) Kit.Ink else Kit.Dim,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        if (perm == GalleryPermission.NONE) {
            // Permission prompt
            Column(
                Modifier.fillMaxSize().padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(Lucide.Film, null, tint = Kit.Accent, modifier = Modifier.size(48.dp))
                Spacer(Modifier.height(14.dp))
                Text("Browse & preview your clips", color = Kit.Text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text(
                    "Allow gallery access to play videos, audio, and photos inside Graden before importing them.",
                    color = Kit.Dim,
                    fontSize = 13.sp,
                )
                Spacer(Modifier.height(20.dp))
                Box(
                    Modifier
                        .clip(RoundedCornerShape(22.dp))
                        .background(Kit.Primary)
                        .clickable { permLauncher.launch(DeviceGallery.requiredPermissions()) }
                        .padding(horizontal = 24.dp, vertical = 12.dp),
                ) {
                    Text("Allow gallery access", color = Kit.Ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    "Use system file picker instead",
                    color = Kit.Accent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable {
                            onClose()
                            onSystemPicker()
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
            return@Column
        }

        // Built-in Clip Preview Player (CapCut / KineMaster style)
        previewItem?.let { item ->
            PreviewStage(
                item = item,
                player = player,
                isPlaying = isPlaying,
                isMuted = isMuted,
                posMs = posMs,
                durMs = durMs,
                selectedOrder = selected.indexOfFirst { it.uri == item.uri }.takeIf { it >= 0 }?.plus(1),
                onTogglePlay = {
                    if (player.isPlaying) player.pause() else player.play()
                },
                onToggleMute = { isMuted = !isMuted },
                onSeek = { ms ->
                    posMs = ms
                    player.seekTo(ms)
                },
                onToggleSelect = { toggleSelect(item) },
            )
        }

        // Filter Chips + Partial access banner
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            listOf(null to "All", GalleryKind.VIDEO to "Video", GalleryKind.IMAGE to "Photos", GalleryKind.AUDIO to "Audio").forEach { (kind, label) ->
                val on = kindFilter == kind
                Text(
                    label,
                    color = if (on) Kit.Ink else Kit.Dim,
                    fontSize = 12.sp,
                    fontWeight = if (on) FontWeight.Bold else FontWeight.Medium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (on) Kit.Accent else Kit.Raised)
                        .clickable { kindFilter = kind }
                        .padding(horizontal = 12.dp, vertical = 5.dp),
                )
            }
            Spacer(Modifier.weight(1f))
            if (perm == GalleryPermission.PARTIAL) {
                Text(
                    "Manage access",
                    color = Kit.Accent,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { permLauncher.launch(DeviceGallery.requiredPermissions()) }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }

        // Gallery Grid
        Box(Modifier.fillMaxWidth().weight(1f)) {
            when {
                loading -> CircularProgressIndicator(color = Kit.Accent, modifier = Modifier.align(Alignment.Center))
                visibleItems.isEmpty() -> Text("No media found in this folder", color = Kit.Dim, fontSize = 13.sp, modifier = Modifier.align(Alignment.Center))
                else -> BoxWithConstraints(Modifier.fillMaxSize()) {
                    val cols = when {
                        maxWidth >= 900.dp -> 5
                        maxWidth >= 600.dp -> 4
                        else -> 3
                    }
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(cols),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(visibleItems, key = { "${it.kind.name}:${it.id}" }) { item ->
                            val order = selected.indexOfFirst { it.uri == item.uri }.takeIf { it >= 0 }?.plus(1)
                            val isPreviewing = previewItem?.uri == item.uri
                            GalleryGridTile(
                                item = item,
                                selectedOrder = order,
                                isPreviewing = isPreviewing,
                                onPreview = { previewItem = item },
                                onToggleSelect = {
                                    toggleSelect(item)
                                    previewItem = item
                                },
                            )
                        }
                    }
                }
            }
        }

        // Selected Clips Tray (ordered strip)
        if (selected.isNotEmpty()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(Kit.Sheet)
                    .border(1.dp, Kit.Hair)
                    .padding(vertical = 8.dp),
            ) {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    items(selected, key = { it.uri.toString() }) { item ->
                        Box(Modifier.size(56.dp)) {
                            GalleryThumb(
                                item = item,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { previewItem = item },
                            )
                            Box(
                                Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(2.dp)
                                    .size(18.dp)
                                    .clip(CircleShape)
                                    .background(Color.Black.copy(alpha = 0.78f))
                                    .clickable { selected.remove(item) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Lucide.X, "Remove", tint = Color.White, modifier = Modifier.size(11.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PreviewStage(
    item: GalleryItem,
    player: ExoPlayer,
    isPlaying: Boolean,
    isMuted: Boolean,
    posMs: Long,
    durMs: Long,
    selectedOrder: Int?,
    onTogglePlay: () -> Unit,
    onToggleMute: () -> Unit,
    onSeek: (Long) -> Unit,
    onToggleSelect: () -> Unit,
) {
    val context = LocalContext.current
    var imageBmp by remember(item.uri) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(item.uri, item.kind) {
        if (item.kind == GalleryKind.IMAGE) {
            imageBmp = DeviceGallery.loadPreviewBitmap(context, item)
        }
    }

    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black)
            .border(1.dp, Kit.Hair, RoundedCornerShape(14.dp)),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(230.dp)
                .clickable(enabled = item.isPlayable, onClick = onTogglePlay),
            contentAlignment = Alignment.Center,
        ) {
            when (item.kind) {
                GalleryKind.VIDEO -> AndroidView(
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
                GalleryKind.IMAGE -> {
                    val bmp = imageBmp
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = item.name,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        CircularProgressIndicator(color = Kit.Accent, modifier = Modifier.size(28.dp))
                    }
                }
                GalleryKind.AUDIO -> Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(20.dp),
                ) {
                    Icon(Lucide.Music, null, tint = Kit.Accent, modifier = Modifier.size(44.dp))
                    Text(item.name, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }

            // Metadata badge top-left
            Row(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.Black.copy(alpha = 0.62f))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(item.name, color = Color.White, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (item.width > 0 && item.height > 0) {
                    Text("${item.width}×${item.height}", color = Kit.Dim, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                }
                Text(formatBytes(item.sizeBytes), color = Kit.Dim, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
            }

            // Select badge top-right
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (selectedOrder != null) Kit.Accent else Color.Black.copy(alpha = 0.65f))
                    .border(1.dp, if (selectedOrder != null) Kit.Accent else Color.White.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
                    .clickable(onClick = onToggleSelect)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    if (selectedOrder != null) "Selected #$selectedOrder" else "Select",
                    color = if (selectedOrder != null) Kit.Ink else Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        // Transport bar for video/audio preview
        if (item.isPlayable) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF121318))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(Kit.Accent)
                        .clickable(onClick = onTogglePlay),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(if (isPlaying) Lucide.Pause else Lucide.Play, "Play", tint = Kit.Ink, modifier = Modifier.size(14.dp))
                }
                Text(formatMs(posMs), color = Color.White, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)
                Slider(
                    value = if (durMs > 0L) (posMs.toFloat() / durMs).coerceIn(0f, 1f) else 0f,
                    onValueChange = { frac -> onSeek((frac * durMs).toLong()) },
                    modifier = Modifier.weight(1f).height(22.dp),
                    colors = SliderDefaults.colors(
                        thumbColor = Kit.Accent,
                        activeTrackColor = Kit.Accent,
                        inactiveTrackColor = Kit.Raised,
                    ),
                )
                Text(formatMs(durMs), color = Kit.Dim, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)
                Box(
                    Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onToggleMute),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(if (isMuted) Lucide.VolumeX else Lucide.Volume, "Mute", tint = Kit.Dim, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

@Composable
private fun GalleryGridTile(
    item: GalleryItem,
    selectedOrder: Int?,
    isPreviewing: Boolean,
    onPreview: () -> Unit,
    onToggleSelect: () -> Unit,
) {
    Box(
        Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(8.dp))
            .background(Kit.Group)
            .border(
                width = if (selectedOrder != null || isPreviewing) 2.dp else 0.5.dp,
                color = when {
                    selectedOrder != null -> Kit.Accent
                    isPreviewing -> Color.White
                    else -> Kit.Hair
                },
                shape = RoundedCornerShape(8.dp),
            )
            .clickable(onClick = onPreview),
    ) {
        GalleryThumb(item = item, modifier = Modifier.fillMaxSize())

        // Selection circle badge top-right
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .padding(5.dp)
                .size(24.dp)
                .clip(CircleShape)
                .background(if (selectedOrder != null) Kit.Accent else Color.Black.copy(alpha = 0.5f))
                .border(1.5.dp, if (selectedOrder != null) Kit.Accent else Color.White.copy(alpha = 0.85f), CircleShape)
                .clickable(onClick = onToggleSelect),
            contentAlignment = Alignment.Center,
        ) {
            if (selectedOrder != null) {
                Text("$selectedOrder", color = Kit.Ink, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
        }

        // Bottom duration / type pill
        if (item.isPlayable) {
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(5.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.72f))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            ) {
                Text(formatMs(item.durationMs), color = Color.White, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

@Composable
private fun GalleryThumb(item: GalleryItem, modifier: Modifier) {
    val context = LocalContext.current
    if (item.kind == GalleryKind.AUDIO) {
        Column(
            modifier.background(Color(0xFF1F2430)).padding(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(Lucide.Music, null, tint = Kit.Accent, modifier = Modifier.size(22.dp))
            Spacer(Modifier.height(4.dp))
            Text(item.name, color = Kit.Text, fontSize = 9.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        return
    }
    var bmp by remember(item.kind, item.id) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(item.kind, item.id) {
        bmp = DeviceGallery.loadThumbnail(context, item)
    }
    val img = bmp
    if (img != null) {
        Image(
            bitmap = img.asImageBitmap(),
            contentDescription = item.name,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
    } else {
        Box(modifier.background(Kit.Group), contentAlignment = Alignment.Center) {
            Icon(if (item.kind == GalleryKind.VIDEO) Lucide.Film else Lucide.Image, null, tint = Kit.Faint, modifier = Modifier.size(22.dp))
        }
    }
}

private fun formatMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val m = totalSec / 60L
    val s = totalSec % 60L
    return String.format("%d:%02d", m, s)
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_073_741_824L -> String.format("%.1f GB", bytes / 1_073_741_824.0)
    bytes >= 1_048_576L -> String.format("%.1f MB", bytes / 1_048_576.0)
    bytes >= 1024L -> String.format("%d KB", bytes / 1024L)
    else -> "$bytes B"
}
