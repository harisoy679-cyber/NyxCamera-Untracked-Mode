package com.nyxcamera.untracked

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Relative star-field motion estimator for devices without an absolute compass.
 *
 * Coordinates are normalized to the preview. It deliberately reports no motion
 * when too few unique, spatially consistent stars can be matched; it never
 * fabricates an absolute azimuth. The accumulated shift is relative to the
 * first accepted preview frame and must be anchored by the user's known-star
 * optical calibration.
 */
internal class SkyVisualTracker {
    data class Motion(val shiftX: Float, val shiftY: Float, val inliers: Int, val reliable: Boolean)

    private var previous = emptyList<Pair<Float, Float>>()
    private var shiftX = 0f
    private var shiftY = 0f

    @Synchronized
    fun reset() {
        previous = emptyList()
        shiftX = 0f
        shiftY = 0f
    }

    @Synchronized
    fun update(points: List<Pair<Float, Float>>): Motion {
        if (points.size < 5) {
            previous = points
            return Motion(shiftX, shiftY, 0, false)
        }
        if (previous.size < 5) {
            previous = points
            return Motion(shiftX, shiftY, 0, false)
        }

        // Greedy one-to-one nearest-neighbour matches. The short frame interval
        // makes a bounded local search appropriate; ambiguous matches are dropped.
        data class Match(val dx: Float, val dy: Float, val distance: Float)
        val used = HashSet<Int>()
        val matches = ArrayList<Match>()
        for ((px, py) in previous) {
            var bestIndex = -1
            var best = 0.075f
            var second = Float.MAX_VALUE
            for (i in points.indices) {
                if (i in used) continue
                val d = hypot(points[i].first - px, points[i].second - py)
                if (d < best) {
                    second = best
                    best = d
                    bestIndex = i
                } else if (d < second) second = d
            }
            if (bestIndex >= 0 && (second == Float.MAX_VALUE || best < second * 0.82f)) {
                used.add(bestIndex)
                matches.add(Match(points[bestIndex].first - px, points[bestIndex].second - py, best))
            }
        }
        previous = points
        if (matches.size < 5) return Motion(shiftX, shiftY, matches.size, false)

        fun median(values: List<Float>): Float {
            val sorted = values.sorted()
            return sorted[sorted.size / 2]
        }
        val mx = median(matches.map { it.dx })
        val my = median(matches.map { it.dy })
        val residuals = matches.map { hypot(it.dx - mx, it.dy - my) }
        val cutoff = maxOf(0.004f, median(residuals) * 2.5f)
        val inliers = matches.filter { hypot(it.dx - mx, it.dy - my) <= cutoff }
        if (inliers.size < 5 || inliers.size < matches.size * 0.45f)
            return Motion(shiftX, shiftY, inliers.size, false)

        val dx = median(inliers.map { it.dx })
        val dy = median(inliers.map { it.dy })
        // Reject implausible jumps caused by clouds, exposure flicker or mismatches.
        if (!dx.isFinite() || !dy.isFinite() || abs(dx) > 0.12f || abs(dy) > 0.12f)
            return Motion(shiftX, shiftY, inliers.size, false)

        shiftX += dx
        shiftY += dy
        return Motion(shiftX, shiftY, inliers.size, true)
    }
}
