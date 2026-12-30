package com.nyxcamera.untracked.sky

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.*

data class SkyPoint(val name: String, val raHours: Double, val decDegrees: Double, val magnitude: Double)

object SkyCatalog {
    // Bright-star navigation subset; J2000 coordinates, suitable for an initial
    // naked-eye guide. This is not a full precision astrometric catalogue.
    val stars = listOf(
        SkyPoint("Sirius",6.7525,-16.7161,-1.46), SkyPoint("Canopus",6.3992,-52.6957,-0.74),
        SkyPoint("Arcturus",14.261,19.1825,-0.05), SkyPoint("Vega",18.6156,38.7837,0.03),
        SkyPoint("Capella",5.2782,45.998,0.08), SkyPoint("Rigel",5.2423,-8.2016,0.13),
        SkyPoint("Procyon",7.655,-5.225,0.34), SkyPoint("Betelgeuse",5.9195,7.4071,0.42),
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
        SkyPoint("Alioth",12.9005,55.9598,1.76), SkyPoint("Alkaid",13.7923,49.3133,1.86)
    )

    fun siderealDegrees(epochMillis: Long, longitudeDegrees: Double): Double {
        val jd = epochMillis / 86400000.0 + 2440587.5
        val d = jd - 2451545.0
        val gmst = 280.46061837 + 360.98564736629 * d
        return ((gmst + longitudeDegrees) % 360.0 + 360.0) % 360.0
    }

    fun horizontal(point: SkyPoint, epochMillis: Long, latitude: Double, longitude: Double): Pair<Double,Double> {
        val lst = siderealDegrees(epochMillis, longitude) / 15.0
        val ha = Math.toRadians((lst - point.raHours) * 15.0)
        val dec = Math.toRadians(point.decDegrees)
        val lat = Math.toRadians(latitude)
        val sinAlt = sin(dec)*sin(lat) + cos(dec)*cos(lat)*cos(ha)
        val alt = asin(sinAlt.coerceIn(-1.0,1.0))
        val az = atan2(-sin(ha)*cos(dec), sin(dec)*cos(lat)-cos(dec)*sin(lat)*cos(ha))
        return Pair((Math.toDegrees(az)+360.0)%360.0, Math.toDegrees(alt))
    }
}
