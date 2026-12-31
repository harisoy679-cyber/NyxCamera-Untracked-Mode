package com.nyxcamera.untracked.sky

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.*

data class SkyPoint(val name: String, val raHours: Double, val decDegrees: Double, val magnitude: Double)
data class SkyConstellation(val name: String, val segments: List<Pair<String, String>>)

object SkyCatalog {
    // Bright-star navigation subset; J2000 coordinates, suitable for an initial
    // naked-eye guide. This is not a full precision astrometric catalogue.
    val stars = listOf(
        SkyPoint("Sirius",6.7525,-16.7161,-1.46), SkyPoint("Canopus",6.3992,-52.6957,-0.74),
        SkyPoint("Arcturus",14.261,19.1825,-0.05), SkyPoint("Vega",18.6156,38.7837,0.03),
        SkyPoint("Capella",5.2782,45.998,0.08), SkyPoint("Rigel",5.2423,-8.2016,0.13),
        SkyPoint("Procyon",7.655,5.225,0.34), SkyPoint("Betelgeuse",5.9195,7.4071,0.42),
        SkyPoint("Achernar",1.6286,-57.2367,0.46), SkyPoint("Hadar",14.0637,-60.373,0.61),
        SkyPoint("Altair",19.8464,8.8683,0.77), SkyPoint("Acrux",12.4433,-63.0991,0.76),
        SkyPoint("Aldebaran",4.5987,16.5093,0.85), SkyPoint("Antares",16.4901,-26.432,1.06),
        SkyPoint("Spica",13.4199,-11.1614,0.98), SkyPoint("Pollux",7.7553,28.0262,1.14),
        SkyPoint("Fomalhaut",22.9608,-29.6222,1.16), SkyPoint("Deneb",20.6905,45.2803,1.25),
        SkyPoint("Regulus",10.1395,11.9672,1.35), SkyPoint("Castor",7.5767,31.8883,1.58),
        SkyPoint("Bellatrix",5.4189,6.3497,1.64), SkyPoint("Alnilam",5.6036,-1.2019,1.69),
        SkyPoint("Alnitak",5.6793,-1.9426,1.74), SkyPoint("Mintaka",5.5334,-0.2991,2.23),
        SkyPoint("Polaris",2.5303,89.2641,1.98), SkyPoint("Dubhe",11.0621,61.7508,1.79),
        SkyPoint("Merak",11.0307,56.3824,2.37), SkyPoint("Mizar",13.3987,54.9254,2.23),
        SkyPoint("Alkaid",13.7923,49.3133,1.86),
        SkyPoint("Saiph",5.7959,-9.6696,2.06), SkyPoint("Meissa",5.5856,9.9342,3.39),
        SkyPoint("Phecda",11.8972,53.6948,2.44), SkyPoint("Megrez",12.2571,57.0326,3.31),
        SkyPoint("Alioth",12.9005,55.9598,1.76), SkyPoint("Sadr",20.3705,40.2567,2.23),
        SkyPoint("Gienah",20.7702,33.9703,2.46), SkyPoint("Albireo",19.512,27.9597,3.05),
        SkyPoint("Caph",0.1529,59.1498,2.27), SkyPoint("Schedar",0.6751,56.5373,2.24),
        SkyPoint("Gamma Cas",0.9451,60.7167,2.47), SkyPoint("Ruchbah",1.4303,60.2353,2.68),
        SkyPoint("Segin",1.9066,63.67,3.35), SkyPoint("Gacrux",12.5194,-57.1132,1.63), SkyPoint("Mimosa",12.7953,-59.6888,1.25),
        SkyPoint("Dschubba",16.0056,-22.6217,2.32), SkyPoint("Shaula",17.5601,-37.1038,1.62),
        SkyPoint("Sargas",17.6219,-42.9978,1.86), SkyPoint("Denebola",11.8177,14.5721,2.14),
        SkyPoint("Chertan",11.2373,15.4296,3.34), SkyPoint("Zosma",11.2351,20.5237,2.56)
    )

