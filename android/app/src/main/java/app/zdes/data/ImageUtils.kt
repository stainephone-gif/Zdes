package app.zdes.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import java.io.ByteArrayOutputStream

object ImageUtils {
    // BitmapFactory treats 0 as 1 during decoding. Arithmetic here needs a positive divisor.
    internal fun decodeSample(longSide: Int): Int {
        require(longSide in 1..40000)
        var sample = 1
        while (longSide > 3200 * sample) sample *= 2
        return sample
    }

    fun fromGallery(context: android.content.Context, uri: android.net.Uri): ByteArray {
        val bytes = requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
            val buffer = ByteArray(8192)
            val out = ByteArrayOutputStream()
            while (true) {
                val count = input.read(buffer)
                if (count <= 0) break
                require(out.size() + count <= 16 * 1024 * 1024)
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        }
        val rotation = runCatching {
            val exif = android.media.ExifInterface(bytes.inputStream())
            when (exif.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                3 -> 180
                6 -> 90
                8 -> 270
                else -> 0
            }
        }.getOrDefault(0)
        return prepare(bytes, rotation)
    }

    fun prepare(bytes: ByteArray, rotation: Int): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val size = maxOf(bounds.outWidth, bounds.outHeight)
        require(bounds.outWidth > 0 && bounds.outHeight > 0)
        val options = BitmapFactory.Options().apply {
            inSampleSize = decodeSample(size)
        }
        val src = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
        val scale = minOf(1f, 1600f / maxOf(src.width, src.height))
        val transform = Matrix().apply {
            setScale(scale, scale)
            postRotate(rotation.toFloat())
        }
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, transform, true)
        if (out !== src) src.recycle()
        return try {
            ByteArrayOutputStream().use {
                check(out.compress(Bitmap.CompressFormat.JPEG, 85, it))
                it.toByteArray()
            }
        } finally {
            out.recycle()
        }
    }
}
