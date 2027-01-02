package com.nyxcamera.untracked

import kotlin.math.*

/**
 * Mencari azimut pusat kamera dari pola bintang. Ketinggian diambil dari akselerometer,
 * jadi yang tidak diketahui hanya azimut. Untuk portrait; kemiringan dikoreksi lewat rollDegrees.
 */
object SkyAzimuthSolver {
    private const val TOLERANCE = 3.0
    private const val MIN_MATCH = 3

    /** Kemiringan HP (0 = tegak), diisi dari akselerometer. */
    @Volatile var rollDegrees = 0f

    /** Titik preview (0..1) ke bidang proyeksi yang sudah diluruskan terhadap cakrawala. */
    private fun level(point: Pair<Float, Float>, halfW: Double, halfH: Double, roll: Double): Pair<Double, Double> {
        val x = (point.first - 0.5) * 2 * halfW
        val y = (0.5 - point.second) * 2 * halfH
        return (x * cos(roll) - y * sin(roll)) to (x * sin(roll) + y * cos(roll))
    }

    /** Satu bintang: null bila tidak ada atau lebih dari satu target cocok ketinggiannya. */
    fun solveSingle(
        point: Pair<Float, Float>,
        centerAltitude: Float,
        horizontalFov: Double,
        verticalFov: Double,
        targets: List<Pair<Double, Double>>
    ): Float? {
        val c = Math.toRadians(centerAltitude.toDouble())
        val (x, y) = level(
            point,
            tan(Math.toRadians(horizontalFov / 2)),
            tan(Math.toRadians(verticalFov / 2)),
            Math.toRadians(rollDegrees.toDouble())
        )
        val north = cos(c) - y * sin(c)
        val up = sin(c) + y * cos(c)
        val altitude = Math.toDegrees(asin(up / sqrt(x * x + north * north + up * up)))
        val star = targets.filter { abs(it.second - altitude) < TOLERANCE }.singleOrNull() ?: return null
        val relative = Math.toDegrees(atan2(x, north))
        return ((star.first - relative + 360.0) % 360.0).toFloat()
    }

    fun solve(
        points: List<Pair<Float, Float>>,
        centerAltitude: Float,
        horizontalFov: Double,
        verticalFov: Double,
        catalog: List<Pair<Double, Double>>
    ): Float? {
        if (points.size < MIN_MATCH) return null
        val sky = catalog.filter { it.second > 0.0 }
        val c = Math.toRadians(centerAltitude.toDouble())
        val halfW = tan(Math.toRadians(horizontalFov / 2))
        val halfH = tan(Math.toRadians(verticalFov / 2))
        val roll = Math.toRadians(rollDegrees.toDouble())
        val seen = points.take(12).map { point ->
            val (x, y) = level(point, halfW, halfH, roll)
            val north = cos(c) - y * sin(c)
            val up = sin(c) + y * cos(c)
            val length = sqrt(x * x + north * north + up * up)
            Math.toDegrees(atan2(x, north)) to Math.toDegrees(asin(up / length))
        }

        fun difference(a: Double, b: Double) = ((a - b + 540.0) % 360.0) - 180.0

        // Maksimum matching satu-ke-satu dengan augmenting path.
        fun score(center: Double): Int {
            val options = seen.map { (relative, altitude) ->
                sky.indices.filter { i ->
                    abs(sky[i].second - altitude) < TOLERANCE &&
                        abs(difference(sky[i].first, center + relative)) *
                            cos(Math.toRadians(altitude)) < TOLERANCE
                }
            }
            val owner = HashMap<Int, Int>()
            fun assign(point: Int, visited: HashSet<Int>): Boolean {
                for (star in options[point]) {
                    if (!visited.add(star)) continue
                    val other = owner[star]
                    if (other == null || assign(other, visited)) {
                        owner[star] = point
                        return true
                    }
                }
                return false
            }
            return seen.indices.count { assign(it, HashSet()) }
        }

        val candidates = ArrayList<Pair<Double, Int>>()
        for ((relative, altitude) in seen) for (star in sky) {
            if (abs(star.second - altitude) >= TOLERANCE) continue
            val center = (star.first - relative + 360.0) % 360.0
            candidates.add(center to score(center))
        }
        val best = candidates.maxByOrNull { it.second } ?: return null
        if (best.second < MIN_MATCH) return null
        val ambiguous = candidates.any {
            it.second >= best.second && abs(difference(it.first, best.first)) > 10.0
        }
        return if (ambiguous) null else best.first.toFloat()
    }

    /** Pola tiga bintang, lalu fallback satu bintang dengan validasi katalog terang. */
    fun find(
        detected: List<Pair<Float, Float>>,
        centerAltitude: Float,
        horizontalFov: Double,
        verticalFov: Double,
        now: Long,
        latitude: Double,
        longitude: Double,
        chosen: String? = null
    ): Float? {
        val stars = com.nyxcamera.untracked.sky.SkyCatalog.stars
        fun positions(list: List<com.nyxcamera.untracked.sky.SkyPoint>) = list.map {
            com.nyxcamera.untracked.sky.SkyCatalog.horizontal(it, now, latitude, longitude)
        }
        solve(
            detected, centerAltitude, horizontalFov, verticalFov,
            positions(stars.filter { it.magnitude <= 3.0 })
        )?.let { return it }

        val point = detected.firstOrNull() ?: return null
        if (chosen != null) return solveSingle(
            point, centerAltitude, horizontalFov, verticalFov,
            positions(stars.filter { it.name == chosen })
        )
        val single = solveSingle(
            point, centerAltitude, horizontalFov, verticalFov,
            positions(stars.filter { it.name == "Sirius" || it.name == "Betelgeuse" })
        ) ?: return null
        val check = solveSingle(
            point, centerAltitude, horizontalFov, verticalFov,
            positions(stars.filter { it.magnitude <= 1.0 })
        ) ?: return null
        return if (abs((single - check + 540f) % 360f - 180f) < 0.1f) single else null
    }
}
