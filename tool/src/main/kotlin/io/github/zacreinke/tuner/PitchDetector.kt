package io.github.zacreinke.tuner

import kotlin.math.sqrt

/**
 * Monophonic pitch detector using the McLeod Pitch Method (MPM): a normalized
 * square-difference function (NSDF) with peak-picking and parabolic
 * interpolation. This is robust against octave errors for plucked strings,
 * where the fundamental is strong.
 *
 * Pure Kotlin (no Android) so it can be unit-tested against synthetic tones.
 *
 * @param sampleRate audio sample rate in Hz
 * @param minFrequency lowest pitch to look for (Hz) — 60 Hz sits comfortably
 *   below a drop-tuned low E (~73 Hz) / standard low E (82.4 Hz)
 * @param maxFrequency highest pitch to look for (Hz) — 500 Hz covers a high E
 *   fretted well up the neck
 * @param rmsThreshold minimum signal RMS (0..1) before we bother analyzing;
 *   gates out silence/room noise. Calibrated against the *unprocessed* mic,
 *   which applies no automatic gain: a plucked string measures ~5e-3 where the
 *   idle noise floor sits near 5e-4. The clarity gate below is what actually
 *   rejects noise, so this only needs to clear the noise floor — set it too
 *   high and quiet strings are silently discarded.
 * @param clarityThreshold minimum NSDF peak value (0..1) to accept a pitch;
 *   a clean tone peaks near 1.0
 */
class PitchDetector(
    private val sampleRate: Double,
    private val minFrequency: Double = 60.0,
    private val maxFrequency: Double = 500.0,
    private val rmsThreshold: Double = 0.0015,
    private val clarityThreshold: Double = 0.6,
) {
    /** Fraction of the strongest peak a candidate must reach to be chosen. */
    private val peakPickRatio = 0.9

    /**
     * @return the detected fundamental frequency in Hz, or null if the frame is
     *   too quiet or has no clear pitch.
     */
    fun detect(samples: FloatArray): Double? {
        val n = samples.size
        if (n < 2) return null

        // Silence gate.
        var energy = 0.0
        for (s in samples) energy += s.toDouble() * s
        val rms = sqrt(energy / n)
        if (rms < rmsThreshold) return null

        val minLag = (sampleRate / maxFrequency).toInt().coerceAtLeast(1)
        val maxLag = (sampleRate / minFrequency).toInt().coerceAtMost(n - 1)
        if (maxLag <= minLag) return null

        // NSDF: n'(tau) = 2 * sum(x[i]*x[i+tau]) / sum(x[i]^2 + x[i+tau]^2)
        val nsdf = DoubleArray(maxLag + 1)
        for (tau in minLag..maxLag) {
            var acf = 0.0
            var norm = 0.0
            val limit = n - tau
            for (i in 0 until limit) {
                val a = samples[i].toDouble()
                val b = samples[i + tau].toDouble()
                acf += a * b
                norm += a * a + b * b
            }
            nsdf[tau] = if (norm > 0.0) 2.0 * acf / norm else 0.0
        }

        // Collect the maximum of each positive lobe ("key maxima").
        val maxima = ArrayList<Int>()
        var inPositive = false
        var bestTau = -1
        var bestVal = Double.NEGATIVE_INFINITY
        for (tau in minLag..maxLag) {
            val v = nsdf[tau]
            if (v > 0.0) {
                inPositive = true
                if (v > bestVal) {
                    bestVal = v
                    bestTau = tau
                }
            } else if (inPositive) {
                if (bestTau >= 0) maxima.add(bestTau)
                inPositive = false
                bestTau = -1
                bestVal = Double.NEGATIVE_INFINITY
            }
        }
        if (inPositive && bestTau >= 0) maxima.add(bestTau)
        if (maxima.isEmpty()) return null

        // Pick the first key maximum that reaches peakPickRatio of the strongest.
        // Choosing the *first* (lowest lag → highest frequency period... actually
        // lowest lag = shortest period) qualifying peak avoids sub-octave errors.
        val globalMax = maxima.maxOf { nsdf[it] }
        if (globalMax < clarityThreshold) return null
        val threshold = peakPickRatio * globalMax
        val chosen = maxima.first { nsdf[it] >= threshold }

        val refinedLag = parabolicPeak(nsdf, chosen)
        if (refinedLag <= 0.0) return null
        return sampleRate / refinedLag
    }

    /** Parabolic interpolation around index [i] for a sub-sample peak position. */
    private fun parabolicPeak(a: DoubleArray, i: Int): Double {
        if (i <= 0 || i >= a.size - 1) return i.toDouble()
        val x0 = a[i - 1]
        val x1 = a[i]
        val x2 = a[i + 1]
        val denom = x0 - 2.0 * x1 + x2
        if (denom == 0.0) return i.toDouble()
        val delta = 0.5 * (x0 - x2) / denom
        return i + delta
    }
}
