package com.saravi.camera.media

import android.graphics.Bitmap
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Spec-compliant Adobe DNG 1.4 LinearRaw (PhotometricInterpretation = 34892) 16-bit RGB writer.
 * Enables computational 16-bit linear DNG capture on sensors whose Camera2 HAL locks RAW_SENSOR
 * (such as Galaxy A07 LIMITED rear & front lenses), matching Adobe Camera Raw / Lightroom /
 * Photoshop / RawTherapee / darktable standards.
 *
 * Streams row-by-row with a single w * 6 byte row buffer (< 20 KB peak overhead).
 */
object SaraviDngWriter {

    private const val TIFF_MAGIC = 42
    private const val IFD_OFFSET = 8
    private const val TAG_COUNT = 25

    // Strict ascending TIFF 6.0 / DNG 1.4 tag IDs
    private const val TAG_NEW_SUBFILE_TYPE = 0x00FE
    private const val TAG_IMAGE_WIDTH = 0x0100
    private const val TAG_IMAGE_LENGTH = 0x0101
    private const val TAG_BITS_PER_SAMPLE = 0x0102
    private const val TAG_COMPRESSION = 0x0103
    private const val TAG_PHOTOMETRIC = 0x0106
    private const val TAG_MAKE = 0x010F
    private const val TAG_MODEL = 0x0110
    private const val TAG_STRIP_OFFSETS = 0x0111
    private const val TAG_ORIENTATION = 0x0112
    private const val TAG_SAMPLES_PER_PIXEL = 0x0115
    private const val TAG_ROWS_PER_STRIP = 0x0116
    private const val TAG_STRIP_BYTE_COUNTS = 0x0117
    private const val TAG_PLANAR_CONFIG = 0x011C
    private const val TAG_SOFTWARE = 0x0131
    private const val TAG_SAMPLE_FORMAT = 0x0153
    private const val TAG_DNG_VERSION = 0xC612
    private const val TAG_DNG_BACKWARD_VERSION = 0xC613
    private const val TAG_UNIQUE_CAMERA_MODEL = 0xC614
    private const val TAG_BLACK_LEVEL = 0xC61A
    private const val TAG_WHITE_LEVEL = 0xC61D
    private const val TAG_COLOR_MATRIX_1 = 0xC621
    private const val TAG_AS_SHOT_NEUTRAL = 0xC628
    private const val TAG_BASELINE_EXPOSURE = 0xC62A
    private const val TAG_CALIBRATION_ILLUMINANT_1 = 0xC65A

    private const val TYPE_BYTE = 1
    private const val TYPE_ASCII = 2
    private const val TYPE_SHORT = 3
    private const val TYPE_LONG = 4
    private const val TYPE_RATIONAL = 5
    private const val TYPE_SRATIONAL = 10

    // CIE XYZ D50 -> Linear sRGB (scaled by 10000)
    private val COLOR_MATRIX_1_NUMERATORS = intArrayOf(
        31339, -16169, -4906,
        -9788,  19161,   335,
          719,  -2290, 14052
    )
    private const val MATRIX_DENOM = 10000

    private val SRGB_TO_LINEAR16: IntArray = IntArray(256) { i ->
        val s = i / 255.0
        val lin = if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        (lin * 65535.0).roundToInt().coerceIn(0, 65535)
    }

    private data class IfdEntry(
        val tag: Int,
        val type: Int,
        val count: Int,
        val valueOrOffset: Int
    )

    private class ExternalBlock {
        val bos = ByteArrayOutputStream(256)

        fun alignEven() {
            if ((bos.size() and 1) != 0) bos.write(0)
        }

        fun appendBytes(baseOffset: Int, bytes: ByteArray): Int {
            alignEven()
            val pos = baseOffset + bos.size()
            bos.write(bytes)
            return pos
        }

        fun appendAscii(baseOffset: Int, text: String): Int {
            val raw = (text.ifBlank { "Saravi" } + "\u0000").toByteArray(Charsets.US_ASCII)
            return appendBytes(baseOffset, raw)
        }

        fun appendShorts(baseOffset: Int, values: IntArray): Int {
            val buf = ByteArray(values.size * 2)
            for (i in values.indices) writeU16(buf, i * 2, values[i])
            return appendBytes(baseOffset, buf)
        }

        fun appendLongs(baseOffset: Int, values: IntArray): Int {
            val buf = ByteArray(values.size * 4)
            for (i in values.indices) writeU32(buf, i * 4, values[i])
            return appendBytes(baseOffset, buf)
        }

