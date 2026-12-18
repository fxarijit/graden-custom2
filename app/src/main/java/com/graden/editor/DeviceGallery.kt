package com.graden.editor

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class GalleryKind(val label: String) {
    VIDEO("Video"),
    IMAGE("Photos"),
    AUDIO("Audio"),
}

enum class GalleryPermission { FULL, PARTIAL, NONE }

data class GalleryItem(
    val id: Long,
    val uri: Uri,
    val name: String,
    val mime: String,
    val kind: GalleryKind,
    val bucketId: String,
    val bucketName: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val dateAddedSec: Long,
) {
    val isPlayable: Boolean get() = kind == GalleryKind.VIDEO || kind == GalleryKind.AUDIO
}

data class GalleryAlbum(
    val id: String,
    val name: String,
    val count: Int,
)

/**
 * Lightweight device gallery loader backed by [MediaStore] for the CapCut/KineMaster-style
 * in-app gallery viewer & pre-import previewer.
 */
object DeviceGallery {
    const val ALL_ALBUM = "__all__"

    private val thumbCache = object : LruCache<String, Bitmap>(64 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    fun requiredPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_AUDIO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
        )
        Build.VERSION.SDK_INT >= 33 -> arrayOf(
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_AUDIO,
        )
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    fun permissionState(context: Context): GalleryPermission {
        fun granted(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
        return when {
            Build.VERSION.SDK_INT >= 34 -> when {
                granted(Manifest.permission.READ_MEDIA_VIDEO) || granted(Manifest.permission.READ_MEDIA_IMAGES) -> GalleryPermission.FULL
                granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) -> GalleryPermission.PARTIAL
                else -> GalleryPermission.NONE
            }
            Build.VERSION.SDK_INT >= 33 -> if (granted(Manifest.permission.READ_MEDIA_VIDEO) || granted(Manifest.permission.READ_MEDIA_IMAGES) || granted(Manifest.permission.READ_MEDIA_AUDIO)) GalleryPermission.FULL else GalleryPermission.NONE
            else -> if (granted(Manifest.permission.READ_EXTERNAL_STORAGE)) GalleryPermission.FULL else GalleryPermission.NONE
        }
    }

