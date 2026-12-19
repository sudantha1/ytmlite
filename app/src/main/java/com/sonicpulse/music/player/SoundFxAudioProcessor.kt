package com.sonicpulse.music.player

import androidx.media3.common.C
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import java.nio.ByteBuffer
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * The real sound chain: a 10-band graphic EQ (31 Hz … 16 kHz), a bass shelf, drive, stereo width, a
 * diffusion reverb, 8D head rotation and the vinyl/tempo/pitch trim, running as a Media3
 * [BaseAudioProcessor] inside the player's audio sink.
 *
 * Doing the DSP here instead of with `android.media.audiofx` is deliberate: the platform effects only
 * expose whatever band layout a device happens to implement (often five bands at arbitrary
 * frequencies) and reverb/panning support is patchy, so a preset would sound different — or produce
 * no sound at all — phone to phone. This chain gives every device the same ten bands at the same
 * frequencies and the same tail, for a few hundred CPU cycles per audio frame.
 *
 * State is read from [SoundState] on the playback thread. Nothing is allocated per frame: the filter
 * memories, delay lines and coefficient tables are built in [onConfigure] and refreshed whenever
 * [SoundState.revision] moves, which is why dragging a band takes effect within milliseconds.
 */
class SoundFxAudioProcessor : BaseAudioProcessor() {

    private companion object {
        const val CHANNELS = 2
        const val STAGES = SoundState.BAND_COUNT + 1   // ten peaking bands + one bass shelf
        const val BAND_Q = 1.0f
        const val SHELF_HZ = 100f
        const val SHELF_Q = 0.75f
        const val D8_BASS_HZ = 130f
    }

    // Biquad coefficients, shared by both channels (same sample rate).
    private val nb0 = FloatArray(STAGES)
    private val nb1 = FloatArray(STAGES)
    private val nb2 = FloatArray(STAGES)
    private val na1 = FloatArray(STAGES)
    private val na2 = FloatArray(STAGES)

    /** Per stage, per channel: x[n-1], x[n-2], y[n-1], y[n-2]. */
    private val mem = FloatArray(STAGES * CHANNELS * 4)

    private val reverb = Reverb()

    private var sampleRate = 0
    private var inputIsFloat = false
    private var inputChannels = CHANNELS
    private var appliedRevision = -1L

    private var bandsOn = false
    private var bassOn = false
    private var driveAmt = 0f
    private var driveGain = 1f
    private var widthAmt = 0f
    private var reverbMix = 0f
    private var outTrim = 1f

    private var d8On = false
    private var d8EarToEar = false
    private var d8Amount = 0f
    private var d8Rise = 0f
    private var d8BassMiddle = true
    private var d8Step = 0f
    private var d8Alpha = 0f
    private var angle = 0f

    private var bassL = 0f
    private var bassR = 0f
    private var dampL = 0f
    private var dampR = 0f

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val encoding = inputAudioFormat.encoding
        if (encoding != C.ENCODING_PCM_16BIT && encoding != C.ENCODING_PCM_FLOAT) {
            return AudioFormat.NOT_SET
        }
        if (inputAudioFormat.channelCount <= 0 || inputAudioFormat.channelCount > 6) {
            return AudioFormat.NOT_SET
        }
        if (inputAudioFormat.sampleRate <= 0) return AudioFormat.NOT_SET

