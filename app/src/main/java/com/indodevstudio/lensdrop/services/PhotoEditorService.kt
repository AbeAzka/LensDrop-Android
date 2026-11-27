package com.indodevstudio.lensdrop.services

import android.graphics.*
import com.indodevstudio.lensdrop.models.PhotoEditSettings
import java.io.File
import java.io.FileOutputStream
import kotlin.math.min

class PhotoEditorService {

    fun renderPreview(sourcePath: String, settings: PhotoEditSettings, maxDim: Int = 1080): Bitmap {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(sourcePath, opts)

        var sampleSize = 1
        while (opts.outWidth / sampleSize > maxDim || opts.outHeight / sampleSize > maxDim) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val raw = BitmapFactory.decodeFile(sourcePath, decodeOpts)
            ?: throw IllegalArgumentException("Gagal membaca file gambar.")

        return applyEdits(raw, settings)
    }

    fun applyEditsToFile(sourcePath: String, destFile: File, settings: PhotoEditSettings) {
        val raw = BitmapFactory.decodeFile(sourcePath)
            ?: throw IllegalArgumentException("Gagal membuka gambar untuk render.")
        val edited = applyEdits(raw, settings)

        destFile.parentFile?.mkdirs()
        val format = if (destFile.extension.equals("png", true)) {
            Bitmap.CompressFormat.PNG
        } else {
            Bitmap.CompressFormat.JPEG
        }

        FileOutputStream(destFile).use { out ->
            edited.compress(format, settings.jpegQuality.coerceIn(70, 100), out)
        }
        edited.recycle()
    }

    private fun applyEdits(source: Bitmap, settings: PhotoEditSettings): Bitmap {
        // 1. Rotasi & Flip
        val matrix = Matrix().apply {
            if (settings.rotationDegrees != 0) postRotate(settings.rotationDegrees.toFloat())
            if (settings.flipHorizontal) postScale(-1f, 1f)
        }
        val transformed = if (!matrix.isIdentity) {
            Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true).also {
                if (it != source) source.recycle()
            }
        } else source

        // 2. Brightness, Contrast & Saturation
        val result = Bitmap.createBitmap(transformed.width, transformed.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)

        val satMatrix = ColorMatrix().apply { setSaturation(settings.saturation) }
        val c = settings.contrast
        val t = (1f - c) / 2f * 255f + (settings.brightness * 255f)

        val bcMatrix = ColorMatrix(
            floatArrayOf(
                c, 0f, 0f, 0f, t,
                0f, c, 0f, 0f, t,
                0f, 0f, c, 0f, t,
                0f, 0f, 0f, 1f, 0f
            )
        )
        satMatrix.postConcat(bcMatrix)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(satMatrix)
        }
        canvas.drawBitmap(transformed, 0f, 0f, paint)
        if (transformed != result) transformed.recycle()
        return result
    }
}