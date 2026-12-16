package app.zdes.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import java.io.ByteArrayOutputStream

object ImageUtils {
    fun prepare(bytes: ByteArray, rotation: Int): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val size = maxOf(bounds.outWidth, bounds.outHeight)
        val options = BitmapFactory.Options().apply {
            while (size / inSampleSize > 3200) inSampleSize *= 2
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
