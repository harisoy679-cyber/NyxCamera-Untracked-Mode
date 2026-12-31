package com.nyxcamera.untracked

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Estimates relative translation and rotation of the visible star field.
 * This is not an absolute compass: its accumulated transform must be anchored
 * by a known-star calibration and is reset whenever tracking is interrupted.
 */
internal class SkyVisualTracker {
    data class Motion(
        val shiftX: Float,
        val shiftY: Float,
        val rotationRadians: Float,
        val scale: Float,
        val inliers: Int,
        val reliable: Boolean
    )

    private data class Match(val x: Double, val y: Double, val u: Double, val v: Double)
    private var previous = emptyList<Pair<Float, Float>>()
    private var shiftX = 0.0
    private var shiftY = 0.0
    private var rotation = 0.0
    private var scale = 1.0
    private var missedFrames = 0
    private var hasLock = false

    @Synchronized
    fun reset() {
        previous = emptyList()
        shiftX = 0.0
        shiftY = 0.0
        rotation = 0.0
        scale = 1.0
        missedFrames = 0
        hasLock = false
    }

    private fun failed(inliers: Int): Motion {
        missedFrames++
        if (missedFrames > 3) hasLock = false
        return motion(inliers, hasLock && missedFrames <= 3)
    }

    private fun motion(inliers: Int, reliable: Boolean) =
        Motion(shiftX.toFloat(), shiftY.toFloat(), rotation.toFloat(), scale.toFloat(), inliers, reliable)

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    @Synchronized
    fun update(points: List<Pair<Float, Float>>): Motion {
        val current = points.filter { it.first.isFinite() && it.second.isFinite() }
            .distinctBy { (it.first * 10000).toInt() to (it.second * 10000).toInt() }
            .take(64)
        if (current.size < 7 || previous.size < 7) {
            previous = current
            return failed(0)
        }

        // Greedy one-to-one local correspondences with an ambiguity margin.
        val used = HashSet<Int>()
        val matches = ArrayList<Match>()
        for ((px, py) in previous) {
            var bestIndex = -1
            var best = 0.085
            var second = Double.POSITIVE_INFINITY
            for (i in current.indices) {
                if (i in used) continue
                val d = hypot((current[i].first - px).toDouble(), (current[i].second - py).toDouble())
                if (d < best) {
                    second = best
                    best = d
                    bestIndex = i
                } else if (d < second) second = d
            }
            if (bestIndex >= 0 && (second.isInfinite() || best < second * 0.88)) {
                used.add(bestIndex)
                val q = current[bestIndex]
                matches.add(Match(px.toDouble(), py.toDouble(), q.first.toDouble(), q.second.toDouble()))
            }
        }
        previous = current
        if (matches.size < 7) return failed(matches.size)

        // Fit a 2-D similarity transform (translation + rotation + small scale).
        // Refit after robust residual rejection to suppress clouds and false peaks.
        fun fit(data: List<Match>): DoubleArray? {
            if (data.size < 7) return null
            val mx = data.map { it.x }.average()
            val my = data.map { it.y }.average()
            val mu = data.map { it.u }.average()
            val mv = data.map { it.v }.average()
            var dot = 0.0
            var cross = 0.0
            var denom = 0.0
            for (p in data) {
                val x = p.x - mx; val y = p.y - my
                val u = p.u - mu; val v = p.v - mv
                dot += x * u + y * v
                cross += x * v - y * u
                denom += x * x + y * y
            }
            if (denom < 1e-8) return null
            val a = dot / denom
            val b = cross / denom
            val tx = mu - (a * mx - b * my)
            val ty = mv - (b * mx + a * my)
            return doubleArrayOf(a, b, tx, ty)
        }

        var inliers: List<Match> = matches
        var model = fit(inliers) ?: return failed(matches.size)
        repeat(2) {
            val residuals = inliers.map { p ->
                val ex = model[0] * p.x - model[1] * p.y + model[2] - p.u
                val ey = model[1] * p.x + model[0] * p.y + model[3] - p.v
                hypot(ex, ey)
            }
            val cutoff = maxOf(0.0035, median(residuals) * 2.4)
            inliers = inliers.filterIndexed { i, _ -> residuals[i] <= cutoff }
            if (inliers.size >= 7) model = fit(inliers) ?: return@repeat
        }
        if (inliers.size < 7 || inliers.size < matches.size * 0.55) return failed(inliers.size)

        val a = model[0]
        val b = model[1]
        val frameScale = sqrt(a * a + b * b)
        val frameRotation = atan2(b, a)
        val tx = model[2]
        val ty = model[3]
        if (!frameScale.isFinite() || !frameRotation.isFinite() || !tx.isFinite() || !ty.isFinite() ||
            frameScale !in 0.97..1.03 || abs(frameRotation) > Math.toRadians(8.0) ||
            abs(tx) > 0.10 || abs(ty) > 0.10) return failed(inliers.size)

        // Compose the frame transform around the preview centre.
        val c = cos(frameRotation)
        val s = sin(frameRotation)
        val oldX = shiftX
        val oldY = shiftY
        shiftX = frameScale * (c * oldX - s * oldY) + tx
        shiftY = frameScale * (s * oldX + c * oldY) + ty
        scale *= frameScale
        rotation += frameRotation
        if (!shiftX.isFinite() || !shiftY.isFinite() || abs(shiftX) > 0.45 || abs(shiftY) > 0.45 ||
            scale !in 0.75..1.33 || abs(rotation) > Math.toRadians(45.0)) {
            reset()
            previous = current
            return motion(inliers.size, false)
        }
        missedFrames = 0
        hasLock = true
        return motion(inliers.size, true)
    }
}
