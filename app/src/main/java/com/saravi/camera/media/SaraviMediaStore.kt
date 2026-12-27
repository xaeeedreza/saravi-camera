package com.saravi.camera.media

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Dual-era storage engine saving photos/videos cleanly to DCIM/Saravi on BOTH:
 *  - Android 10–15+ (Galaxy A07) via Scoped Storage MediaStore
 *  - Android 8–9 (Galaxy A7 2018 / 2017) via public DCIM/Saravi folder
 */
object SaraviMediaStore {

    private const val ALBUM_FOLDER = "Saravi"

    fun saveBitmapJpeg(context: Context, bitmap: Bitmap, prefix: String = "SARAVI"): Boolean {
        val fileName = "${prefix}_${System.currentTimeMillis()}.jpg"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/$ALBUM_FOLDER")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            context.contentResolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 98, out)
            } ?: return false
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            context.contentResolver.update(uri, values, null, null)
            true
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), ALBUM_FOLDER)
            dir.mkdirs()
            FileOutputStream(File(dir, fileName)).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 98, out)
            }
            true
        }
    }

    fun saveRawJpegBytes(context: Context, bytes: ByteArray, prefix: String = "SARAVI_50MP"): Boolean {
        val fileName = "${prefix}_${System.currentTimeMillis()}.jpg"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/$ALBUM_FOLDER")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return false
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            context.contentResolver.update(uri, values, null, null)
            true
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), ALBUM_FOLDER)
            dir.mkdirs()
            FileOutputStream(File(dir, fileName)).use { it.write(bytes) }
            true
        }
    }

    fun saveVideo(context: Context, tempMp4: File, sidecarJson: String?): Boolean {
        val baseName = "SARAVI_${System.currentTimeMillis()}"
        val fileName = "$baseName.mp4"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/$ALBUM_FOLDER")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            context.contentResolver.openOutputStream(uri)?.use { out ->
                FileInputStream(tempMp4).use { input -> input.copyTo(out) }
            } ?: return false
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            context.contentResolver.update(uri, values, null, null)

            if (sidecarJson != null) {
                val sidecarFile = File(context.getExternalFilesDir(null), "$baseName.saravi.json")
                sidecarFile.writeText(sidecarJson)
            }
            true
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), ALBUM_FOLDER)
            dir.mkdirs()
            FileInputStream(tempMp4).use { input ->
                FileOutputStream(File(dir, fileName)).use { out -> input.copyTo(out) }
            }
            if (sidecarJson != null) {
                File(dir, "$baseName.saravi.json").writeText(sidecarJson)
            }
            true
        }
    }
}