    suspend fun loadItems(context: Context): List<GalleryItem> = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val items = ArrayList<GalleryItem>(256)
        queryMedia(resolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, GalleryKind.VIDEO, items)
        queryMedia(resolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, GalleryKind.IMAGE, items)
        queryAudio(resolver, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, items)
        items.sortByDescending { it.dateAddedSec }
        items
    }

    fun buildAlbums(items: List<GalleryItem>): List<GalleryAlbum> {
        val counts = LinkedHashMap<String, Pair<String, Int>>()
        for (it in items) {
            val prev = counts[it.bucketId]
            counts[it.bucketId] = if (prev == null) it.bucketName to 1 else prev.first to (prev.second + 1)
        }
        val list = ArrayList<GalleryAlbum>(counts.size + 1)
        list += GalleryAlbum(ALL_ALBUM, "All media", items.size)
        counts.entries
            .sortedByDescending { it.value.second }
            .forEach { (id, pair) -> list += GalleryAlbum(id, pair.first, pair.second) }
        return list
    }

    private fun queryMedia(
        resolver: ContentResolver,
        collection: Uri,
        kind: GalleryKind,
        out: MutableList<GalleryItem>,
    ) {
        val projection = buildList {
            add(MediaStore.MediaColumns._ID)
            add(MediaStore.MediaColumns.DISPLAY_NAME)
            add(MediaStore.MediaColumns.MIME_TYPE)
            add(MediaStore.MediaColumns.SIZE)
            add(MediaStore.MediaColumns.WIDTH)
            add(MediaStore.MediaColumns.HEIGHT)
            add(MediaStore.MediaColumns.DATE_ADDED)
            add(MediaStore.MediaColumns.BUCKET_ID)
            add(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
            if (kind == GalleryKind.VIDEO) add(MediaStore.Video.VideoColumns.DURATION)
        }.toTypedArray()

        runCatching {
            resolver.query(
                collection,
                projection,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC",
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeCol = c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                val sizeCol = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val wCol = c.getColumnIndex(MediaStore.MediaColumns.WIDTH)
                val hCol = c.getColumnIndex(MediaStore.MediaColumns.HEIGHT)
                val dateCol = c.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                val bIdCol = c.getColumnIndex(MediaStore.MediaColumns.BUCKET_ID)
                val bNameCol = c.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
                val durCol = if (kind == GalleryKind.VIDEO) c.getColumnIndex(MediaStore.Video.VideoColumns.DURATION) else -1

                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val uri = ContentUris.withAppendedId(collection, id)
                    val name = if (nameCol >= 0) c.getString(nameCol) ?: "Media" else "Media"
                    val mime = if (mimeCol >= 0) c.getString(mimeCol) ?: "" else ""
                    val size = if (sizeCol >= 0) c.getLong(sizeCol) else 0L
                    val w = if (wCol >= 0) c.getInt(wCol) else 0
                    val h = if (hCol >= 0) c.getInt(hCol) else 0
                    val date = if (dateCol >= 0) c.getLong(dateCol) else 0L
                    val bucketId = (if (bIdCol >= 0) c.getString(bIdCol) else null) ?: "other"
                    val bucketName = (if (bNameCol >= 0) c.getString(bNameCol) else null) ?: "Other"
                    val dur = if (durCol >= 0) c.getLong(durCol) else 0L
                    if (size <= 0L && dur <= 0L && kind == GalleryKind.VIDEO) continue
                    out += GalleryItem(id, uri, name, mime, kind, bucketId, bucketName, dur, size, w, h, date)
                }
            }
        }
    }

    private fun queryAudio(
        resolver: ContentResolver,
        collection: Uri,
        out: MutableList<GalleryItem>,
    ) {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.BUCKET_ID,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
            MediaStore.Audio.AudioColumns.DURATION,
        )
        runCatching {
            resolver.query(
                collection,
                projection,
                "${MediaStore.Audio.AudioColumns.DURATION} > 0",
                null,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC",
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeCol = c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                val sizeCol = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val dateCol = c.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                val bIdCol = c.getColumnIndex(MediaStore.MediaColumns.BUCKET_ID)
                val bNameCol = c.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
                val durCol = c.getColumnIndex(MediaStore.Audio.AudioColumns.DURATION)

                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val uri = ContentUris.withAppendedId(collection, id)
                    val name = if (nameCol >= 0) c.getString(nameCol) ?: "Audio" else "Audio"
                    val mime = if (mimeCol >= 0) c.getString(mimeCol) ?: "audio/*" else "audio/*"
                    val size = if (sizeCol >= 0) c.getLong(sizeCol) else 0L
                    val date = if (dateCol >= 0) c.getLong(dateCol) else 0L
                    val bucketId = (if (bIdCol >= 0) c.getString(bIdCol) else null) ?: "audio"
                    val bucketName = (if (bNameCol >= 0) c.getString(bNameCol) else null) ?: "Audio"
                    val dur = if (durCol >= 0) c.getLong(durCol) else 0L
                    out += GalleryItem(id, uri, name, mime, GalleryKind.AUDIO, bucketId, bucketName, dur, size, 0, 0, date)
                }
            }
        }
    }

    suspend fun loadThumbnail(context: Context, item: GalleryItem, px: Int = 320): Bitmap? = withContext(Dispatchers.IO) {
        if (item.kind == GalleryKind.AUDIO) return@withContext null
        val key = "${item.kind.name}:${item.id}:$px"
        thumbCache.get(key)?.let { return@withContext it }
        val bmp = runCatching {
            context.contentResolver.loadThumbnail(item.uri, Size(px, px), null)
        }.getOrNull() ?: if (item.kind == GalleryKind.IMAGE) {
            runCatching {
                context.contentResolver.openInputStream(item.uri)?.use { stream ->
                    val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                    BitmapFactory.decodeStream(stream, null, opts)
                }
            }.getOrNull()
        } else null
        if (bmp != null) thumbCache.put(key, bmp)
        bmp
    }

    suspend fun loadPreviewBitmap(context: Context, item: GalleryItem, maxPx: Int = 1280): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.openInputStream(item.uri)?.use { stream ->
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeStream(stream, null, opts)
                var sample = 1
                while (opts.outWidth / sample > maxPx || opts.outHeight / sample > maxPx) sample *= 2
                context.contentResolver.openInputStream(item.uri)?.use { s2 ->
                    BitmapFactory.decodeStream(s2, null, BitmapFactory.Options().apply { inSampleSize = sample })
                }
            }
        }.getOrNull()
    }
}
