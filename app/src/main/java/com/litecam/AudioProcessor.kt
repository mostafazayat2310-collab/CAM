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
 * 2) Adaptive Noise Gate / Downward Expander
 * 3) Dynamic De-Esser (tames harsh S / س sibilance)
 * 4) Open Studio Voice EQ
 * 5) Dry Vocal Compressor (before reverb)
 * 6) Dattorro Figure-8 Church/Hall Reverb (silky, lush, zero metallic ringing)
 * 7) Gentle safety soft-limiter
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

    private class DelayLine(size: Int) {
        private val buf = DoubleArray(size)
        private var idx = 0

        fun pushAndReadEnd(input: Double): Double {
            val out = buf[idx]
            buf[idx] = input
            if (++idx >= buf.size) idx = 0
            return out
        }

        fun push(input: Double) {
            buf[idx] = input
            if (++idx >= buf.size) idx = 0
        }

        fun tap(delaySamples: Int): Double {
            val p = (idx - delaySamples + buf.size) % buf.size
            return buf[p]
        }
    }

    private class Allpass(size: Int, private val g: Double) {
        private val buf = DoubleArray(size)
        private var idx = 0

        fun process(input: Double): Double {
            val delayed = buf[idx]
            val w = input + g * delayed
            buf[idx] = w
            if (++idx >= buf.size) idx = 0
            return delayed - g * w
        }

        fun tap(delaySamples: Int): Double {
            val p = (idx - delaySamples + buf.size) % buf.size
            return buf[p]
        }
    }

    private val hpf = Biquad().apply { setHighPass(sampleRate.toDouble(), 85.0, 0.707) }
    private val deEssBand = Biquad().apply { setBandPass(sampleRate.toDouble(), 6800.0, 1.6) }
    private val eqWarmth = Biquad().apply { setPeakingEq(sampleRate.toDouble(), 180.0, 1.0, 1.0) }
    private val eqMudCut = Biquad().apply { setPeakingEq(sampleRate.toDouble(), 320.0, 1.1, -3.0) }
    private val eqPresence = Biquad().apply { setPeakingEq(sampleRate.toDouble(), 3800.0, 0.85, 4.0) }
    private val eqAir = Biquad().apply { setHighShelf(sampleRate.toDouble(), 6500.0, 4.5) }

    // Dattorro Hall Reverb (48 kHz prime-scaled)
    private val reverbPreDelay = DelayLine((0.025 * sampleRate).toInt())
    private var bwFilter = 0.0
    private val inDiff1 = Allpass(229, 0.75)
    private val inDiff2 = Allpass(173, 0.75)
    private val inDiff3 = Allpass(611, 0.625)
    private val inDiff4 = Allpass(447, 0.625)

    // Tank A & Tank B
    private val tankA_ap1 = Allpass(1087, -0.70)
    private val tankA_del1 = DelayLine(7177)
    private var tankA_damp = 0.0
    private val tankA_ap2 = Allpass(2903, 0.50)
    private val tankA_del2 = DelayLine(6007)

    private val tankB_ap1 = Allpass(1469, -0.70)
    private val tankB_del1 = DelayLine(6793)
    private var tankB_damp = 0.0
    private val tankB_ap2 = Allpass(4283, 0.50)
    private val tankB_del2 = DelayLine(5101)

    private var tankA_out = 0.0
    private var tankB_out = 0.0

    private val reverbHpf = Biquad().apply { setHighPass(sampleRate.toDouble(), 180.0, 0.707) }
    private val reverbLpf = Biquad().apply { setLowPass(sampleRate.toDouble(), 6200.0, 0.707) }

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
        val decay = 0.70      // Lush church/hall decay (~2.3s)
        val damping = 0.35    // Warm high-frequency absorption
        val bw = 0.85         // Smooth input bandwidth

        for (i in 0 until sampleCount) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            val rawShort = (hi shl 8) or lo
            var x = rawShort / 32768.0

            if (proMicEnabled) {
                x = hpf.process(x)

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

                x = eqWarmth.process(x)
                x = eqMudCut.process(x)
                x = eqPresence.process(x)
                x = eqAir.process(x)

                val postAx = abs(x)
                compEnv = if (postAx > compEnv) {
                    compAttackCoeff * compEnv + (1.0 - compAttackCoeff) * postAx
                } else {
                    compReleaseCoeff * compEnv + (1.0 - compReleaseCoeff) * postAx
                }
                val compThresh = 0.17
                val compGain = if (compEnv > compThresh) {
                    (compEnv / compThresh).pow(-0.60)
                } else {
                    1.0
                }
                x *= compGain * 1.38
            }

            if (reverbEnabled) {
                val pre = reverbPreDelay.pushAndReadEnd(x)
                bwFilter = bwFilter + bw * (pre - bwFilter)
                val diffused = inDiff4.process(inDiff3.process(inDiff2.process(inDiff1.process(bwFilter))))

                // Tank A (cross-fed from Tank B)
                var a = diffused + decay * tankB_out
                a = tankA_ap1.process(a)
                tankA_del1.push(a)
                val aDel1 = tankA_del1.tap(7177)
                tankA_damp = tankA_damp + damping * (aDel1 - tankA_damp)
                a = tankA_ap2.process(tankA_damp * decay)
                tankA_del2.push(a)
                tankA_out = tankA_del2.tap(6007)

                // Tank B (cross-fed from Tank A)
                var b = diffused + decay * tankA_out
                b = tankB_ap1.process(b)
                tankB_del1.push(b)
                val bDel1 = tankB_del1.tap(6793)
                tankB_damp = tankB_damp + damping * (bDel1 - tankB_damp)
                b = tankB_ap2.process(tankB_damp * decay)
                tankB_del2.push(b)
                tankB_out = tankB_del2.tap(5101)

                // Multi-tap lush hall output
                val rawWet = (
                    tankB_del1.tap(430) +
                    tankB_del1.tap(4800) -
                    tankB_ap2.tap(3100) +
                    tankB_del2.tap(3220) -
                    tankA_del1.tap(3210) -
                    tankA_ap2.tap(300) -
                    tankA_del2.tap(1720)
                ) * 0.24

                val wet = reverbLpf.process(reverbHpf.process(rawWet))
                x = x * 0.85 + wet * 0.42
            }

            val out = tanh(x) * 0.94
            val outInt = (out * 32767.0).toInt().coerceIn(-32768, 32767)
            pcm[i * 2] = (outInt and 0xFF).toByte()
            pcm[i * 2 + 1] = ((outInt shr 8) and 0xFF).toByte()
        }
    }
}
