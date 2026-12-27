package com.saravi.camera.media

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Size
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Dual-era, atomic-write storage & built-in gallery engine for DCIM/Saravi:
 *  - Android 10–15+ (Galaxy A07) via Scoped Storage MediaStore (IS_PENDING atomic commit)
 *  - Android 8–9 legacy fallback via .tmp -> renameTo atomic commit
 *  - Unified query/thumbnail/delete across BOTH captured photos and recorded videos
 */
object SaraviMediaStore {

    private const val ALBUM_FOLDER = "Saravi"

    data class SaraviMediaItem(
        val uri: Uri,
        val displayName: String,
        val isVideo: Boolean,
        val dateAddedMs: Long,
        val sizeBytes: Long,
        val localFile: File? = null
    )

    fun saveBitmapJpeg(context: Context, bitmap: Bitmap, prefix: String = "SARAVI"): Uri? {
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L
        val fileName = "${prefix}_$nowMs.jpg"
        val title = fileName.substringBeforeLast('.')
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.TITLE, title)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.DATE_TAKEN, nowMs)
                put(MediaStore.Images.Media.DATE_ADDED, nowSec)
                put(MediaStore.Images.Media.DATE_MODIFIED, nowSec)
                put(MediaStore.Images.Media.WIDTH, bitmap.width)
                put(MediaStore.Images.Media.HEIGHT, bitmap.height)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/$ALBUM_FOLDER/")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            val ok = try {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 98, out)
                } ?: false
            } catch (_: Throwable) {
                false
            }
            if (!ok) {
                try { context.contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
                return null
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            values.put(MediaStore.Images.Media.DATE_MODIFIED, System.currentTimeMillis() / 1000L)
            context.contentResolver.update(uri, values, null, null)
            notifySystemGallery(context, uri, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/jpeg")
            uri
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), ALBUM_FOLDER)
            dir.mkdirs()
            val target = File(dir, fileName)
            val tmp = File(dir, "$fileName.tmp")
            try {
                FileOutputStream(tmp).use { out ->
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 98, out)) return null
                    out.fd.sync()
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                MediaScannerConnection.scanFile(context.applicationContext, arrayOf(target.absolutePath), arrayOf("image/jpeg"), null)
                Uri.fromFile(target)
            } catch (_: Throwable) {
                tmp.delete()
                null
            }
        }
    }

    fun saveRawJpegBytes(context: Context, bytes: ByteArray, prefix: String = "SARAVI_50MP"): Uri? {
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L
        val fileName = "${prefix}_$nowMs.jpg"
        val title = fileName.substringBeforeLast('.')
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.TITLE, title)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.DATE_TAKEN, nowMs)
                put(MediaStore.Images.Media.DATE_ADDED, nowSec)
                put(MediaStore.Images.Media.DATE_MODIFIED, nowSec)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/$ALBUM_FOLDER/")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            val ok = try {
                context.contentResolver.openOutputStream(uri)?.use { it.write(bytes); true } ?: false
            } catch (_: Throwable) {
                false
            }
            if (!ok) {
                try { context.contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
                return null
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            values.put(MediaStore.Images.Media.DATE_MODIFIED, System.currentTimeMillis() / 1000L)
            context.contentResolver.update(uri, values, null, null)
            notifySystemGallery(context, uri, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/jpeg")
            uri
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), ALBUM_FOLDER)
            dir.mkdirs()
            val target = File(dir, fileName)
            val tmp = File(dir, "$fileName.tmp")
            try {
                FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                MediaScannerConnection.scanFile(context.applicationContext, arrayOf(target.absolutePath), arrayOf("image/jpeg"), null)
                Uri.fromFile(target)
            } catch (_: Throwable) {
                tmp.delete()
                null
            }
        }
    }

    fun saveDngBytes(context: Context, bytes: ByteArray, prefix: String = "SARAVI_RAW"): Uri? {
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L
        val fileName = "${prefix}_$nowMs.dng"
        val title = fileName.substringBeforeLast('.')
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.TITLE, title)
                put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                put(MediaStore.Images.Media.DATE_TAKEN, nowMs)
                put(MediaStore.Images.Media.DATE_ADDED, nowSec)
                put(MediaStore.Images.Media.DATE_MODIFIED, nowSec)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/$ALBUM_FOLDER/")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            val ok = try {
                context.contentResolver.openOutputStream(uri)?.use { it.write(bytes); true } ?: false
            } catch (_: Throwable) { false }
            if (!ok) {
                try { context.contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
                return null
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            values.put(MediaStore.Images.Media.DATE_MODIFIED, System.currentTimeMillis() / 1000L)
            context.contentResolver.update(uri, values, null, null)
            notifySystemGallery(context, uri, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/x-adobe-dng")
            uri
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), ALBUM_FOLDER)
            dir.mkdirs()
            val target = File(dir, fileName)
            val tmp = File(dir, "$fileName.tmp")
            try {
                FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
                if (!tmp.renameTo(target)) { tmp.copyTo(target, overwrite = true); tmp.delete() }
                MediaScannerConnection.scanFile(context.applicationContext, arrayOf(target.absolutePath), arrayOf("image/x-adobe-dng"), null)
                Uri.fromFile(target)
            } catch (_: Throwable) { tmp.delete(); null }
        }
    }

    fun saveLinearDngBitmap(
        context: Context,
        bitmap: Bitmap,
        make: String,
        model: String,
        prefix: String = "SARAVI_DNG16"
    ): Uri? {
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L
        val fileName = "${prefix}_$nowMs.dng"
        val title = fileName.substringBeforeLast('.')
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.TITLE, title)
                put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                put(MediaStore.Images.Media.DATE_TAKEN, nowMs)
                put(MediaStore.Images.Media.DATE_ADDED, nowSec)
                put(MediaStore.Images.Media.DATE_MODIFIED, nowSec)
                put(MediaStore.Images.Media.WIDTH, bitmap.width)
                put(MediaStore.Images.Media.HEIGHT, bitmap.height)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/$ALBUM_FOLDER/")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            val ok = try {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    SaraviDngWriter.writeLinearDng16(bitmap, make, model, out)
                    true
                } ?: false
            } catch (_: Throwable) { false }
            if (!ok) {
                try { context.contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
                return null
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            values.put(MediaStore.Images.Media.DATE_MODIFIED, System.currentTimeMillis() / 1000L)
            context.contentResolver.update(uri, values, null, null)
            notifySystemGallery(context, uri, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/x-adobe-dng")
            uri
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), ALBUM_FOLDER)
            dir.mkdirs()
            val target = File(dir, fileName)
            val tmp = File(dir, "$fileName.tmp")
            try {
                FileOutputStream(tmp).use { out ->
                    SaraviDngWriter.writeLinearDng16(bitmap, make, model, out)
                    out.fd.sync()
                }
                if (!tmp.renameTo(target)) { tmp.copyTo(target, overwrite = true); tmp.delete() }
                MediaScannerConnection.scanFile(context.applicationContext, arrayOf(target.absolutePath), arrayOf("image/x-adobe-dng"), null)
                Uri.fromFile(target)
            } catch (_: Throwable) { tmp.delete(); null }
        }
    }

    fun saveVideo(context: Context, tempMp4: File, sidecarJson: String?): Uri? {
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L
        val baseName = "SARAVI_$nowMs"
        val fileName = "$baseName.mp4"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.TITLE, baseName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.DATE_TAKEN, nowMs)
                put(MediaStore.Video.Media.DATE_ADDED, nowSec)
                put(MediaStore.Video.Media.DATE_MODIFIED, nowSec)
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/$ALBUM_FOLDER/")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            val ok = try {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(tempMp4).use { input -> input.copyTo(out) }
                    true
                } ?: false
            } catch (_: Throwable) {
                false
            }
            if (!ok) {
                try { context.contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
                return null
            }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            values.put(MediaStore.Video.Media.DATE_MODIFIED, System.currentTimeMillis() / 1000L)
            context.contentResolver.update(uri, values, null, null)
            notifySystemGallery(context, uri, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video/mp4")

            if (sidecarJson != null) {
                try {
                    File(context.getExternalFilesDir(null), "$baseName.saravi.json").writeText(sidecarJson)
                } catch (_: Throwable) {
                }
            }
            uri
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), ALBUM_FOLDER)
            dir.mkdirs()
            val target = File(dir, fileName)
            val tmp = File(dir, "$fileName.tmp")
            try {
                FileInputStream(tempMp4).use { input ->
                    FileOutputStream(tmp).use { out -> input.copyTo(out); out.fd.sync() }
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                if (sidecarJson != null) {
                    try { File(dir, "$baseName.saravi.json").writeText(sidecarJson) } catch (_: Throwable) {}
                }
                MediaScannerConnection.scanFile(context.applicationContext, arrayOf(target.absolutePath), arrayOf("video/mp4"), null)
                Uri.fromFile(target)
            } catch (_: Throwable) {
                tmp.delete()
                null
            }
        }
    }

    /** Forces Samsung One UI Gallery & Android MediaProvider to index newly saved photos/videos immediately. */
    private fun notifySystemGallery(context: Context, uri: Uri, collectionUri: Uri, mimeType: String) {
        try {
            var filePath: String? = null
            context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                    if (idx >= 0) filePath = c.getString(idx)
                }
            }
            if (!filePath.isNullOrBlank()) {
                MediaScannerConnection.scanFile(context.applicationContext, arrayOf(filePath), arrayOf(mimeType), null)
            }
        } catch (_: Throwable) {
        }
        try {
            context.contentResolver.notifyChange(uri, null)
            context.contentResolver.notifyChange(collectionUri, null)
        } catch (_: Throwable) {
        }
    }

    fun listRecentMedia(context: Context, limit: Int = 100): List<SaraviMediaItem> {
        val items = mutableListOf<SaraviMediaItem>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            queryMediaStoreCollection(
                context = context,
                collectionUri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                isVideo = false,
                out = items
            )
            queryMediaStoreCollection(
                context = context,
                collectionUri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                isVideo = true,
                out = items
            )
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), ALBUM_FOLDER)
            dir.listFiles()?.forEach { f ->
                val ext = f.extension.lowercase()
                val isVid = ext == "mp4" || ext == "mkv" || ext == "mov"
                val isImg = ext == "jpg" || ext == "jpeg" || ext == "png"
                if (f.isFile && (isVid || isImg) && f.length() > 0L) {
                    items.add(
                        SaraviMediaItem(
                            uri = Uri.fromFile(f),
                            displayName = f.name,
                            isVideo = isVid,
                            dateAddedMs = f.lastModified(),
                            sizeBytes = f.length(),
                            localFile = f
                        )
                    )
                }
            }
        }
        return items.sortedByDescending { it.dateAddedMs }.take(limit)
    }

    private fun queryMediaStoreCollection(
        context: Context,
        collectionUri: Uri,
        isVideo: Boolean,
        out: MutableList<SaraviMediaItem>
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val proj = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.RELATIVE_PATH
        )
        val sel = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        val args = arrayOf("%$ALBUM_FOLDER%")
        try {
            context.contentResolver.query(
                collectionUri,
                proj,
                sel,
                args,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: continue
                    val dateSec = cursor.getLong(dateCol)
                    val size = cursor.getLong(sizeCol)
                    val itemUri = ContentUris.withAppendedId(collectionUri, id)
                    out.add(SaraviMediaItem(itemUri, name, isVideo, dateSec * 1000L, size))
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun loadThumbnail(context: Context, item: SaraviMediaItem, maxDim: Int = 220): Bitmap? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && item.localFile == null) {
                context.contentResolver.loadThumbnail(item.uri, Size(maxDim, maxDim), null)
            } else if (item.isVideo) {
                val path = item.localFile?.absolutePath ?: return null
                @Suppress("DEPRECATION")
                ThumbnailUtils.createVideoThumbnail(path, MediaStore.Images.Thumbnails.MINI_KIND)
            } else {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(item.uri)?.use {
                    BitmapFactory.decodeStream(it, null, opts)
                }
                var sample = 1
                while (maxOf(opts.outWidth, opts.outHeight) / (sample * 2) >= maxDim) {
                    sample *= 2
                }
                val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                context.contentResolver.openInputStream(item.uri)?.use {
                    BitmapFactory.decodeStream(it, null, decodeOpts)
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun deleteMedia(context: Context, item: SaraviMediaItem): Boolean {
        return try {
            if (item.localFile != null) {
                item.localFile.delete()
            } else {
                context.contentResolver.delete(item.uri, null, null) > 0
            }
        } catch (_: Throwable) {
            false
        }
    }
}
