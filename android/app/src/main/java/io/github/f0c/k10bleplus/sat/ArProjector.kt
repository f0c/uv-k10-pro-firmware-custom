package io.github.f0c.k10bleplus.sat

import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin

/**
 * A direction in the sky to a point of the camera's picture. [r]: Android's rotation matrix (device to world, x east,
 * y magnetic north, z up); [declination]: magnetic north east of true north; [turn]: how far the screen is turned, 0 to 3.
 */
class ArProjector(private val r: FloatArray, private val declination: Double, private val turn: Int, private val w: Float, private val h: Float, private val focal: Float) {
    /** To the right and to the top of the screen, and out of it. */
    private fun axes(az: Double, el: Double): DoubleArray {
        val a = (az - declination) * PI / 180; val e = el * PI / 180
        val x = cos(e) * sin(a); val y = cos(e) * cos(a); val z = sin(e)
        val d = DoubleArray(3) { r[it] * x + r[3 + it] * y + r[6 + it] * z }
        return when (turn) { 1 -> doubleArrayOf(-d[1], d[0], d[2]); 2 -> doubleArrayOf(-d[0], -d[1], d[2]); 3 -> doubleArrayOf(d[1], -d[0], d[2]); else -> d }
    }
    /** null: not in front of the camera. */
    fun point(az: Double, el: Double): Pair<Float, Float>? {
        val d = axes(az, el)
        if (d[2] > -0.02) return null
        return w / 2 + focal * (d[0] / -d[2]).toFloat() to h / 2 - focal * (d[1] / -d[2]).toFloat()
    }
    /** Which way to turn, on the screen (y down). */
    fun way(az: Double, el: Double): Pair<Float, Float> { val d = axes(az, el); return d[0].toFloat() to -d[1].toFloat() }
    fun off(az: Double, el: Double): Double = acos((-axes(az, el)[2]).coerceIn(-1.0, 1.0)) * 180 / PI
}
