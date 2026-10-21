package io.github.zacreinke.tuner

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TunerDspTest {

    private val sampleRate = 44100.0
    private val frame = 4096

    /** Synthesize a tone: fundamental plus a couple of decaying harmonics to
     *  loosely mimic a plucked string (and to make sure we don't octave-error). */
    private fun tone(
        frequency: Double,
        n: Int = frame,
        harmonics: List<Double> = listOf(1.0, 0.5, 0.25),
        amplitude: Float = 0.6f,
    ): FloatArray {
        val out = FloatArray(n)
        for (i in 0 until n) {
            var v = 0.0
            for ((h, gain) in harmonics.withIndex()) {
                v += gain * sin(2.0 * PI * frequency * (h + 1) * i / sampleRate)
            }
            out[i] = (amplitude * v / harmonics.sum()).toFloat()
        }
        return out
    }

    private fun centsBetween(a: Double, b: Double): Double =
        1200.0 * kotlin.math.ln(a / b) / kotlin.math.ln(2.0)

    @Test
    fun `detects each open guitar string within 3 cents`() {
        val detector = PitchDetector(sampleRate)
        for (string in TunerMath.GuitarString.entries) {
            val f = string.frequency
            val detected = detector.detect(tone(f))
            assertNotNull(detected, "no pitch detected for ${string.displayName} (${f} Hz)")
            val err = abs(centsBetween(detected, f))
            assertTrue(err < 3.0, "${string.displayName}: expected $f Hz, got $detected Hz ($err cents off)")
        }
    }

    @Test
    fun `silence produces no reading`() {
        val detector = PitchDetector(sampleRate)
        assertNull(detector.detect(FloatArray(frame)))
    }

    @Test
    fun `analyze maps reference pitches to the right note`() {
        val a4 = TunerMath.analyze(440.0)
        assertEquals("A", a4.noteName)
        assertEquals(4, a4.octave)
        assertEquals(0, a4.cents)

        val e2 = TunerMath.analyze(TunerMath.GuitarString.E2.frequency)
        assertEquals("E", e2.noteName)
        assertEquals(2, e2.octave)
        assertEquals(TunerMath.GuitarString.E2, e2.nearestString)
    }

    @Test
    fun `analyze reports flat and sharp offsets`() {
        // 15 cents sharp of A4.
        val sharp = TunerMath.analyze(440.0 * Math.pow(2.0, 15.0 / 1200.0))
        assertEquals("A", sharp.noteName)
        assertTrue(sharp.cents in 13..17, "expected ~+15 cents, got ${sharp.cents}")
        assertTrue(!sharp.inTune)

        // 15 cents flat of A4.
        val flat = TunerMath.analyze(440.0 * Math.pow(2.0, -15.0 / 1200.0))
        assertTrue(flat.cents in -17..-13, "expected ~-15 cents, got ${flat.cents}")

        // Dead on is "in tune".
        assertTrue(TunerMath.analyze(440.0).inTune)
    }

    @Test
    fun `detects a mistuned string as the right note but off-center`() {
        val detector = PitchDetector(sampleRate)
        // Low E, 20 cents flat.
        val target = TunerMath.GuitarString.E2.frequency
        val flatFreq = target * Math.pow(2.0, -20.0 / 1200.0)
        val detected = detector.detect(tone(flatFreq))
        assertNotNull(detected)
        val reading = TunerMath.analyze(detected)
        assertEquals("E", reading.noteName)
        assertEquals(2, reading.octave)
        assertTrue(reading.cents < -10, "expected clearly flat, got ${reading.cents}")
    }
}
