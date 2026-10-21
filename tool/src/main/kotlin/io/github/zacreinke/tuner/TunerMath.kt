package io.github.zacreinke.tuner

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure-Kotlin music math for the tuner. No Android dependencies so it can be
 * exercised directly in JVM unit tests.
 *
 * Uses 12-tone equal temperament with A4 = 440 Hz. MIDI note numbers follow the
 * standard convention (A4 = 69, so C-1 = 0).
 */
object TunerMath {

    const val A4_HZ = 440.0
    private const val A4_MIDI = 69

    private val NOTE_NAMES = arrayOf(
        "C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B",
    )

    /** Strobe-grade lock window: within ±this many cents counts as "in tune". */
    const val IN_TUNE_CENTS = 1

    /** The six strings of a guitar in standard tuning, low to high. */
    enum class GuitarString(val displayName: String, val midi: Int) {
        E2("6 · E", 40),
        A2("5 · A", 45),
        D3("4 · D", 50),
        G3("3 · G", 55),
        B3("2 · B", 59),
        E4("1 · E", 64);

        val frequency: Double get() = midiToFrequency(midi.toDouble())
    }

    data class Reading(
        val frequency: Double,
        val noteName: String,
        val octave: Int,
        /** Signed cents from the nearest note, clamped to [-50, 50]. */
        val cents: Int,
        /** Closest standard-tuning string, or null if more than 2 semitones away. */
        val nearestString: GuitarString?,
    ) {
        val displayNote: String get() = "$noteName$octave"
        val inTune: Boolean get() = abs(cents) <= IN_TUNE_CENTS
    }

    fun midiToFrequency(midi: Double): Double =
        A4_HZ * 2.0.pow((midi - A4_MIDI) / 12.0)

    /** Fractional MIDI number for a frequency (inverse of [midiToFrequency]). */
    fun frequencyToMidi(frequency: Double): Double =
        A4_MIDI + 12.0 * log2(frequency / A4_HZ)

    /** Convert a detected frequency into a note name, octave, and cents offset. */
    fun analyze(frequency: Double): Reading {
        val midiFloat = frequencyToMidi(frequency)
        val nearestMidi = midiFloat.roundToInt()
        val cents = ((midiFloat - nearestMidi) * 100.0).roundToInt().coerceIn(-50, 50)
        val name = NOTE_NAMES[((nearestMidi % 12) + 12) % 12]
        val octave = nearestMidi / 12 - 1

        val nearestString = GuitarString.entries
            .minByOrNull { abs(it.midi - midiFloat) }
            ?.takeIf { abs(it.midi - midiFloat) <= 2.0 }

        return Reading(
            frequency = frequency,
            noteName = name,
            octave = octave,
            cents = cents,
            nearestString = nearestString,
        )
    }

    private fun log2(x: Double): Double = ln(x) / ln(2.0)
}
