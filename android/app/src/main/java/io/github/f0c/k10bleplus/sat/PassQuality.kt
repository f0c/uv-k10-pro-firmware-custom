package io.github.f0c.k10bleplus.sat

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Satellite pass quality grading ported from iOS PassQuality.swift.
 */
data class PassQuality(
    val aboveSec: Double = 0.0,
    val usableSec: Double = 0.0,
    val peakElDeg: Double = 0.0
) {
    enum class Grade(val rank: Int) {
        POOR(0), FAIR(1), GOOD(2), EXCELLENT(3)
    }

    val grade: Grade
        get() = when {
            peakElDeg >= 45.0 && usableSec >= 300.0 -> Grade.EXCELLENT
            peakElDeg >= 25.0 && usableSec >= 180.0 -> Grade.GOOD
            usableSec >= 60.0 -> Grade.FAIR
            else -> Grade.POOR
        }

    val usableMinutes: Int get() = (usableSec / 60.0).roundToInt()

    companion object {
        const val USABLE_EL_DEG = 10.0

        fun rate(v: Terrain.Visibility): PassQuality =
            PassQuality(v.aboveSec, v.samples.count { it.visible && it.el >= USABLE_EL_DEG } * v.stepSec, v.samples.filter { it.visible }.maxOfOrNull { it.el } ?: 0.0)

        /** With the hills around the place: only what stands above them counts. */
        fun rate(pass: SatellitePass, obsLat: Double, obsLon: Double, horizon: Terrain.Horizon?): PassQuality =
            if (horizon == null) rate(pass, obsLat, obsLon)
            else rate(Terrain.visibility(pass.aosMs, pass.losMs, horizon) { t -> SatelliteEngine.lookAngle(pass.satellite, t, obsLat, obsLon)?.let { it.azimuthDeg to it.elevationDeg } })

        fun rate(pass: SatellitePass, obsLat: Double, obsLon: Double): PassQuality {
            val stepMs = 15_000L
            var above = 0.0
            var usable = 0.0
            var peak = pass.maxElevationDeg
            var t = pass.aosMs
            while (t <= pass.losMs) {
                val la = SatelliteEngine.lookAngle(pass.satellite, t, obsLat, obsLon)
                if (la != null && la.elevationDeg >= 0.0) {
                    above += stepMs / 1000.0
                    peak = max(peak, la.elevationDeg)
                    if (la.elevationDeg >= USABLE_EL_DEG) {
                        usable += stepMs / 1000.0
                    }
                }
                t += stepMs
            }
            return PassQuality(above, usable, peak)
        }
    }
}
