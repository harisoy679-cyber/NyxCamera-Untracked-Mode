package com.nyxcamera.untracked

import android.content.Context
import android.graphics.*
import androidx.compose.ui.geometry.Offset

class ArtFigure(val bitmap: Bitmap, val src: FloatArray, val sky: List<Pair<Double, Double>>)

object SkyArt {
    /** Panggil di thread IO. Latar hitam dijadikan transparan. */
    fun load(context: Context): List<ArtFigure> = runCatching {
        context.assets.open("skyart/anchors.tsv").bufferedReader().readLines().mapNotNull { row ->
            runCatching {
                val c = row.split("\t")
                val options = BitmapFactory.Options().apply { inSampleSize = 2 }
                val source = context.assets.open("skyart/${c[0]}").use {
                    BitmapFactory.decodeStream(it, null, options)!!
                }
                val w = source.width
                val h = source.height
                val pixels = IntArray(w * h)
                source.getPixels(pixels, 0, w, 0, 0, w, h)
                for (i in pixels.indices) {
                    val p = pixels[i]
                    val light = (Color.red(p) + Color.green(p) + Color.blue(p)) / 3 * Color.alpha(p) / 255
                    pixels[i] = Color.argb(light, 150, 195, 255)
                }
                source.recycle()
                val sx = w / c[1].toFloat()
                val sy = h / c[2].toFloat()
                val src = FloatArray(6)
                val sky = (0..2).map { n ->
                    val o = 3 + n * 4
                    src[n * 2] = c[o].toFloat() * sx
                    src[n * 2 + 1] = c[o + 1].toFloat() * sy
                    c[o + 2].toDouble() to c[o + 3].toDouble()
                }
                ArtFigure(Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888), src, sky)
            }.getOrNull()
        }
    }.getOrDefault(emptyList())

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { alpha = 110 }

    /** project(ra, dec) mengembalikan posisi layar, juga untuk titik di luar layar. */
    fun draw(
        canvas: Canvas,
        figures: List<ArtFigure>,
        width: Float,
        height: Float,
        project: (Double, Double) -> Offset?
    ) {
        for (figure in figures) {
            val points = figure.sky.map { project(it.first, it.second) ?: return@map null }
            if (points.any { it == null }) continue
            val dst = FloatArray(6)
            points.forEachIndexed { i, p -> dst[i * 2] = p!!.x; dst[i * 2 + 1] = p.y }
            if (dst.any { kotlin.math.abs(it) > 5 * maxOf(width, height) }) continue
            val matrix = Matrix()
            if (!matrix.setPolyToPoly(figure.src, 0, dst, 0, 3)) continue
            val bounds = RectF(0f, 0f, figure.bitmap.width.toFloat(), figure.bitmap.height.toFloat())
            matrix.mapRect(bounds)
            if (bounds.intersects(0f, 0f, width, height)) canvas.drawBitmap(figure.bitmap, matrix, paint)
        }
    }
}