    // Stick-figure segments use catalogue star names; no decorative fixed artwork.
    val constellations = listOf(
        SkyConstellation("Orion", listOf(
            "Betelgeuse" to "Bellatrix", "Bellatrix" to "Mintaka",
            "Mintaka" to "Alnilam", "Alnilam" to "Alnitak",
            "Alnitak" to "Saiph", "Saiph" to "Rigel",
            "Rigel" to "Mintaka", "Betelgeuse" to "Alnitak",
            "Betelgeuse" to "Meissa"
        )),
        SkyConstellation("Ursa Major", listOf(
            "Dubhe" to "Merak", "Merak" to "Phecda", "Phecda" to "Megrez",
            "Megrez" to "Alioth", "Alioth" to "Mizar", "Mizar" to "Alkaid",
            "Megrez" to "Dubhe"
        )),
        SkyConstellation("Crux", listOf(
            "Acrux" to "Gacrux", "Gacrux" to "Mimosa", "Mimosa" to "Acrux",
            "Gacrux" to "Hadar"
        )),
        SkyConstellation("Cygnus", listOf(
            "Deneb" to "Sadr", "Sadr" to "Albireo", "Sadr" to "Gienah"
        )),
        SkyConstellation("Cassiopeia", listOf(
            "Caph" to "Schedar", "Schedar" to "Gamma Cas",
            "Gamma Cas" to "Ruchbah", "Ruchbah" to "Segin"
        )),
        SkyConstellation("Scorpius", listOf(
            "Antares" to "Dschubba", "Dschubba" to "Shaula", "Shaula" to "Sargas"
        )),
        SkyConstellation("Leo", listOf(
            "Regulus" to "Denebola", "Denebola" to "Zosma",
            "Zosma" to "Chertan", "Chertan" to "Regulus"
        ))
    )

    fun siderealDegrees(epochMillis: Long, longitudeDegrees: Double): Double {
        val jd = epochMillis / 86400000.0 + 2440587.5
        val d = jd - 2451545.0
        val gmst = 280.46061837 + 360.98564736629 * d
        return ((gmst + longitudeDegrees) % 360.0 + 360.0) % 360.0
    }

    fun horizontal(point: SkyPoint, epochMillis: Long, latitude: Double, longitude: Double): Pair<Double,Double> =
        horizontal(point.raHours, point.decDegrees, epochMillis, latitude, longitude)

    /**
     * Convert J2000 equatorial coordinates to the mean equator/equinox of date.
     * The star catalogue and the 88-constellation stick figures are both J2000.
     * Applying precession keeps the overlay registered as years pass instead of
     * treating those coordinates as if they were fixed to the current sky frame.
     */
    private fun precessJ2000(raHours: Double, decDegrees: Double, epochMillis: Long): Pair<Double, Double> {
        val jd = epochMillis / 86400000.0 + 2440587.5
        val t = (jd - 2451545.0) / 36525.0
        val arcsecToRad = Math.PI / (180.0 * 3600.0)
        val zeta = (2306.2181 * t + 0.30188 * t * t + 0.017998 * t * t * t) * arcsecToRad
        val z = (2306.2181 * t + 1.09468 * t * t + 0.018203 * t * t * t) * arcsecToRad
        val theta = (2004.3109 * t - 0.42665 * t * t - 0.041833 * t * t * t) * arcsecToRad
        val ra = Math.toRadians(raHours * 15.0)
        val dec = Math.toRadians(decDegrees)
        val a = cos(dec) * sin(ra + zeta)
        val b = cos(theta) * cos(dec) * cos(ra + zeta) - sin(theta) * sin(dec)
        val c = sin(theta) * cos(dec) * cos(ra + zeta) + cos(theta) * sin(dec)
        val outRa = (atan2(a, b) + z + 2.0 * Math.PI) % (2.0 * Math.PI)
        val outDec = asin(c.coerceIn(-1.0, 1.0))
        return (Math.toDegrees(outRa) / 15.0) to Math.toDegrees(outDec)
    }

    fun horizontal(raHours: Double, decDegrees: Double, epochMillis: Long, latitude: Double, longitude: Double): Pair<Double,Double> {
        val (dateRaHours, dateDecDegrees) = precessJ2000(raHours, decDegrees, epochMillis)
        val lst = siderealDegrees(epochMillis, longitude) / 15.0
        val ha = Math.toRadians((lst - dateRaHours) * 15.0)
        val dec = Math.toRadians(dateDecDegrees)
        val lat = Math.toRadians(latitude)
        val sinAlt = sin(dec)*sin(lat) + cos(dec)*cos(lat)*cos(ha)
        val alt = asin(sinAlt.coerceIn(-1.0,1.0))
        val az = atan2(-sin(ha)*cos(dec), sin(dec)*cos(lat)-cos(dec)*sin(lat)*cos(ha))
        return Pair((Math.toDegrees(az)+360.0)%360.0, Math.toDegrees(alt))
    }
}