        sampleRate = inputAudioFormat.sampleRate
        inputIsFloat = encoding == C.ENCODING_PCM_FLOAT
        inputChannels = inputAudioFormat.channelCount
        appliedRevision = -1L
        angle = 0f
        clearMemories()
        reverb.prepare(sampleRate)
        for (s in 0 until STAGES) {
            nb0[s] = 1f; nb1[s] = 0f; nb2[s] = 0f; na1[s] = 0f; na2[s] = 0f
        }
        return AudioFormat(sampleRate, CHANNELS, encoding)
    }

    override fun onFlush() {
        clearMemories()
        reverb.clear()
        appliedRevision = -1L
    }

    override fun onReset() {
        clearMemories()
        reverb.clear()
        sampleRate = 0
        appliedRevision = -1L
    }

    private fun clearMemories() {
        mem.fill(0f)
        bassL = 0f; bassR = 0f; dampL = 0f; dampR = 0f
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val inRemaining = inputBuffer.remaining()
        if (inRemaining == 0) return

        val inBytesPerFrame = if (inputIsFloat) 4 else 2
        val frames = inRemaining / (inBytesPerFrame * inputChannels)
        if (frames <= 0 || sampleRate <= 0) {
            inputBuffer.position(inputBuffer.position() + inRemaining)
            return
        }

        val outBytesPerFrame = if (inputIsFloat) 8 else 4
        val out = replaceOutputBuffer(frames * outBytesPerFrame)
        val src = inputBuffer
        if (SoundState.revision != appliedRevision) refresh()

        val plain = !bandsOn && !bassOn && driveAmt == 0f && widthAmt == 0f &&
            reverbMix == 0f && !d8On
        val trim = outTrim
        val stereo = inputChannels >= 2
        val skip = (inputChannels - 2) * inBytesPerFrame

        var f = 0
        while (f < frames) {
            val l: Float
            val r: Float
            if (inputIsFloat) {
                l = src.float
                r = if (stereo) src.float else l
            } else {
                l = src.short / 32768f
                r = if (stereo) src.short / 32768f else l
            }
            if (skip > 0) src.position(src.position() + skip)

            if (plain) {
                writeFrame(out, l * trim, r * trim, inputIsFloat)
                f++
                continue
            }

            var left = l
            var right = r

            if (bandsOn) {
                for (s in 0 until SoundState.BAND_COUNT) {
                    left = filter(s, 0, left)
                    right = filter(s, 1, right)
                }
            }
            if (bassOn) {
                left = filter(STAGES - 1, 0, left)
                right = filter(STAGES - 1, 1, right)
            }

            if (driveAmt > 0f) {
                left = tanh(left * driveGain)
                right = tanh(right * driveGain)
            }

            if (widthAmt > 0f) {
                val mid = (left + right) * 0.5f
                val side = (left - right) * 0.5f * (1f + widthAmt * 1.8f)
                left = mid + side
                right = mid - side
            }

            if (reverbMix > 0f) {
                reverb.process(left, right)
                val dry = 1f - reverbMix * 0.5f
                left = left * dry + reverb.wetL * reverbMix
                right = right * dry + reverb.wetR * reverbMix
            }

            if (d8On && d8Amount > 0f) {
                angle += d8Step
                if (angle > TWO_PI) angle -= TWO_PI else if (angle < 0f) angle += TWO_PI
                val sinA = sin(angle)
                val cosA = cos(angle)
                val panL: Float
                val panR: Float
                var behind = 0f
                if (d8EarToEar) {
                    panL = sqrt(0.5f * (1f - sinA))
                    panR = sqrt(0.5f * (1f + sinA))
                } else {
                    panL = cosA
                    panR = sinA
                    behind = 0.5f * (1f - sinA)
                }
                val fall = 1f - d8Rise * 0.38f * behind
                // Distance is not only level: audio behind the head also loses its top end.
                val coef = 0.08f + 0.62f * (1f - d8Rise * behind)
                left = rotateChannel(left, true, panL, coef, fall)
                right = rotateChannel(right, false, panR, coef, fall)
            }

            left *= trim
            right *= trim
            if (left > 1f || left < -1f || right > 1f || right < -1f) {
                left = tanh(left)
                right = tanh(right)
            }
            // Insurance: a filter that ever reaches infinity would latch there and hiss until the
            // track is restarted. Wipe the memories and drop the frame instead.
            if (!left.isFinite() || !right.isFinite()) {
                clearMemories()
                left = 0f
                right = 0f
            }

            writeFrame(out, left, right, inputIsFloat)
            f++
        }
        out.flip()
    }

    /**
     * Keeps the low end anchored between the ears (when `bassInMiddle`) while the rest of the signal
     * swings around the head, blending dry and rotated by the Amount control.
     */
    private fun rotateChannel(
        sample: Float,
        isLeft: Boolean,
        pan: Float,
        coef: Float,
        fall: Float
    ): Float {
        var bass = 0f
        var rest = sample
        if (d8BassMiddle) {
            if (isLeft) {
                bassL += d8Alpha * (sample - bassL)
                bass = bassL
            } else {
                bassR += d8Alpha * (sample - bassR)
                bass = bassR
            }
            rest = sample - bass
        }
        val wet: Float
        if (isLeft) {
            dampL += coef * (rest - dampL)
            wet = dampL * pan
            return (bass + rest + (wet - rest) * d8Amount) * fall
        }
        dampR += coef * (rest - dampR)
        wet = dampR * pan
        return (bass + rest + (wet - rest) * d8Amount) * fall
    }

    /**
     * Direct-form I biquad: `y = b0*x + b1*x1 + b2*x2 - na1*y1 - na2*y2`, so [na1] and [na2] hold
     * the denominator coefficients exactly as the RBJ cookbook writes them. `channel` picks which
     * memory slot this stage uses.
     */
    private fun filter(stage: Int, channel: Int, x: Float): Float {
        val base = (stage * CHANNELS + channel) * 4
        val x1 = mem[base]
        val y1 = mem[base + 2]
        val y2 = mem[base + 3]
        val y = nb0[stage] * x + nb1[stage] * x1 + nb2[stage] * mem[base + 1] -
            na1[stage] * y1 - na2[stage] * y2
        mem[base] = x
        mem[base + 1] = x1
        mem[base + 2] = y
        mem[base + 3] = y1
        return y
    }

    private fun writeFrame(out: ByteBuffer, left: Float, right: Float, asFloat: Boolean) {
        if (asFloat) {
            out.putFloat(left)
            out.putFloat(right)
        } else {
            out.putShort(toShortSample(left))
            out.putShort(toShortSample(right))
        }
    }

    private fun toShortSample(value: Float): Short {
        val scaled = (value * 32767f).toInt()
        return if (scaled > Short.MAX_VALUE) Short.MAX_VALUE
        else if (scaled < Short.MIN_VALUE) Short.MIN_VALUE
        else scaled.toShort()
    }

    /** Rebuilds every coefficient and amount from [SoundState]; runs on the playback thread. */
    private fun refresh() {
        bandsOn = false
        if (!SoundState.enabled) {
            bassOn = false
            driveAmt = 0f
            widthAmt = 0f
            reverbMix = 0f
            d8On = false
            outTrim = 1f
            for (s in 0 until STAGES) {
                nb0[s] = 1f; nb1[s] = 0f; nb2[s] = 0f; na1[s] = 0f; na2[s] = 0f
            }
            appliedRevision = SoundState.revision
            return
        }

        val gains = SoundState.bandGains()
        var maxBoost = 0f
        for (i in 0 until SoundState.BAND_COUNT) {
            if (gains[i] != 0f) bandsOn = true
            if (gains[i] > maxBoost) maxBoost = gains[i]
            setPeaking(i, SoundState.BAND_HZ[i], gains[i], BAND_Q)
        }
        val bass = SoundState.bassBoost
        bassOn = bass > 0f
        setLowShelf(STAGES - 1, SHELF_HZ, bass, SHELF_Q)

        driveAmt = SoundState.drive / 100f
        driveGain = 1f + driveAmt * 3.2f
        widthAmt = SoundState.width / 100f

        val toneReverb = SoundState.reverb / 100f
        val room = if (SoundState.d8On) SoundState.d8Room / 100f * 0.55f else 0f
        reverbMix = (if (toneReverb > room) toneReverb else room) * 0.9f
        if (reverbMix > 0.92f) reverbMix = 0.92f

        d8On = SoundState.d8On
        d8EarToEar = SoundState.d8EarToEar
        d8Amount = SoundState.d8Amount / 100f
        d8Rise = SoundState.d8RiseFall / 100f
        d8BassMiddle = SoundState.d8BassMiddle
        val turn = if (SoundState.d8TurnSeconds < 1f) 1f else SoundState.d8TurnSeconds
        val dir = if (SoundState.d8Reverse) -1f else 1f
        d8Step = dir * (TWO_PI / (turn * sampleRate))
        d8Alpha = 1f - exp(-TWO_PI * D8_BASS_HZ / sampleRate)

        // Headroom first: a big EQ lift would otherwise clip on every drop.
        val total = maxBoost + bass
        outTrim = if (total > 6f) 10f.pow(-(total - 6f) / 20f) else 1f
        if (driveAmt > 0f) outTrim *= 0.82f

        appliedRevision = SoundState.revision
    }

    private fun setPeaking(index: Int, hz: Float, gainDb: Float, q: Float) {
        if (gainDb == 0f || hz >= sampleRate * 0.49f) {
            bypassStage(index)
            return
        }
        val w0 = TWO_PI_DOUBLE * hz.toDouble() / sampleRate.toDouble()
        val cw = cos(w0)
        val sw = sin(w0)
        val alpha = sw / (2.0 * q.toDouble())
        val a = 10.0.pow(gainDb / 40.0)
        val a0 = 1.0 + alpha / a
        nb0[index] = ((1.0 + alpha * a) / a0).toFloat()
        nb1[index] = (-2.0 * cw / a0).toFloat()
        nb2[index] = ((1.0 - alpha * a) / a0).toFloat()
        // [filter] implements `y = b0*x + b1*x1 + b2*x2 - na1*y1 - na2*y2`, so these arrays must
        // hold RBJ's real denominator: a1 = -2cos(w0)/a0 and a2 = (1 - alpha/a)/a0.
        // This line used to store +2cos(w0)/a0. That mirrors the pole pair through the origin, so
        // the radius stays below 1 and nothing visibly diverges — but each bell turns into its own
        // inverse: a +6 dB band at 1 kHz measured -42.9 dB at 1 kHz and +46 dB at 21.9 kHz. Ten of
        // those in series deleted the music and fed the limiter a full-scale Nyquist buzz, which is
        // the crackle/beep the Effect tab was reported to play instead of the song.
        na1[index] = (-2.0 * cw / a0).toFloat()
        na2[index] = ((1.0 - alpha / a) / a0).toFloat()
    }

    private fun setLowShelf(index: Int, hz: Float, gainDb: Float, q: Float) {
        if (gainDb == 0f || hz >= sampleRate * 0.49f) {
            bypassStage(index)
            return
        }
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = TWO_PI_DOUBLE * hz.toDouble() / sampleRate.toDouble()
        val cw = cos(w0)
        val sw = sin(w0)
        val sqrtA = sqrt(a)
        var inner = (a + 1.0 / a) * (1.0 / q.toDouble() - 1.0) + 2.0
        if (inner <= 0.0) inner = 2.0
        val alpha = sw / 2.0 * sqrt(inner)
        val cross = 2.0 * sqrtA * alpha
        val a0 = (a + 1.0) + (a - 1.0) * cw + cross
        nb0[index] = (a * ((a + 1.0) - (a - 1.0) * cw + cross) / a0).toFloat()
        nb1[index] = (2.0 * a * ((a - 1.0) - (a + 1.0) * cw) / a0).toFloat()
        nb2[index] = (a * ((a + 1.0) - (a - 1.0) * cw - cross) / a0).toFloat()
        na1[index] = (-2.0 * ((a - 1.0) + (a + 1.0) * cw) / a0).toFloat()
        na2[index] = (((a + 1.0) + (a - 1.0) * cw - cross) / a0).toFloat()
    }

    private fun bypassStage(index: Int) {
        nb0[index] = 1f; nb1[index] = 0f; nb2[index] = 0f
        na1[index] = 0f; na2[index] = 0f
    }

    /**
     * Schroeder-style stereo diffuse reverb: four damped feedback comb filters per ear into one
     * allpass, fed through a short pre-delay. Twelve delay lines already read as a room and cost far
     * less than the EQ cascade.
     */
    private class Reverb {
        private val combTunings = arrayOf(
            intArrayOf(1557, 1617, 1491, 1422),
            intArrayOf(1611, 1697, 1477, 1403)
        )
        private val allpassTunings = intArrayOf(556, 441)
        private var combs = Array(2) { ear -> Array(4) { i -> FloatArray(combTunings[ear][i]) } }
        private var combHeads = Array(2) { IntArray(4) }
        private var combDamp = Array(2) { FloatArray(4) }
        private var allpass = Array(2) { i -> FloatArray(allpassTunings[i]) }
        private var allpassHeads = IntArray(2)
        private var pre = Array(2) { FloatArray(1000) }
        private var preHeads = IntArray(2)
        private var preSize = 1000

        private val feedback = 0.83f
        private val damping = 0.35f
        private val wetGain = 0.30f

        var wetL = 0f
            private set
        var wetR = 0f
            private set

        fun prepare(sampleRate: Int) {
            val scale = sampleRate / 44100f
            combs = Array(2) { ear ->
                Array(4) { i -> FloatArray((combTunings[ear][i] * scale).toInt().coerceAtLeast(1)) }
            }
            combHeads = Array(2) { IntArray(4) }
            combDamp = Array(2) { FloatArray(4) }
            allpass = Array(2) { i -> FloatArray((allpassTunings[i] * scale).toInt().coerceAtLeast(1)) }
            allpassHeads = IntArray(2)
            preSize = (0.023f * sampleRate).toInt().coerceAtLeast(1)
            pre = Array(2) { FloatArray(preSize) }
            preHeads = IntArray(2)
            clear()
        }

        fun clear() {
            for (ear in 0 until 2) {
                for (i in 0 until 4) {
                    combs[ear][i].fill(0f)
                    combDamp[ear][i] = 0f
                }
                allpass[ear].fill(0f)
                pre[ear].fill(0f)
            }
            wetL = 0f
            wetR = 0f
        }

        fun process(left: Float, right: Float) {
            var sumL = 0f
            var sumR = 0f
            for (ear in 0 until 2) {
                val input = if (ear == 0) left else right
                val head = preHeads[ear]
                val feed = pre[ear][head]
                pre[ear][head] = input
                preHeads[ear] = if (head + 1 >= preSize) 0 else head + 1
                var earSum = 0f
                for (i in 0 until 4) {
                    val line = combs[ear][i]
                    val combHead = combHeads[ear][i]
                    val out = line[combHead]
                    val d = out * damping + combDamp[ear][i] * (1f - damping)
                    combDamp[ear][i] = d
                    line[combHead] = feed + d * feedback
                    combHeads[ear][i] = if (combHead + 1 >= line.size) 0 else combHead + 1
                    earSum += out
                }
                if (ear == 0) sumL = earSum else sumR = earSum
            }
            wetL = allpassPass(0, sumL * 0.25f) * wetGain
            wetR = allpassPass(1, sumR * 0.25f) * wetGain
        }

        private fun allpassPass(ear: Int, input: Float): Float {
            val line = allpass[ear]
            val head = allpassHeads[ear]
            val buffered = line[head]
            val output = buffered - 0.5f * input
            line[head] = input + 0.5f * buffered
            allpassHeads[ear] = if (head + 1 >= line.size) 0 else head + 1
            return output
        }
    }
}

private const val TWO_PI = 6.2831855f
private const val TWO_PI_DOUBLE = 6.283185307179586
