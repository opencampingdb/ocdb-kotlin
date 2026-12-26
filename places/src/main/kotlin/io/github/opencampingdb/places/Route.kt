package io.github.opencampingdb.places

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A route as a line on the Earth, to find how far a place is from it and how far along.
 *
 * The JavaScript and Swift packages measure the same way, so an app finds the
 * same places on every platform. Keep the three in step.
 *
 * It is the route from `fromKm` on. It has no parts when it ends before that.
 */
internal class Route(points: List<Location>, withinKm: Double, fromKm: Double) {
    /** A point of the Earth's surface as a vector of length 1, or a direction. */
    private class Vector(val x: Double, val y: Double, val z: Double) {
        constructor(at: Location) : this(cos(at.lat * RADIAN) * cos(at.lon * RADIAN), cos(at.lat * RADIAN) * sin(at.lon * RADIAN), sin(at.lat * RADIAN))

        val location get() = Location(atan2(z, sqrt(x * x + y * y)) / RADIAN, atan2(y, x) / RADIAN)
        val length get() = sqrt(dot(this))

        operator fun plus(b: Vector) = Vector(x + b.x, y + b.y, z + b.z)

        operator fun minus(b: Vector) = Vector(x - b.x, y - b.y, z - b.z)

        operator fun times(by: Double) = Vector(x * by, y * by, z * by)

        fun dot(b: Vector) = x * b.x + y * b.y + z * b.z

        fun cross(b: Vector) = Vector(y * b.z - z * b.y, z * b.x - x * b.z, x * b.y - y * b.x)

        /** The angle between two unit vectors, exact for points that are close too. */
        fun angleTo(b: Vector) = 2 * asin(min(1.0, (this - b).length / 2))

        /** The point `part` of the way to another, as an angle, along the great circle through both. */
        fun toward(b: Vector, part: Double): Vector {
            val plane = cross(b - this)
            val length = plane.length
            return if (length > 0) this * cos(part) + plane.cross(this) * (sin(part) / length) else this
        }
    }

    /** The part of a great circle between two points of the route. */
    private class Leg(
        val start: Vector,
        val stop: Vector,
        /** Square to the leg's plane and, in that plane, to `start`. Both zero for a leg of no length. */
        val normal: Vector,
        val ahead: Vector,
        val angle: Double,
        /** How far along the route the leg starts, as an angle. */
        val from: Double,
    )

    /** Legs near each other, and a circle that holds every place within the distance of any of them. */
    class Part(val centre: Location, val radiusKm: Double, val legs: IntRange)

    /** How far a place is from the route, and how far along the route the nearest point to it is. */
    class Nearest(val distanceKm: Double, val alongKm: Double) {
        /** Whether this, in a later part of the route, is nearer than one found before. */
        fun isNearerThan(before: Nearest) = distanceKm < before.distanceKm - SAME * Geometry.EARTH_RADIUS_KM
    }

    private val legs = ArrayList<Leg>()
    val parts = ArrayList<Part>()

    init {
        val ends = ArrayList<Vector>()
        var along = 0.0
        val from = fromKm / Geometry.EARTH_RADIUS_KM
        for (point in points) {
            val next = Vector(point)
            // Only the last point is kept until the route comes to `from`.
            var start = ends.lastOrNull()
            if (start != null) {
                var angle = start.angleTo(next)
                if (along < from) {
                    ends.clear()
                    if (along + angle < from) {
                        along += angle
                        ends += next
                        continue
                    }
                    start = start.toward(next, from - along)
                    angle -= from - along
                    along = from
                    ends += start
                }
                // More points on the same great circle. Between opposite points of the Earth there is no one great circle to cut.
                val count = ceil(angle * Geometry.EARTH_RADIUS_KM / STEP_KM).toInt()
                if (count > 1 && start.cross(next - start).length > 1e-9) {
                    for (i in 1 until count) ends += start.toward(next, angle * i / count)
                }
            }
            ends += next
        }
        // The end itself is on the route, whatever the rounding.
        if (along >= from - SAME) {
            // One point alone is a route too.
            if (ends.size == 1) ends += ends[0]
            cut(ends, along, withinKm)
        }
    }

    /** Makes the legs between the points, and the parts they fall in. */
    private fun cut(ends: List<Vector>, from: Double, withinKm: Double) {
        var along = from
        var first = 0
        var reach = 0.0
        fun endPart() {
            // A place near a leg is as near to one of its ends, or nearer by at most half the leg.
            parts += Part(ends[first].location, withinKm + reach + STEP_KM / 2, first until legs.size)
        }
        for (i in 1 until ends.size) {
            val start = ends[i - 1]
            val stop = ends[i]
            if (ends[first].angleTo(stop) * Geometry.EARTH_RADIUS_KM > max(STEP_KM, withinKm) && legs.size > first) {
                endPart()
                first = i - 1
                reach = 0.0
            }
            reach = max(reach, ends[first].angleTo(stop) * Geometry.EARTH_RADIUS_KM)
            // From the difference, which keeps its meaning for points a few centimetres apart.
            val plane = start.cross(stop - start)
            val length = plane.length
            val normal = if (length > 0) plane * (1 / length) else plane
            val angle = start.angleTo(stop)
            legs += Leg(start, stop, normal, normal.cross(start), angle, along)
            along += angle
        }
        endPart()
    }

    /** The nearest point of a part of the route to a place. Of points as near as each other, the first. */
    fun nearest(place: Location, part: Part): Nearest {
        val point = Vector(place)
        var distance = Double.POSITIVE_INFINITY
        var best = Double.POSITIVE_INFINITY
        var along = 0.0
        fun consider(one: Double, where: Double) {
            distance = min(distance, one)
            if (one < best - SAME) {
                best = one
                along = where
            }
        }
        for (i in part.legs) {
            val leg = legs[i]
            val away = point - leg.start
            // Too far away for any of the leg to be nearer.
            if (away.length - leg.angle > distance) continue
            consider(leg.start.angleTo(point), leg.from)
            val beside = atan2(away.dot(leg.ahead), point.dot(leg.start))
            if (beside > 0 && beside < leg.angle) consider(asin(min(1.0, abs(away.dot(leg.normal)))), leg.from + beside)
        }
        // The end of the last leg, which starts no other.
        val last = legs[part.legs.last]
        consider(last.stop.angleTo(point), last.from + last.angle)
        return Nearest(distance * Geometry.EARTH_RADIUS_KM, along * Geometry.EARTH_RADIUS_KM)
    }

    private companion object {
        const val RADIAN = Math.PI / 180

        /** Legs longer than this are cut, and parts reach about this far, or as far as is looked, so the circles stay small. */
        const val STEP_KM = 25.0

        /** About 6 mm, as an angle. Two points of the route this close to as near are as near as each other, whatever the rounding. */
        const val SAME = 1e-9
    }
}
