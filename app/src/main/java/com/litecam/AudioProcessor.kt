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
 * 1) 85 Hz 2nd-order High-Pass Filter (cuts car engine rumble, wind, handling noise)
 * 2) Adaptive Noise Gate / Downward Expander (attenuates steady background/traffic noise)
 * 3) Studio Voice EQ (180 Hz warmth, 350 Hz mud cut, 3.2 kHz vocal presence, 7.5 kHz air)
 * 4) Broadcast Compressor + Soft Limiter (consistent, punchy pro-mic level without clipping)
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

    private val hpf = Biquad().apply { setHighPass(sampleRate.toDouble(), 85.0, 0.707) }
    private val eqWarmth = Biquad().apply { setPeakingEq(sampleRate.toDouble(), 180.0, 1.0, 2.5) }
    private val eqMudCut = Biquad().apply { setPeakingEq(sampleRate.toDouble(), 350.0, 1.2, -2.5) }
    private val eqPresence = Biquad().apply { setPeakingEq(sampleRate.toDouble(), 3200.0, 0.9, 3.5) }
    private val eqAir = Biquad().apply { setHighShelf(sampleRate.toDouble(), 7500.0, 2.0) }

    // Adaptive noise floor & gate state
    private var env = 0.0
    private var noiseFloor = 0.008 // ~ -42 dBFS initial floor
    private var gateGain = 1.0

    // Compressor state
    private var compEnv = 0.0
    private val gateAttackCoeff = exp(-1.0 / (0.003 * sampleRate))
    private val gateReleaseCoeff = exp(-1.0 / (0.140 * sampleRate))
    private val envAttackCoeff = exp(-1.0 / (0.005 * sampleRate))
    private val envReleaseCoeff = exp(-1.0 / (0.080 * sampleRate))
    private val compAttackCoeff = exp(-1.0 / (0.006 * sampleRate))
    private val compReleaseCoeff = exp(-1.0 / (0.120 * sampleRate))

    fun processPcm16(pcm: ByteArray, lengthBytes: Int) {
        val sampleCount = lengthBytes / 2
        for (i in 0 until sampleCount) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            val rawShort = (hi shl 8) or lo
            var x = rawShort / 32768.0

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
            val threshold = floorClamped * 2.4
            val targetGate = if (env >= threshold) {
                1.0
            } else {
                val ratio = (env / threshold).coerceIn(0.0, 1.0)
                // Attenuate background noise down to ~0.08 (-22 dB) smoothly
                (0.08 + 0.92 * ratio * ratio)
            }
            gateGain = if (targetGate > gateGain) {
                gateAttackCoeff * gateGain + (1.0 - gateAttackCoeff) * targetGate
            } else {
                gateReleaseCoeff * gateGain + (1.0 - gateReleaseCoeff) * targetGate
            }
            x *= gateGain

            // 4) Pro-mic voice EQ
            x = eqWarmth.process(x)
            x = eqMudCut.process(x)
            x = eqPresence.process(x)
            x = eqAir.process(x)

            // 5) Broadcast compressor + soft limiter
            val postAx = abs(x)
            compEnv = if (postAx > compEnv) {
                compAttackCoeff * compEnv + (1.0 - compAttackCoeff) * postAx
            } else {
                compReleaseCoeff * compEnv + (1.0 - compReleaseCoeff) * postAx
            }
            val compThresh = 0.16 // ~ -16 dBFS
            val compGain = if (compEnv > compThresh) {
                val over = compEnv / compThresh
                over.pow(-0.66) // ~3:1 compression ratio
            } else {
                1.0
            }
            // Makeup gain + soft limiter
            val out = tanh(x * compGain * 1.55) * 0.92

            val outInt = (out * 32767.0).toInt().coerceIn(-32768, 32767)
            pcm[i * 2] = (outInt and 0xFF).toByte()
            pcm[i * 2 + 1] = ((outInt shr 8) and 0xFF).toByte()
        }
    }
}
