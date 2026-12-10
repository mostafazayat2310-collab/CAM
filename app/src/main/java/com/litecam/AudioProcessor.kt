package com.litecam

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Real-time 48 kHz mono PCM voice processor:
 * 1) 85 Hz High-Pass Filter (cuts car engine rumble, wind, handling noise)
 * 2) Adaptive Noise Gate / Downward Expander (attenuates steady traffic/background noise)
 * 3) Dynamic De-Esser (tames harsh S / س sibilance before EQ & Reverb)
 * 4) Open Studio Voice EQ (180 Hz warmth, 320 Hz boxiness cut, 3.8 kHz presence, 6.5 kHz air)
 * 5) Optional SoX-style Nasheed/Vocal Reverb (22 ms pre-delay, 8 damped combs + 4 allpasses, 220Hz-5.2kHz wet band)
 * 6) Broadcast Compressor + Soft Limiter
 */
class AudioProcessor(private val sampleRate: Int = 48_000) {

    private class Biquad {
        var b0 = 1.0
        var b1 = 0.0
        var b2 = 0.0
        var a1 = 0.0
        var a2 = 0.0
        private var z1 = 0.0
        private var z2 = 0.0

        fun process(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }

        fun setHighPass(fs: Double, freq: Double, q: Double = 0.707) {
            val w0 = 2.0 * PI * freq / fs
            val alpha = sin(w0) / (2.0 * q)
            val cosW0 = cos(w0)
            val a0 = 1.0 + alpha
            b0 = ((1.0 + cosW0) / 2.0) / a0
            b1 = (-(1.0 + cosW0)) / a0
            b2 = ((1.0 + cosW0) / 2.0) / a0
            a1 = (-2.0 * cosW0) / a0
            a2 = (1.0 - alpha) / a0
        }

        fun setLowPass(fs: Double, freq: Double, q: Double = 0.707) {
            val w0 = 2.0 * PI * freq / fs
            val alpha = sin(w0) / (2.0 * q)
            val cosW0 = cos(w0)
            val a0 = 1.0 + alpha
            b0 = ((1.0 - cosW0) / 2.0) / a0
            b1 = (1.0 - cosW0) / a0
            b2 = ((1.0 - cosW0) / 2.0) / a0
            a1 = (-2.0 * cosW0) / a0
            a2 = (1.0 - alpha) / a0
        }

        fun setBandPass(fs: Double, freq: Double, q: Double) {
            val w0 = 2.0 * PI * freq / fs
            val alpha = sin(w0) / (2.0 * q)
            val cosW0 = cos(w0)
            val a0 = 1.0 + alpha
            b0 = alpha / a0
            b1 = 0.0
            b2 = -alpha / a0
            a1 = (-2.0 * cosW0) / a0
            a2 = (1.0 - alpha) / a0
        }

        fun setPeakingEq(fs: Double, freq: Double, q: Double, gainDb: Double) {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * freq / fs
            val alpha = sin(w0) / (2.0 * q)
            val cosW0 = cos(w0)
            val a0 = 1.0 + alpha / a
            b0 = (1.0 + alpha * a) / a0
            b1 = (-2.0 * cosW0) / a0
            b2 = (1.0 - alpha * a) / a0
            a1 = (-2.0 * cosW0) / a0
            a2 = (1.0 - alpha / a) / a0
        }