        fun appendRationals(baseOffset: Int, numerators: IntArray, denominators: IntArray): Int {
            val buf = ByteArray(numerators.size * 8)
            for (i in numerators.indices) {
                writeU32(buf, i * 8, numerators[i])
                writeU32(buf, i * 8 + 4, denominators[i])
            }
            return appendBytes(baseOffset, buf)
        }
    }

    fun encodeLinearDng16(bitmap: Bitmap, make: String, model: String): ByteArray {
        val bos = ByteArrayOutputStream(min(bitmap.width * bitmap.height * 6 + 1024, 28_000_000))
        writeLinearDng16(bitmap, make, model, bos)
        return bos.toByteArray()
    }

    fun writeLinearDng16(bitmap: Bitmap, make: String, model: String, out: OutputStream) {
        val maxEdge = 2048
        val srcLong = maxOf(bitmap.width, bitmap.height).coerceAtLeast(1)
        val working: Bitmap
        val ownsWorking: Boolean
        if (srcLong > maxEdge) {
            val scale = maxEdge.toFloat() / srcLong.toFloat()
            val nw = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
            val nh = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
            working = Bitmap.createScaledBitmap(bitmap, nw, nh, true)
            ownsWorking = (working !== bitmap)
        } else {
            working = bitmap
            ownsWorking = false
        }

        try {
            val w = working.width
            val h = working.height
            val stripByteCount = w * h * 6

            val extBase = IFD_OFFSET + 2 + TAG_COUNT * 12 + 4
            val ext = ExternalBlock()

            val offBitsPerSample = ext.appendShorts(extBase, intArrayOf(16, 16, 16))
            val offMake = ext.appendAscii(extBase, make)
            val offModel = ext.appendAscii(extBase, model)
            val offSoftware = ext.appendAscii(extBase, "Saravi v3.1.0 Computational 16-bit Linear DNG")
            val offSampleFormat = ext.appendShorts(extBase, intArrayOf(1, 1, 1))
            val offUniqueModel = ext.appendAscii(extBase, "Saravi Computational LinearRaw")
            val offBlackLevel = ext.appendLongs(extBase, intArrayOf(0, 0, 0))
            val offWhiteLevel = ext.appendLongs(extBase, intArrayOf(65535, 65535, 65535))
            val offColorMatrix1 = ext.appendRationals(
                extBase,
                COLOR_MATRIX_1_NUMERATORS,
                IntArray(9) { MATRIX_DENOM }
            )
            val offAsShotNeutral = ext.appendRationals(
                extBase,
                intArrayOf(10000, 10000, 10000),
                intArrayOf(10000, 10000, 10000)
            )
            val offBaselineExp = ext.appendRationals(
                extBase,
                intArrayOf(0),
                intArrayOf(100)
            )
            ext.alignEven()
            val extBytes = ext.bos.toByteArray()
            val pixelDataOffset = extBase + extBytes.size

            val softwareAscii = "Saravi v3.1.0 Computational 16-bit Linear DNG\u0000".length
            val makeAscii = (make.ifBlank { "Saravi" } + "\u0000").length
            val modelAscii = (model.ifBlank { "Saravi" } + "\u0000").length
            val uniqueAscii = "Saravi Computational LinearRaw\u0000".length

            val entries = listOf(
                IfdEntry(TAG_NEW_SUBFILE_TYPE, TYPE_LONG, 1, 0),
                IfdEntry(TAG_IMAGE_WIDTH, TYPE_LONG, 1, w),
                IfdEntry(TAG_IMAGE_LENGTH, TYPE_LONG, 1, h),
                IfdEntry(TAG_BITS_PER_SAMPLE, TYPE_SHORT, 3, offBitsPerSample),
                IfdEntry(TAG_COMPRESSION, TYPE_SHORT, 1, 1),
                IfdEntry(TAG_PHOTOMETRIC, TYPE_SHORT, 1, 34892),
                IfdEntry(TAG_MAKE, TYPE_ASCII, makeAscii, offMake),
                IfdEntry(TAG_MODEL, TYPE_ASCII, modelAscii, offModel),
                IfdEntry(TAG_STRIP_OFFSETS, TYPE_LONG, 1, pixelDataOffset),
                IfdEntry(TAG_ORIENTATION, TYPE_SHORT, 1, 1),
                IfdEntry(TAG_SAMPLES_PER_PIXEL, TYPE_SHORT, 1, 3),
                IfdEntry(TAG_ROWS_PER_STRIP, TYPE_LONG, 1, h),
                IfdEntry(TAG_STRIP_BYTE_COUNTS, TYPE_LONG, 1, stripByteCount),
                IfdEntry(TAG_PLANAR_CONFIG, TYPE_SHORT, 1, 1),
                IfdEntry(TAG_SOFTWARE, TYPE_ASCII, softwareAscii, offSoftware),
                IfdEntry(TAG_SAMPLE_FORMAT, TYPE_SHORT, 3, offSampleFormat),
                IfdEntry(TAG_DNG_VERSION, TYPE_BYTE, 4, 0x00000401),          // [1, 4, 0, 0] little-endian
                IfdEntry(TAG_DNG_BACKWARD_VERSION, TYPE_BYTE, 4, 0x00000101), // [1, 1, 0, 0] little-endian
                IfdEntry(TAG_UNIQUE_CAMERA_MODEL, TYPE_ASCII, uniqueAscii, offUniqueModel),
                IfdEntry(TAG_BLACK_LEVEL, TYPE_LONG, 3, offBlackLevel),
                IfdEntry(TAG_WHITE_LEVEL, TYPE_LONG, 3, offWhiteLevel),
                IfdEntry(TAG_COLOR_MATRIX_1, TYPE_SRATIONAL, 9, offColorMatrix1),
                IfdEntry(TAG_AS_SHOT_NEUTRAL, TYPE_RATIONAL, 3, offAsShotNeutral),
                IfdEntry(TAG_BASELINE_EXPOSURE, TYPE_SRATIONAL, 1, offBaselineExp),
                IfdEntry(TAG_CALIBRATION_ILLUMINANT_1, TYPE_SHORT, 1, 21)     // D65
            )
            require(entries.size == TAG_COUNT) { "IFD entry count mismatch" }

            val header = ByteArray(extBase)
            header[0] = 'I'.code.toByte()
            header[1] = 'I'.code.toByte()
            writeU16(header, 2, TIFF_MAGIC)
            writeU32(header, 4, IFD_OFFSET)
            writeU16(header, 8, entries.size)
            var cursor = 10
            for (e in entries) {
                writeU16(header, cursor, e.tag)
                writeU16(header, cursor + 2, e.type)
                writeU32(header, cursor + 4, e.count)
                writeU32(header, cursor + 8, e.valueOrOffset)
                cursor += 12
            }
            writeU32(header, cursor, 0) // next IFD = 0

            val bos = if (out is BufferedOutputStream) out else BufferedOutputStream(out, 65536)
            bos.write(header)
            bos.write(extBytes)

            val argbRow = IntArray(w)
            val rawRow = ByteArray(w * 6)
            for (y in 0 until h) {
                working.getPixels(argbRow, 0, w, 0, y, w, 1)
                var di = 0
                for (x in 0 until w) {
                    val px = argbRow[x]
                    val r16 = SRGB_TO_LINEAR16[(px shr 16) and 0xFF]
                    val g16 = SRGB_TO_LINEAR16[(px shr 8) and 0xFF]
                    val b16 = SRGB_TO_LINEAR16[px and 0xFF]
                    rawRow[di] = (r16 and 0xFF).toByte()
                    rawRow[di + 1] = ((r16 shr 8) and 0xFF).toByte()
                    rawRow[di + 2] = (g16 and 0xFF).toByte()
                    rawRow[di + 3] = ((g16 shr 8) and 0xFF).toByte()
                    rawRow[di + 4] = (b16 and 0xFF).toByte()
                    rawRow[di + 5] = ((b16 shr 8) and 0xFF).toByte()
                    di += 6
                }
                bos.write(rawRow)
            }
            bos.flush()
        } finally {
            if (ownsWorking && !working.isRecycled) working.recycle()
        }
    }

    private fun writeU16(buf: ByteArray, offset: Int, v: Int) {
        buf[offset] = (v and 0xFF).toByte()
        buf[offset + 1] = ((v shr 8) and 0xFF).toByte()
    }

    private fun writeU32(buf: ByteArray, offset: Int, v: Int) {
        buf[offset] = (v and 0xFF).toByte()
        buf[offset + 1] = ((v shr 8) and 0xFF).toByte()
        buf[offset + 2] = ((v shr 16) and 0xFF).toByte()
        buf[offset + 3] = ((v shr 24) and 0xFF).toByte()
    }
}
