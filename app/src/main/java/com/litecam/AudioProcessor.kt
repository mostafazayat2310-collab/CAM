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
 * 1) 85 Hz High-Pass Filter (cuts rumble, wind, handling noise)
 * 2) Adaptive Noise Gate / Downward Expander
 * 3) Dynamic De-Esser (tames harsh S / س sibilance at 6.8 kHz)
 * 4) Clean Studio Nasheed EQ (200 Hz warmth, 340 Hz mud cut, 3.5 kHz clarity, 7.5 kHz gentle air)
 * 5) Smooth Broadcast Compressor on dry vocal (BEFORE reverb so tail never pumps)
 * 6) Dattorro Figure-8 Modulated Velvet Reverb (LFO-modulated tank kills standing-wave ringing)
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

    private class DelayLine(private val size: Int) {
        private val buf = DoubleArray(size)
        private var idx = 0

        fun writeAndAdvance(v: Double) {
            buf[idx] = v
            if (++idx >= size) idx = 0
        }

        fun tap(offset: Int): Double {
            var pos = idx - offset
            if (pos < 0) pos += size
            return buf[pos]
        }

        fun tapFrac(offsetF: Double): Double {
            val i0 = offsetF.toInt()
            val frac = offsetF - i0
            var p0 = idx - i0
            if (p0 < 0) p0 += size
            var p1 = p0 - 1
            if (p1 < 0) p1 += size
            return buf[p0] * (1.0 - frac) + buf[p1] * frac
        }
    }

    private class AllpassDiffuser(private val size: Int, private val g: Double) {
        private val buf = DoubleArray(size)
        private var idx = 0

        fun process(input: Double): Double {
            val delayed = buf[idx]
            val w = input + g * delayed
            buf[idx] = w
            if (++idx >= size) idx = 0
            return delayed - g * w
        }
    }

    private val hpf = Biquad().apply { setHighPass(sampleRate.toDouble(), 85.0, 0.707) }
    private val deEssBand = Biquad().apply { setBandPass(sampleRate.toDouble(), 6800.0, 1.5) }
    private val eqWarmth = Biquad().apply { setPeakingEq(sampleRate.toDouble(), 200.0, 0.9, 1.5) }
    private val eqMudCut = Biquad().apply { setPeakingEq(sampleRate.toDouble(), 340.0, 1.1, -3.0) }
    private val eqPresence = Biquad().apply { setPeakingEq(sampleRate.toDouble(), 3500.0, 0.85, 2.5) }
    private val eqAir = Biquad().apply { setHighShelf(sampleRate.toDouble(), 7500.0, 2.5) }

    // Silky, non-ringing wet band (280 Hz - 5.2 kHz)
    private val reverbHpf = Biquad().apply { setHighPass(sampleRate.toDouble(), 280.0, 0.707) }
    private val reverbLpf = Biquad().apply { setLowPass(sampleRate.toDouble(), 5200.0, 0.707) }

    // Dattorro Figure-8 Modulated Reverb (48 kHz)
    private val preDelay = DelayLine(1680) // 35 ms pre-delay
    private val inDiff1 = AllpassDiffuser(229, 0.75)
    private val inDiff2 = AllpassDiffuser(173, 0.75)
    private val inDiff3 = AllpassDiffuser(613, 0.625)
    private val inDiff4 = AllpassDiffuser(449, 0.625)

    private val apA1 = AllpassDiffuser(1087, -0.70)
    private val delA1 = DelayLine(7220)
    private val apA2 = AllpassDiffuser(2903, 0.50)
    private val delA2 = DelayLine(6007)

    private val apB1 = AllpassDiffuser(1469, -0.70)
    private val delB1 = DelayLine(6840)
    private val apB2 = AllpassDiffuser(4283, 0.50)
    private val delB2 = DelayLine(5107)

    private var bwStore = 0.0
    private var dampA = 0.0
    private var dampB = 0.0

    // Slow LFO modulation to eliminate any metallic/static tank ringing
    private val lfoAInc = 2.0 * PI * 0.67 / sampleRate
    private val lfoBInc = 2.0 * PI * 0.89 / sampleRate
    private var lfoAPh = 0.0
    private var lfoBPh = 0.0

    // Adaptive noise floor & gate state
    private var env = 0.0
    private var noiseFloor = 0.008
    private var gateGain = 1.0

    // De-esser envelope
    private var sibEnv = 0.0
    private val sibAttackCoeff = exp(-1.0 / (0.0015 * sampleRate))
    private val sibReleaseCoeff = exp(-1.0 / (0.040 * sampleRate))

    // Compressor & gate envelopes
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
        val decay = 0.79
        val damping = 0.36
        val bw = 0.82
        val dryGain = 0.90
        val wetGain = 0.60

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

                noiseFloor = if (env < noiseFloor) {
                    0.995 * noiseFloor + 0.005 * env
                } else {
                    0.99992 * noiseFloor + 0.00008 * env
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
                if (sibEnv > 0.032) {
                    val reduction = ((sibEnv - 0.032) / sibEnv).coerceAtMost(0.58)
                    x -= sib * reduction
                }

                // 5) Clean Studio Nasheed EQ
                x = eqWarmth.process(x)
                x = eqMudCut.process(x)
                x = eqPresence.process(x)
                x = eqAir.process(x)

                // 6) Smooth compressor on dry vocal BEFORE reverb
                val axc = abs(x)
                compEnv = if (axc > compEnv) {
                    compAttackCoeff * compEnv + (1.0 - compAttackCoeff) * axc
                } else {
                    compReleaseCoeff * compEnv + (1.0 - compReleaseCoeff) * axc
                }
                if (compEnv > 0.12) {
                    val gain = (0.12 + (compEnv - 0.12) / 2.8) / compEnv
                    x *= gain
                }
                x *= 1.4
            }

            // 7) Dattorro Figure-8 Modulated Velvet Reverb
            if (reverbEnabled) {
                preDelay.writeAndAdvance(x)
                val pd = preDelay.tap(1679)
                bwStore = bwStore * (1.0 - bw) + pd * bw
                val dIn = inDiff4.process(inDiff3.process(inDiff2.process(inDiff1.process(bwStore))))

                val tankBOut = delB2.tap(5106)
                val tankAOut = delA2.tap(6006)

                lfoAPh += lfoAInc
                lfoBPh += lfoBInc
                if (lfoAPh > 2.0 * PI) lfoAPh -= 2.0 * PI
                if (lfoBPh > 2.0 * PI) lfoBPh -= 2.0 * PI

                val a1 = apA1.process(dIn + decay * tankBOut)
                delA1.writeAndAdvance(a1)
                val aDel1 = delA1.tapFrac(7170.0 + 12.0 * sin(lfoAPh))
                dampA = aDel1 * (1.0 - damping) + dampA * damping
                delA2.writeAndAdvance(apA2.process(dampA * decay))

                val b1 = apB1.process(dIn + decay * tankAOut)
                delB1.writeAndAdvance(b1)
                val bDel1 = delB1.tapFrac(6790.0 + 12.0 * sin(lfoBPh))
                dampB = bDel1 * (1.0 - damping) + dampB * damping
                delB2.writeAndAdvance(apB2.process(dampB * decay))

                var wet = (
                    0.6 * delA1.tap(429) + 0.6 * delA1.tap(4799)
                        - 0.6 * delA2.tap(3101) + 0.6 * delB1.tap(3211)
                        - 0.6 * delB2.tap(1921) - 0.6 * delB2.tap(4511)
                        + 0.4 * delA2.tap(5421)
                    ) * 0.45

                wet = reverbLpf.process(reverbHpf.process(wet))
                x = x * dryGain + wet * wetGain
            }

            // 8) Gentle safety soft-limiter
            val limited = tanh(x)
            val outShort = (limited * 32767.0).toInt().coerceIn(-32767, 32767)
            pcm[i * 2] = (outShort and 0xFF).toByte()
            pcm[i * 2 + 1] = ((outShort shr 8) and 0xFF).toByte()
        }
    }
}
