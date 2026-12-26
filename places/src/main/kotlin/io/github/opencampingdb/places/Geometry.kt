package io.github.opencampingdb.places

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

internal object Geometry {
    private const val EARTH_RADIUS_KM = 6371.0088
    private const val RADIAN = Math.PI / 180

    /** Great circle distance in kilometres. */
    fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val sinLat = sin((lat2 - lat1) * RADIAN / 2)
        val sinLon = sin((lon2 - lon1) * RADIAN / 2)
        val a = sinLat * sinLat + cos(lat1 * RADIAN) * cos(lat2 * RADIAN) * sinLon * sinLon
        return 2 * EARTH_RADIUS_KM * asin(min(1.0, sqrt(a)))
    }

    data class Box(val south: Double, val west: Double, val north: Double, val east: Double)

    /** The latitude and longitude boxes a circle fits in: two when it crosses longitude 180. */
    fun boxes(lat: Double, lon: Double, radiusKm: Double): List<Box> {
        // A little more than the radius, so rounding never drops a place on the edge: the exact distance decides.
        val angle = (radiusKm / EARTH_RADIUS_KM) * (1 + 1e-9) + 1e-12
        val south = max(-90.0, lat - angle / RADIAN)
        val north = min(90.0, lat + angle / RADIAN)
        // A circle over a pole, or one wide enough that its east and west edges meet, takes every longitude.
        val sinAngle = sin(min(angle, Math.PI / 2))
        val cosLat = cos(lat * RADIAN)
        if (south <= -90 || north >= 90 || angle >= Math.PI / 2 || sinAngle >= cosLat) return listOf(Box(south, -180.0, north, 180.0))
        val dLon = asin(sinAngle / cosLat) / RADIAN
        val west = lon - dLon
        val east = lon + dLon
        return when {
            west < -180 -> listOf(Box(south, west + 360, north, 180.0), Box(south, -180.0, north, east))
            east > 180 -> listOf(Box(south, west, north, 180.0), Box(south, -180.0, north, east - 360))
            else -> listOf(Box(south, west, north, east))
        }
    }
}