        fun setHighShelf(fs: Double, freq: Double, gainDb: Double) {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * freq / fs
            val cosW0 = cos(w0)
            val sinW0 = sin(w0)
            val alpha = sinW0 / 2.0 * sqrt(2.0)
            val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
            val a0 = (a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha
            b0 = (a * ((a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha)) / a0
            b1 = (-2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0)) / a0
            b2 = (a * ((a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha)) / a0
            a1 = (2.0 * ((a - 1.0) - (a + 1.0) * cosW0)) / a0
            a2 = ((a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha) / a0
        }
    }

    private class CombFilter(size: Int) {
        private val buf = DoubleArray(size)
        private var idx = 0
        private var filterStore = 0.0

        fun process(input: Double, feedback: Double, damp1: Double, damp2: Double): Double {
            val output = buf[idx]
            filterStore = output * damp2 + filterStore * damp1
            buf[idx] = input + filterStore * feedback
            if (++idx >= buf.size) idx = 0
            return output
        }
    }

    private class AllpassFilter(size: Int) {
        private val buf = DoubleArray(size)
        private var idx = 0

        fun process(input: Double): Double {
            val bufOut = buf[idx]
            val output = -input + bufOut
            buf[idx] = input + bufOut * 0.5
            if (++idx >= buf.size) idx = 0
            return output
        }
    }

    private val hpf = Biquad().apply { setHighPass(sampleRate.toDouble(), 85.0, 0.707) }
    private val deEssBand = Biquad().apply { setBandPass(sampleRate.toDouble(), 6800.0, 1.6) }
    private val eqWarmth = Biquad().apply { setPeakingEq(sampleRate.toDouble(), 180.0, 1.0, 1.0) }
    private val eqMudCut = Biquad().apply { setPeakingEq(sampleRate.toDouble(), 320.0, 1.1, -3.0) }
    private val eqPresence = Biquad().apply { setPeakingEq(sampleRate.toDouble(), 3800.0, 0.85, 4.0) }
    private val eqAir = Biquad().apply { setHighShelf(sampleRate.toDouble(), 6500.0, 4.5) }

    // Wet reverb filters (clean & warm, no mud or S-hiss)
    private val reverbHpf = Biquad().apply { setHighPass(sampleRate.toDouble(), 220.0, 0.707) }
    private val reverbLpf = Biquad().apply { setLowPass(sampleRate.toDouble(), 5200.0, 0.707) }

    // 22 ms pre-delay at 48 kHz
    private val preDelayBuf = DoubleArray((0.022 * sampleRate).toInt())
    private var preDelayIdx = 0

    // 8 parallel damped combs + 4 series allpasses (48 kHz prime-scaled lengths)
    private val combs = arrayOf(
        CombFilter(1215), CombFilter(1293), CombFilter(1390), CombFilter(1476),
        CombFilter(1548), CombFilter(1623), CombFilter(1695), CombFilter(1760)
    )
    private val allpasses = arrayOf(
        AllpassFilter(605), AllpassFilter(480), AllpassFilter(371), AllpassFilter(245)
    )

    // Adaptive noise floor & gate state
    private var env = 0.0
    private var noiseFloor = 0.008
    private var gateGain = 1.0

    // De-esser envelope
    private var sibEnv = 0.0
    private val sibAttackCoeff = exp(-1.0 / (0.0015 * sampleRate))
    private val sibReleaseCoeff = exp(-1.0 / (0.040 * sampleRate))

    // Compressor state
    private var compEnv = 0.0
    private val gateAttackCoeff = exp(-1.0 / (0.002 * sampleRate))
    private val gateReleaseCoeff = exp(-1.0 / (0.160 * sampleRate))
    private val envAttackCoeff = exp(-1.0 / (0.004 * sampleRate))
    private val envReleaseCoeff = exp(-1.0 / (0.090 * sampleRate))
    private val compAttackCoeff = exp(-1.0 / (0.006 * sampleRate))
    private val compReleaseCoeff = exp(-1.0 / (0.120 * sampleRate))

    fun processPcm16(
        pcm: ByteArray,
        lengthBytes: Int,
        proMicEnabled: Boolean,
        reverbEnabled: Boolean
    ) {
        if (!proMicEnabled && !reverbEnabled) return

        val sampleCount = lengthBytes / 2
        val feedback = 0.74
        val damp1 = 0.45
        val damp2 = 1.0 - damp1

        for (i in 0 until sampleCount) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            val rawShort = (hi shl 8) or lo
            var x = rawShort / 32768.0

            if (proMicEnabled) {
                // 1) High-pass filter (remove rumble/car/wind)
                x = hpf.process(x)

                // 2) Envelope follower + adaptive noise floor
                val ax = abs(x)
                env = if (ax > env) {
                    envAttackCoeff * env + (1.0 - envAttackCoeff) * ax
                } else {
                    envReleaseCoeff * env + (1.0 - envReleaseCoeff) * ax
                }

                if (env < noiseFloor) {
                    noiseFloor = 0.995 * noiseFloor + 0.005 * env
                } else {
                    noiseFloor = 0.99992 * noiseFloor + 0.00008 * env
                }
                val floorClamped = noiseFloor.coerceIn(0.0015, 0.04)

                // 3) Smooth downward expander / noise gate
                val threshold = floorClamped * 2.2
                val targetGate = if (env >= threshold) {
                    1.0
                } else {
                    val ratio = (env / threshold).coerceIn(0.0, 1.0)
                    (0.09 + 0.91 * ratio * ratio)
                }
                gateGain = if (targetGate > gateGain) {
                    gateAttackCoeff * gateGain + (1.0 - gateAttackCoeff) * targetGate
                } else {
                    gateReleaseCoeff * gateGain + (1.0 - gateReleaseCoeff) * targetGate
                }
                x *= gateGain

                // 4) Dynamic De-Esser (tames harsh S / س)
                val sib = deEssBand.process(x)
                val aSib = abs(sib)
                sibEnv = if (aSib > sibEnv) {
                    sibAttackCoeff * sibEnv + (1.0 - sibAttackCoeff) * aSib
                } else {
                    sibReleaseCoeff * sibEnv + (1.0 - sibReleaseCoeff) * aSib
                }
                if (sibEnv > 0.035) {
                    val reduction = ((sibEnv - 0.035) / sibEnv).coerceAtMost(0.58)
                    x -= sib * reduction
                }

                // 5) Open & airy Pro-mic voice EQ
                x = eqWarmth.process(x)
                x = eqMudCut.process(x)
                x = eqPresence.process(x)
                x = eqAir.process(x)
            }

            // 6) Optional Nasheed / Vocal Studio Reverb
            if (reverbEnabled) {
                val preDelayed = preDelayBuf[preDelayIdx]
                preDelayBuf[preDelayIdx] = x
                if (++preDelayIdx >= preDelayBuf.size) preDelayIdx = 0

                val verbIn = preDelayed * 0.028
                var verbOut = 0.0
                for (c in combs) {
                    verbOut += c.process(verbIn, feedback, damp1, damp2)
                }
                for (ap in allpasses) {
                    verbOut = ap.process(verbOut)
                }
                verbOut = reverbLpf.process(reverbHpf.process(verbOut))
                // Clean lush mix: dry voice remains crisp + 26% warm studio hall
                x = x * 0.94 + verbOut * 0.26
            }

            // 7) Broadcast compressor + soft limiter
            val postAx = abs(x)
            compEnv = if (postAx > compEnv) {
                compAttackCoeff * compEnv + (1.0 - compAttackCoeff) * postAx
            } else {
                compReleaseCoeff * compEnv + (1.0 - compReleaseCoeff) * postAx
            }
            val compThresh = 0.17
            val compGain = if (compEnv > compThresh) {
                val over = compEnv / compThresh
                over.pow(-0.62)
            } else {
                1.0
            }
            val drive = if (proMicEnabled) 1.48 else 1.08
            val out = tanh(x * compGain * drive) * 0.92

            val outInt = (out * 32767.0).toInt().coerceIn(-32768, 32767)
            pcm[i * 2] = (outInt and 0xFF).toByte()
            pcm[i * 2 + 1] = ((outInt shr 8) and 0xFF).toByte()
        }
    }
}
