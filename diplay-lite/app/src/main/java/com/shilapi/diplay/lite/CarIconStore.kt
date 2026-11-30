package com.shilapi.diplay.lite

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.shilapi.xcertplay.airplay.AirPlayIcon
import java.io.File
import java.io.FileOutputStream

object CarIconStore {

    private const val NAME = "car_icon.png"
    private const val SIZE = 256
    private const val MAX_INPUT = 1024
    private val PNG_SIGNATURE =
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    fun file(context: Context): File = File(context.filesDir, NAME)

    fun has(context: Context): Boolean = file(context).isFile

    fun isPng(bytes: ByteArray): Boolean {
        if (bytes.size < PNG_SIGNATURE.size) return false
        for (i in PNG_SIGNATURE.indices) {
            if (bytes[i] != PNG_SIGNATURE[i]) return false
        }
        return true
    }

    fun save(context: Context, bytes: ByteArray): Boolean {
        if (!isPng(bytes)) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0 || w != h || w > MAX_INPUT) return false
        val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, null) ?: return false
        val scaled = if (w == SIZE && h == SIZE) src else Bitmap.createScaledBitmap(src, SIZE, SIZE, true)
        return try {
            val tmp = File(context.filesDir, "$NAME.tmp")
            FileOutputStream(tmp).use { out -> scaled.compress(Bitmap.CompressFormat.PNG, 100, out) }
            val dst = file(context)
            if (dst.exists()) dst.delete()
            tmp.renameTo(dst)
        } catch (_: Exception) {
            false
        } finally {
            if (scaled !== src) scaled.recycle()
            src.recycle()
        }
    }

    fun clear(context: Context) {
        file(context).delete()
    }

    fun loadPreview(context: Context, targetPx: Int): Bitmap? {
        val f = file(context)
        if (!f.isFile) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.absolutePath, bounds)
            if (bounds.outWidth <= 0) return null
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= targetPx) sample *= 2
            BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (_: Exception) {
            null
        }
    }

    fun loadIcon(context: Context): AirPlayIcon? {
        val f = file(context)
        if (!f.isFile) return null
        return try {
            val bytes = f.readBytes()
            if (!isPng(bytes)) null else AirPlayIcon(widthPixels = SIZE, heightPixels = SIZE, data = bytes)
        } catch (_: Exception) {
            null
        }
    }
}
