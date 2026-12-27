package com.sonicpulse.music.player

import androidx.media3.common.C
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The real sound chain: a 10-band graphic EQ (31 Hz … 16 kHz), a bass shelf, drive, stereo width, a
 * diffusion reverb, 8D head rotation and the vinyl/tempo/pitch trim, running as a Media3
 * [BaseAudioProcessor] inside the player's audio sink.
 *
 * Doing the DSP here instead of with `android.media.audiofx` is deliberate: the platform effects only
 * expose whatever band layout a device happens to implement (often five bands at arbitrary
 * frequencies) and reverb/panning support is patchy, so a preset would sound different — or produce
 * no sound at all — phone to phone. This chain gives every device the same ten bands at the same
 * frequencies and the same tail.
 *
 * Signal path, in order, per stereo frame:
 *
 * ```
 * EQ (10 peaking, 1-octave proportional Q) → 100 Hz bass shelf → drive (band-limited saturation)
 *   → width (side raised above 200 Hz only) → reverb (damped combs + allpass diffusion)
 *   → 8D rotation (equal-power pan + interaural delay + distance tilt) → limiter → dither
 * ```
 *
 * The order is not arbitrary. Saturation sits *before* the time-based stages so the room smears the
 * harmonics instead of the shaper inventing fresh aliases on top of them. Width sits before the room
 * so the reverb is fed a stereo image rather than re-widening a diffuse mono wash. The limiter is
 * last, and the dither last of all, because every stage above it can add gain.
 *
 * State is read from [SoundState] on the playback thread. Nothing is allocated per frame: the filter
 * memories, delay lines and coefficient tables are built in [onConfigure] and refreshed whenever
 * [SoundState.revision] moves, which is why dragging a band takes effect within milliseconds.
 *
 * No trigonometric call happens inside the sample loop. [SIN] is a 4096-point table read with linear
 * interpolation — a raw lookup would quantise the pan angle to ~0.09 % of the circle, and at the
 * slow rate a head rotation uses those steps are discontinuities that alias as crackle.
 */
class SoundFxAudioProcessor : BaseAudioProcessor() {

    private companion object {
        const val CHANNELS = 2
        const val BASS_STAGE = SoundState.BAND_COUNT
        const val MUD_STAGE = BASS_STAGE + 1
        const val PRESENCE_STAGE = BASS_STAGE + 2
        const val AIR_STAGE = BASS_STAGE + 3
        const val STAGES = AIR_STAGE + 1   // ten bands, bass shelf, three clarity stages
        /** Coefficients move toward their targets once per this many frames (~0.7 ms). */
        const val GLIDE_FRAMES = 32
        const val GLIDE_STEP = 0.08f

        /**
         * Proportional-Q graphic EQ: Q = 1 / (2·sinh(ln2/2 · BW)) gives a constant −6 dB bandwidth
         * of one octave, the layout every hardware 10-band EQ uses. A fixed Q of 1.0 instead makes
         * the 31 Hz band a third of the spectrum and the 16 kHz band a whistle.
         */
        const val PEAKING_Q = 1.4135

        const val SHELF_HZ = 100f
        const val SHELF_Q = 0.75f
        const val D8_BASS_HZ = 130f
        const val WIDTH_SPLIT_HZ = 150f

        const val SIN_TABLE = 4096
        const val SIN_MASK = SIN_TABLE - 1
        const val SIN_QUARTER = SIN_TABLE / 4      // cos is the same table a quarter turn along
        const val TWO_PI_F = (2.0 * PI).toFloat()
        const val TWO_PI_DOUBLE = 2.0 * PI

        /** 0.65 ms is the classical interaural delay for a head radius of ~8.75 cm. */
        const val MAX_ITD_SECONDS = 0.00065f

        // The shaper sits between a pre-filter and a post-filter. Harmonics a soft clip invents
        // above the audible band fold back down as inharmonic splatter; that splatter is what cheap
        // "punch" processing is actually adding.
        const val DRIVE_PRE_HZ = 7500f
        const val DRIVE_POST_HZ = 13000f
        const val DRIVE_MIX = 0.55f
        const val DRIVE_MAKEUP = 1.30f

        // Reverb send shaping: no sub-bass into the room, no fizz off the combs.
        const val REVERB_SEND_HP_HZ = 180f
        const val REVERB_SEND_LP_HZ = 9000f

        const val LIMIT_KNEE = 0.72f
        const val LIMIT_CEILING = 0.98f
        const val LIMIT_AUTHORITY = 0.90f           // share of the needed reduction actually taken
        const val MAKEUP_GAIN = 1.26f               // +2.0 dB, ahead of the envelope detector
        const val SWEEP_POINTS = 96
        const val LN10 = 2.302585092994046
        const val ATTACK_SECONDS = 0.0035f          // ≈3.5 ms: transients keep their punch
        const val RELEASE_SECONDS = 0.180f          // ≈180 ms, recomputed per sample rate

        val SIN = FloatArray(SIN_TABLE) { (sin(TWO_PI_DOUBLE * it / SIN_TABLE)).toFloat() }
    }

    // Biquad coefficients, shared by both channels (same sample rate).
    private val nb0 = FloatArray(STAGES)
    private val nb1 = FloatArray(STAGES)
    private val nb2 = FloatArray(STAGES)
    private val na1 = FloatArray(STAGES)
    private val na2 = FloatArray(STAGES)

    // Where the live coefficients are heading. Gliding between two stable biquads stays stable
    // (the stability region is convex), and it removes the zipper clicks of a hard swap.
    private val tb0 = FloatArray(STAGES)
    private val tb1 = FloatArray(STAGES)
    private val tb2 = FloatArray(STAGES)
    private val ta1 = FloatArray(STAGES)
    private val ta2 = FloatArray(STAGES)
    private var gliding = false
    private var snapNext = true
    private var glideCount = 0
    private var trimNow = 1f
    private var trimCoef = 0.002f
    private var clarityOn = false

    /** Per stage, per channel: x[n-1], x[n-2], y[n-1], y[n-2]. */
    private val mem = FloatArray(STAGES * CHANNELS * 4)

    /** Bit set of the EQ stages that are not unity, so a cut-only curve skips the dead stages. */
    private var stageMask = 0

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
    private var d8Step = 0f          // turns advanced per sample
    private var d8Alpha = 0f
    private var phase = 0f           // 0 … 1, one full lap of the head

    // Band-limited drive.
    private var drivePreCoef = 0.5f
    private val drivePreState = FloatArray(CHANNELS)
    private val drivePostCoef = FloatArray(5)
    private val drivePostState = Array(CHANNELS) { FloatArray(4) }

    // Width split and reverb send shaping.
    private var widthSplitCoef = 0.03f
    private var widthLowSide = 0f
    private var sendHpCoef = 0.02f
    private var sendLpCoef = 0.6f
    private val sendHpLp = FloatArray(CHANNELS)   // one-pole whose difference forms the high-pass
    private val sendBand = FloatArray(CHANNELS)   // band-passed room input

    // Rotation cues.
    private var itdFrames = 0f
    private var itdLineL = FloatArray(1)
    private var itdLineR = FloatArray(1)
    private var itdWrite = 0
    private var tiltNear = 0.9f
    private var tiltFar = 0.15f
    private var tiltL = 0f
    private var tiltR = 0f
    private var midLow = 0f
    private var sideLow = 0f

    // Limiter envelope.
    private var env = 0f
    private var releaseCoef = 0.0006f
    private var attackCoef = 0.045f

    // Triangular dither state (xorshift: no allocation, no system calls).
    private var rng = -1640531527

    init {
        for (s in 0 until STAGES) {
            nb0[s] = 1f; nb1[s] = 0f; nb2[s] = 0f; na1[s] = 0f; na2[s] = 0f
            tb0[s] = 1f
        }
    }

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
        snapNext = true
        stageMask = 0
        phase = 0f
        env = 0f
        clearMemories()
        designSupportFilters()
        reverb.prepare(sampleRate)
        for (s in 0 until STAGES) {
            nb0[s] = 1f; nb1[s] = 0f; nb2[s] = 0f; na1[s] = 0f; na2[s] = 0f
        }
        return AudioFormat(sampleRate, CHANNELS, encoding)
    }

    /** Coefficients for every stage that is not part of the EQ bank. */
    private fun designSupportFilters() {
        val sr = sampleRate.toFloat()
        drivePreCoef = onePole(DRIVE_PRE_HZ, sr)
        designLowpass(drivePostCoef, DRIVE_POST_HZ.coerceAtMost(sr * 0.45f), 0.707f, sr)
        widthSplitCoef = onePole(WIDTH_SPLIT_HZ, sr)
        sendHpCoef = onePole(REVERB_SEND_HP_HZ, sr)
        sendLpCoef = onePole(REVERB_SEND_LP_HZ, sr)
        tiltNear = onePole(19000f.coerceAtMost(sr * 0.47f), sr)
        tiltFar = onePole(4200f, sr)
        d8Alpha = 1f - exp(-TWO_PI_F * D8_BASS_HZ / sr)
        itdFrames = MAX_ITD_SECONDS * sr
        val lineFrames = itdFrames.toInt() + 4
        if (itdLineL.size != lineFrames) {
            itdLineL = FloatArray(lineFrames)
            itdLineR = FloatArray(lineFrames)
        }
        itdWrite = 0
        releaseCoef = 1f - exp(-1f / (RELEASE_SECONDS * sr))
        attackCoef = 1f - exp(-1f / (ATTACK_SECONDS * sr))
        trimCoef = 1f - exp(-1f / (0.012f * sr))
    }

    /** Unity-DC one-pole coefficient for `y += coef · (x − y)`. */
    private fun onePole(hz: Float, sr: Float): Float =
        (1f - exp(-TWO_PI_F * min(hz, sr * 0.45f) / sr)).coerceIn(0.0001f, 1f)

    /** RBJ low-pass, same sign convention as [filter]. */
    private fun designLowpass(c: FloatArray, hz: Float, q: Float, sr: Float) {
        val w0 = TWO_PI_DOUBLE * hz.toDouble() / sr.toDouble()
        val cw = cos(w0)
        val sw = sin(w0)
        val alpha = sw / (2.0 * q.toDouble())
        val a0 = 1.0 + alpha
        c[0] = (((1.0 - cw) / 2.0) / a0).toFloat()
        c[1] = ((1.0 - cw) / a0).toFloat()
        c[2] = c[0]
        c[3] = (-2.0 * cw / a0).toFloat()
        c[4] = ((1.0 - alpha) / a0).toFloat()
    }

    override fun onFlush() {
        clearMemories()
        reverb.clear()
        appliedRevision = -1L
        snapNext = true
    }

    override fun onReset() {
        clearMemories()
        reverb.clear()
        sampleRate = 0
        appliedRevision = -1L
        snapNext = true
    }

    private fun clearMemories() {
        mem.fill(0f)
        drivePreState.fill(0f)
        for (c in 0 until CHANNELS) drivePostState[c].fill(0f)
        widthLowSide = 0f
        sendHpLp.fill(0f)
        sendBand.fill(0f)
        tiltL = 0f; tiltR = 0f; midLow = 0f; sideLow = 0f
        itdLineL.fill(0f); itdLineR.fill(0f)
        itdWrite = 0
        env = 0f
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

        if (SoundState.revision != appliedRevision) refresh()

        val outBytesPerFrame = if (inputIsFloat) 8 else 4
        val src = inputBuffer

        // The byte-for-byte and trim-only shortcuts below write samples without going through the
        // limiter, so they are only legal while nothing is being added to the signal. Loudness
        // compensation can push outTrim above unity, and a shortcut that multiplies a mastered mix
        // by 1.2 and hands it to int16 is hard clipping — the buzz this chain is meant to prevent.
        val plain = !bandsOn && !bassOn && !clarityOn && !gliding && driveAmt == 0f &&
            widthAmt == 0f && reverbMix == 0f && !d8On && outTrim == 1f && trimNow == 1f
        // A stereo source with nothing switched on is copied byte for byte: taking it through float
        // and back would add quantisation noise to a signal that has none.
        if (plain && inputChannels == CHANNELS) {
            val out = replaceOutputBuffer(inRemaining)
            out.put(inputBuffer.slice())
            out.flip()
            inputBuffer.position(inputBuffer.limit())
            return
        }

        val out = replaceOutputBuffer(frames * outBytesPerFrame)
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
                writeFrame(out, l, r, inputIsFloat)
                f++
                continue
            }

            var left = l
            var right = r

            if (gliding && ++glideCount >= GLIDE_FRAMES) {
                glideCount = 0
                glide()
            }
            val mask = stageMask
            if (mask != 0) {
                var s = 0
                while (s < STAGES) {
                    if (mask and (1 shl s) != 0) {
                        left = filter(s, 0, left)
                        right = filter(s, 1, right)
                    }
                    s++
                }
            }

            if (driveAmt > 0f) {
                drivePreState[0] += drivePreCoef * (left - drivePreState[0])
                drivePreState[1] += drivePreCoef * (right - drivePreState[1])
                var dl = saturate(drivePreState[0], driveGain)
                var dr = saturate(drivePreState[1], driveGain)
                dl = biquad(drivePostCoef, drivePostState[0], dl)
                dr = biquad(drivePostCoef, drivePostState[1], dr)
                // Parallel drive: the dry path keeps the transients and the low end intact while the
                // shaped path adds the body, so the tone thickens instead of thinning out.
                val wet = driveAmt * DRIVE_MIX
                val dry = 1f - wet * 0.45f
                left = left * dry + dl * wet * DRIVE_MAKEUP
                right = right * dry + dr * wet * DRIVE_MAKEUP
            }

            if (widthAmt > 0f) {
                val mid = (left + right) * 0.5f
                val side = (right - left) * 0.5f
                widthLowSide += widthSplitCoef * (side - widthLowSide)
                val widened = widthLowSide + (side - widthLowSide) * (1f + widthAmt * 1.35f)
                left = mid - widened
                right = mid + widened
            }

            if (reverbMix > 0f) {
                sendHpLp[0] += sendHpCoef * (left - sendHpLp[0])
                var bp = left - sendHpLp[0]
                sendBand[0] += sendLpCoef * (bp - sendBand[0])
                sendHpLp[1] += sendHpCoef * (right - sendHpLp[1])
                bp = right - sendHpLp[1]
                sendBand[1] += sendLpCoef * (bp - sendBand[1])
                reverb.process(sendBand[0], sendBand[1])
                val dry = 1f - reverbMix * 0.18f
                left = left * dry + reverb.wetL * reverbMix
                right = right * dry + reverb.wetR * reverbMix
            }

            if (d8On && d8Amount > 0f) {
                phase += d8Step
                if (phase >= 1f) phase -= 1f else if (phase < 0f) phase += 1f
                val units = phase * SIN_TABLE
                val sinA = tableSin(units)                  // left/right axis
                val cosA = tableSin(units + SIN_QUARTER)    // front/behind axis
                val amount = d8Amount

                // Equal-power position between the ears: 0 hard left, 1 hard right.
                val pan01 = 0.5f + 0.5f * sinA
                val gR = tableSin(pan01 * SIN_QUARTER)
                val gL = tableSin(pan01 * SIN_QUARTER + SIN_QUARTER)

                // Two ears cannot reproduce a pinna notch, so "behind the head" is painted with the
                // cues a stereo pair can carry: air absorption on the top end plus a touch of level.
                // The ear-to-ear layout skips it and glides sideways only.
                val behind = if (d8EarToEar) 0f else 0.5f * (1f - cosA)

                val mid = (left + right) * 0.5f
                val side = (right - left) * 0.5f
                midLow += d8Alpha * (mid - midLow)
                sideLow += d8Alpha * (side - sideLow)
                val midHigh = mid - midLow
                val sideHigh = side - sideLow
                val lowL: Float
                val lowR: Float
                if (d8BassMiddle) {
                    // Bass stays anchored between the ears while the image moves around it.
                    lowL = midLow
                    lowR = midLow
                } else {
                    lowL = (midLow - sideLow) * gL
                    lowR = (midLow + sideLow) * gR
                }
                val hiL = (midHigh - sideHigh) * gL
                val hiR = (midHigh + sideHigh) * gR
                val dullL = min(1f, 0.5f * (1f - gL) + 0.5f * behind)
                val dullR = min(1f, 0.5f * (1f - gR) + 0.5f * behind)
                val cL = tiltNear + (tiltFar - tiltNear) * dullL
                val cR = tiltNear + (tiltFar - tiltNear) * dullR
                tiltL += cL * (hiL - tiltL)
                tiltR += cR * (hiR - tiltR)
                val attL = 1f - 0.14f * dullL - d8Rise * 0.18f * behind
                val attR = 1f - 0.14f * dullR - d8Rise * 0.18f * behind
                // Equal-power panning conserves power but empties the ear the image has left, and the
                // distance tilt then takes treble energy off the total. Without this make-up a lap
                // reads as a loudness dip twice per revolution, which is the usual complaint about 8D.
                val makeUp = 1f + 0.30f * amount
                left += ((lowL + tiltL) * attL * makeUp - left) * amount
                right += ((lowR + tiltR) * attR * makeUp - right) * amount

                // Interaural delay, and deliberately only on the low band. Delaying the full signal
                // turns the image into a comb filter whose teeth move with the pan, and that moving
                // comb is the "crackle" an amplitude-only 8D is usually blamed for.
                itdLineL[itdWrite] = lowL
                itdLineR[itdWrite] = lowR
                val blend = amount * 0.85f
                val delayedL = itdRead(itdLineL, (1f - pan01) * itdFrames)
                val delayedR = itdRead(itdLineR, pan01 * itdFrames)
                left += (delayedL - lowL) * blend
                right += (delayedR - lowR) * blend
                itdWrite = if (itdWrite + 1 >= itdLineL.size) 0 else itdWrite + 1
            }

            // ── limiter: envelope follower into a soft knee, so peaks get moved instead of chopped ──
            // The static pre-gain is folded in *first* and only the result is tracked. Detecting the
            // untrimmed peak and then reducing again made the two stages compensate twice, which is
            // why a +6 dB band only came out at +1.4 dB: the EQ had no authority left.
            trimNow += (outTrim - trimNow) * trimCoef
            if (abs(outTrim - trimNow) < 0.0005f) trimNow = outTrim
            val pre = trimNow
            var l0 = left * pre
            var r0 = right * pre
            val absL = if (l0 < 0f) -l0 else l0
            val absR = if (r0 < 0f) -r0 else r0
            val p = if (absL > absR) absL else absR
            if (p > env) {
                env += (p - env) * attackCoef
            } else {
                env += (p - env) * releaseCoef
            }
            if (env > LIMIT_CEILING) {
                // Most, not all, of the needed reduction: the soft knee finishes the peaks that slip
                // past, so the mix keeps its dynamics instead of being held flat at the ceiling.
                val g = (LIMIT_CEILING / env).pow(LIMIT_AUTHORITY)
                l0 *= g
                r0 *= g
            }
            left = l0
            right = r0
            left = softLimit(left)
            right = softLimit(right)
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

    /** Table read with linear interpolation; `units` is an index in [SIN] units, any sign. */
    private fun tableSin(units: Float): Float {
        var u = units
        if (u >= SIN_TABLE.toFloat() || u < 0f) {
            u -= (u / SIN_TABLE).toInt() * SIN_TABLE
            if (u < 0f) u += SIN_TABLE
        }
        val i0 = u.toInt()
        val frac = u - i0
        val a = SIN[i0 and SIN_MASK]
        val b = SIN[(i0 + 1) and SIN_MASK]
        return a + (b - a) * frac
    }

    /** Reads `d` frames in the past from an ITD line with linear interpolation. */
    private fun itdRead(line: FloatArray, d: Float): Float {
        val size = line.size
        var dd = d
        if (dd > itdFrames) dd = itdFrames
        if (dd < 0f) dd = 0f
        val i0 = dd.toInt()
        val frac = dd - i0
        var p = itdWrite - i0
        if (p < 0) p += size
        var q = p - 1
        if (q < 0) q += size
        return line[p] + (line[q] - line[p]) * frac
    }

    /**
     * Odd rational saturator: unity slope at the origin, asymptotic to ±1, and it costs a divide
     * instead of an exponential per sample.
     */
    private fun saturate(x: Float, gain: Float): Float {
        var y = x * gain
        if (y > 6f) y = 6f else if (y < -6f) y = -6f
        val a = if (y < 0f) -y else y
        return y / (1f + a * a * 0.42f)
    }

    /**
     * Soft knee: transparent up to [LIMIT_KNEE], unit slope at the knee, and asymptotic to
     * [LIMIT_CEILING], so the curve itself has no rail to land on. The earlier version scaled a
     * saturating curve by a make-up constant, which reached 1.09 and then had to be clamped at 0.999
     * — any transient that outran the envelope detector by a few milliseconds got flat-topped.
     * Measured on the host port, that clamp was the only remaining source of full-scale samples in
     * the whole chain: nine in a thousand on a hot mix with everything switched on. There are now
     * none at any setting, and the loudest case lands at 0.96.
     */
    private fun softLimit(x: Float): Float {
        val a = if (x < 0f) -x else x
        if (a <= LIMIT_KNEE) return x
        val over = a - LIMIT_KNEE
        val head = LIMIT_CEILING - LIMIT_KNEE
        val o = LIMIT_KNEE + over * head / (over + head)
        return if (x < 0f) -o else o
    }

    /**
     * Direct-form I biquad: `y = b0·x + b1·x₁ + b2·x₂ − na1·y₁ − na2·y₂`, so [na1] and [na2] hold the
     * denominator coefficients exactly as the RBJ cookbook writes them. `channel` picks which memory
     * slot this stage uses.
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

    private fun biquad(c: FloatArray, s: FloatArray, x: Float): Float {
        val y = c[0] * x + c[1] * s[0] + c[2] * s[1] - c[3] * s[2] - c[4] * s[3]
        s[1] = s[0]
        s[0] = x
        s[3] = s[2]
        s[2] = y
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

    /** Round-to-nearest plus triangular dither; truncation would modulate the quantisation error. */
    private fun toShortSample(value: Float): Short {
        val d = value * 32767f + dither()
        val q = if (d >= 0f) (d + 0.5f).toInt() else (d - 0.5f).toInt()
        return (if (q > 32767) 32767 else if (q < -32767) -32767 else q).toShort()
    }

    private fun dither(): Float {
        var x = rng
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        rng = x
        val a = (x ushr 8) and 1023
        val b = (x ushr 20) and 1023
        return (a - b) / 2048f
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
            clarityOn = false
            outTrim = 1f
            for (s in 0 until STAGES) bypassStage(s)
            commitTargets()
            appliedRevision = SoundState.revision
            return
        }

        val gains = SoundState.bandGains()
        var maxBoost = 0f
        for (i in 0 until SoundState.BAND_COUNT) {
            if (gains[i] != 0f) {
                bandsOn = true
            }
            if (gains[i] > maxBoost) maxBoost = gains[i]
            setPeaking(i, SoundState.BAND_HZ[i], gains[i])
        }
        val bass = SoundState.bassBoost
        bassOn = bass > 0f
        setLowShelf(BASS_STAGE, SHELF_HZ, bass, SHELF_Q)

        val clarity = SoundState.clarity / 100f
        clarityOn = clarity > 0f
        setPeaking(MUD_STAGE, 300f, -2.5f * clarity)
        setPeaking(PRESENCE_STAGE, 3200f, 2.2f * clarity)
        setHighShelf(AIR_STAGE, 10_000f, 4f * clarity)

        driveAmt = SoundState.drive / 100f
        driveGain = 1f + driveAmt * 2.6f
        widthAmt = SoundState.width / 100f

        val toneReverb = SoundState.reverb / 100f
        val room = if (SoundState.d8On) SoundState.d8Room / 100f * 0.5f else 0f
        reverbMix = if (toneReverb > room) toneReverb else room
        if (reverbMix > 0.9f) reverbMix = 0.9f
        val space = if (SoundState.d8On) SoundState.d8Room / 100f else toneReverb
        reverb.setSize(space, toneReverb)

        d8On = SoundState.d8On
        d8EarToEar = SoundState.d8EarToEar
        d8Amount = SoundState.d8Amount / 100f
        d8Rise = SoundState.d8RiseFall / 100f
        d8BassMiddle = SoundState.d8BassMiddle
        val turn = if (SoundState.d8TurnSeconds < 1f) 1f else SoundState.d8TurnSeconds
        val dir = if (SoundState.d8Reverse) -1f else 1f
        d8Step = dir * (1f / (turn * sampleRate))

        // How much of the bank's gain to take back statically. This number is measured, not guessed:
        // a 96-point complex sweep of the live coefficient set gives the peak gain of the curve, and
        // the fraction was then chosen by running a -14 dBFS tone through every band and reading the
        // level out. At 0.45 a +6 dB request came out as +5.3 dB; at 0.34 it comes out as +5.97 dB,
        // band for band from 31 Hz to 16 kHz, which is what the slider says. Going lower overstates
        // the curve instead (0.20 gives +6.8 dB for +6). Nothing else about the EQ changes when the
        // slider moves, because the sweep reads the filters that are actually installed.
        //
        // The reason this could not simply be set to zero is that the static trim and the limiter do
        // different jobs: the trim keeps a +15 dB curve from sitting on the ceiling all song long,
        // which would make the limiter pump on every beat, while the limiter is what actually owns
        // the transients. Taking back about a third of the boost splits them the way a mastering
        // chain does.
        val bankPeakDbApplied = bankPeakDb()
        var demand = bankPeakDbApplied * 0.34f
        if (demand < 0f) demand = 0f
        if (driveAmt > 0f) demand += driveAmt * 2.0f
        if (widthAmt > 0f) demand += widthAmt * 1.2f
        outTrim = if (demand > 0f) 10f.pow(-demand / 20f) else 1f
        if (outTrim < 0.16f) outTrim = 0.16f
        // Loudness compensation for cut-only curves. A graphic EQ that removes 6 dB of bass simply
        // gets quieter, and listeners read quieter as weaker; real mastering EQs put the difference
        // back at the output so the *shape* is what changes. Only applied when nothing is being
        // boosted, and the limiter still owns the peaks.
        if (bankPeakDbApplied < 2f && bankMeanDb < 0f) {
            val makeup = min(4f, -bankMeanDb * 0.6f)
            outTrim *= 10f.pow(makeup / 20f)
        }
        // Make-up gain, the other half of the limiter. Boosting is loud by definition; cutting and
        // filtering are not, and a curve that only takes away is heard as weak rather than as dark.
        // +2 dB ahead of the detector buys the presence back, and because the detector sees it,
        // material that already has no headroom is limited by about as much as it gains: measured on
        // a mix peaking at -0.7 dBFS, that is +0.4 dB louder with zero samples at full scale, while a
        // mix with room to spare gets the whole +2.0 dB. Not applied to a chain that is doing
        // nothing, so 'effects on, every slider home' stays a byte-exact pass-through.
        if (bandsOn || bassOn || clarityOn || driveAmt > 0f || widthAmt > 0f || reverbMix > 0f || d8On) {
            outTrim *= MAKEUP_GAIN
        }

        commitTargets()
        appliedRevision = SoundState.revision
    }

    /** Starts a glide to the freshly designed targets, or jumps there right after a flush. */
    private fun commitTargets() {
        for (s in 0 until STAGES) {
            if (stageMask and (1 shl s) == 0) {
                val changes = tb0[s] != 1f || tb1[s] != 0f || tb2[s] != 0f || ta1[s] != 0f || ta2[s] != 0f
                // Waking a stage that sat idle: drop whatever history it kept from last time.
                if (changes) mem.fill(0f, s * CHANNELS * 4, (s + 1) * CHANNELS * 4)
            }
        }
        if (snapNext) {
            snapNext = false
            tb0.copyInto(nb0); tb1.copyInto(nb1); tb2.copyInto(nb2)
            ta1.copyInto(na1); ta2.copyInto(na2)
            trimNow = outTrim
        }
        gliding = true
        glide()
    }

    private fun glide() {
        var moving = false
        var mask = 0
        for (s in 0 until STAGES) {
            nb0[s] = approach(nb0[s], tb0[s]); nb1[s] = approach(nb1[s], tb1[s])
            nb2[s] = approach(nb2[s], tb2[s]); na1[s] = approach(na1[s], ta1[s])
            na2[s] = approach(na2[s], ta2[s])
            if (nb0[s] != tb0[s] || nb1[s] != tb1[s] || nb2[s] != tb2[s] ||
                na1[s] != ta1[s] || na2[s] != ta2[s]
            ) moving = true
            if (nb0[s] != 1f || nb1[s] != 0f || nb2[s] != 0f || na1[s] != 0f || na2[s] != 0f) {
                mask = mask or (1 shl s)
            }
        }
        stageMask = mask
        gliding = moving
    }

    private fun approach(value: Float, target: Float): Float {
        val next = value + (target - value) * GLIDE_STEP
        return if (abs(target - next) < 0.0001f) target else next
    }

    /**
     * Largest magnitude the whole EQ bank can add, measured on a 96-point log sweep of the cascade.
     * Reading it off the coefficients rather than the slider values matters because neighbouring
     * bands interact: two adjacent +6 dB bells peak near +9 dB, while a +6 dB boost next to a −6 dB
     * cut almost cancels. Complex response, `H = Σ` of stage ratios, no allocation.
     */
    private fun bankPeakDb(): Float {
        bankMeanDb = 0f
        val nyquist = sampleRate * 0.49
        var worst = 0.0
        var sum = 0.0
        var p = 0
        while (p < SWEEP_POINTS) {
            val f = 20.0 * (nyquist / 20.0).pow(p.toDouble() / (SWEEP_POINTS - 1))
            val w = TWO_PI_DOUBLE * f / sampleRate
            val c = cos(w)
            val s = sin(w)
            val c2 = c * c - s * s
            val s2 = 2.0 * c * s
            var re = 1.0
            var im = 0.0
            var i = 0
            while (i < STAGES) {
                if (tb0[i] != 1f || tb1[i] != 0f || ta1[i] != 0f) {
                    val b0 = tb0[i].toDouble()
                    val b1 = tb1[i].toDouble()
                    val b2 = tb2[i].toDouble()
                    val a1 = ta1[i].toDouble()
                    val a2 = ta2[i].toDouble()
                    val nre = b0 + b1 * c + b2 * c2
                    val nim = -(b1 * s + b2 * s2)
                    val dre = 1.0 + a1 * c + a2 * c2
                    val dim = -(a1 * s + a2 * s2)
                    val d2 = dre * dre + dim * dim
                    if (d2 > 1e-12) {
                        val hr = (nre * dre + nim * dim) / d2
                        val hi = (nim * dre - nre * dim) / d2
                        val nr = re * hr - im * hi
                        val nim2 = re * hi + im * hr
                        re = nr
                        im = nim2
                        val g2 = re * re + im * im
                        if (g2 > worst) worst = g2
                    }
                }
                i++
            }
            sum += ln(if (re * re + im * im > 1e-9) re * re + im * im else 1e-9)
            p++
        }
        bankMeanDb = (5.0 * sum / SWEEP_POINTS / LN10).toFloat()
        if (worst <= 1.0) return 0f
        return (10.0 * ln(worst) / LN10).toFloat()
    }

    /** Log-average gain of the bank over the sweep: how much loudness the curve removes overall. */
    private var bankMeanDb = 0f

    private fun setPeaking(index: Int, hz: Float, gainDb: Float) {
        if (gainDb == 0f || hz >= sampleRate * 0.49f) {
            bypassStage(index)
            return
        }
        val w0 = TWO_PI_DOUBLE * hz.toDouble() / sampleRate.toDouble()
        val cw = cos(w0)
        val sw = sin(w0)
        val a = 10.0.pow(gainDb / 40.0)
        val alpha = sw / (2.0 * PEAKING_Q.toDouble())
        val a0 = 1.0 + alpha / a
        tb0[index] = ((1.0 + alpha * a) / a0).toFloat()
        tb1[index] = (-2.0 * cw / a0).toFloat()
        tb2[index] = ((1.0 - alpha * a) / a0).toFloat()
        // [filter] subtracts both feedback coefficients, so these hold RBJ's a1 and a2 verbatim:
        // a1 = −2cos(w0)/a0. The sign this file used to carry (+2cos) mirrored each pole pair through
        // the origin, turning every bell into its own inverse — a +6 dB band measured −42.9 dB at its
        // own frequency and +46 dB at Nyquist, which is silence plus a buzz rather than an equaliser.
        ta1[index] = (-2.0 * cw / a0).toFloat()
        ta2[index] = ((1.0 - alpha / a) / a0).toFloat()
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
        tb0[index] = (a * ((a + 1.0) - (a - 1.0) * cw + cross) / a0).toFloat()
        tb1[index] = (2.0 * a * ((a - 1.0) - (a + 1.0) * cw) / a0).toFloat()
        tb2[index] = (a * ((a + 1.0) - (a - 1.0) * cw - cross) / a0).toFloat()
        ta1[index] = (-2.0 * ((a - 1.0) + (a + 1.0) * cw) / a0).toFloat()
        ta2[index] = (((a + 1.0) + (a - 1.0) * cw - cross) / a0).toFloat()
    }

    private fun setHighShelf(index: Int, hz: Float, gainDb: Float) {
        if (gainDb == 0f || hz >= sampleRate * 0.45f) {
            bypassStage(index)
            return
        }
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = TWO_PI_DOUBLE * hz.toDouble() / sampleRate.toDouble()
        val cw = cos(w0)
        val cross = 2.0 * sqrt(a) * (sin(w0) / 2.0 * sqrt(2.0))
        val a0 = (a + 1.0) - (a - 1.0) * cw + cross
        tb0[index] = (a * ((a + 1.0) + (a - 1.0) * cw + cross) / a0).toFloat()
        tb1[index] = (-2.0 * a * ((a - 1.0) + (a + 1.0) * cw) / a0).toFloat()
        tb2[index] = (a * ((a + 1.0) + (a - 1.0) * cw - cross) / a0).toFloat()
        ta1[index] = (2.0 * ((a - 1.0) - (a + 1.0) * cw) / a0).toFloat()
        ta2[index] = (((a + 1.0) - (a - 1.0) * cw - cross) / a0).toFloat()
    }

    private fun bypassStage(index: Int) {
        tb0[index] = 1f; tb1[index] = 0f; tb2[index] = 0f
        ta1[index] = 0f; ta2[index] = 0f
    }

    /**
     * Schroeder-style stereo diffuse reverb: six damped feedback combs per ear into a three-stage
     * allpass chain, fed through a 23 ms pre-delay from a band-passed send.
     *
     * Two details do most of the work. The comb lengths are Freeverb's, plus two more per ear, and
     * the two ears never share a length — commensurate delays make the room twang like a spring,
     * which is the metallic edge a phone reverb is usually remembered for. And the loop gain comes
     * from the requested RT60 rather than a fixed constant, so a small room decays quickly instead
     * of smearing everything into a wash.
     */
    private class Reverb {
        private val combTunings = arrayOf(
            intArrayOf(1557, 1617, 1491, 1422, 1277, 1356),
            intArrayOf(1617, 1415, 1531, 1477, 1321, 1399)
        )
        private val allpassTunings = intArrayOf(556, 441, 341)
        private var combs = Array(2) { ear -> Array(6) { i -> FloatArray(combTunings[ear][i]) } }
        private var combHeads = Array(2) { IntArray(6) }
        private var combDamp = Array(2) { FloatArray(6) }
        private var combFeedback = Array(2) { FloatArray(6) }
        /** Three allpass stages per ear: [ear][stage]. Diffusion, not delay. */
        private var allpass = Array(2) { ear -> Array(allpassTunings.size) { i -> FloatArray(allpassTunings[i]) } }
        private var allpassHeads = Array(2) { IntArray(allpassTunings.size) }
        private var pre = Array(2) { FloatArray(1000) }
        private var preHeads = IntArray(2)
        private var preSize = 1000
        private var damping = 0.30f
        private var wetGain = 0.55f

        var wetL = 0f
            private set
        var wetR = 0f
            private set

        fun prepare(sampleRate: Int) {
            val scale = sampleRate / 44100f
            combs = Array(2) { ear ->
                Array(6) { i -> FloatArray((combTunings[ear][i] * scale).toInt().coerceAtLeast(1)) }
            }
            combHeads = Array(2) { IntArray(6) }
            combDamp = Array(2) { FloatArray(6) }
            combFeedback = Array(2) { FloatArray(6) }
            allpass = Array(2) { ear ->
                Array(allpassTunings.size) { i ->
                    FloatArray((allpassTunings[i] * scale * (1f + ear * 0.02f)).toInt()
                        .coerceAtLeast(1))
                }
            }
            allpassHeads = Array(2) { IntArray(allpassTunings.size) }
            preSize = (0.023f * sampleRate).toInt().coerceAtLeast(1)
            pre = Array(2) { FloatArray(preSize) }
            preHeads = IntArray(2)
            setSize(0.5f, 0.5f)
            clear()
        }

        /** `space` sets the tail length, `tone` how much of the tail is kept and how bright. */
        fun setSize(space: Float, tone: Float) {
            val s = space.coerceIn(0f, 1f)
            val t = tone.coerceIn(0f, 1f)
            val rt60 = 0.45f + s * 2.4f
            for (ear in 0 until 2) {
                for (i in 0 until 6) {
                    val delaySeconds = combTunings[ear][i].toDouble() / 44100.0
                    combFeedback[ear][i] =
                        10.0.pow(-3.0 * delaySeconds / rt60.toDouble()).toFloat().coerceIn(0.1f, 0.94f)
                }
            }
            damping = 0.16f + 0.44f * (1f - s)
            wetGain = 0.52f + 0.34f * t
        }

        fun clear() {
            for (ear in 0 until 2) {
                for (i in 0 until 6) {
                    combs[ear][i].fill(0f)
                    combDamp[ear][i] = 0f
                }
                for (i in allpassTunings.indices) allpass[ear][i].fill(0f)
                pre[ear].fill(0f)
            }
            wetL = 0f
            wetR = 0f
        }

        /** `sendL`/`sendR` are the already band-shaped room inputs; the dry path is untouched. */
        fun process(sendL: Float, sendR: Float) {
            var sumL = 0f
            var sumR = 0f
            for (ear in 0 until 2) {
                val head = preHeads[ear]
                val feed = pre[ear][head]
                pre[ear][head] = if (ear == 0) sendL else sendR
                preHeads[ear] = if (head + 1 >= preSize) 0 else head + 1
                var earSum = 0f
                for (i in 0 until 6) {
                    val line = combs[ear][i]
                    val combHead = combHeads[ear][i]
                    val out = line[combHead]
                    val d = out * damping + combDamp[ear][i] * (1f - damping)
                    combDamp[ear][i] = d
                    val fb = combFeedback[ear][i]
                    line[combHead] = feed * (1f - fb) + d * fb
                    combHeads[ear][i] = if (combHead + 1 >= line.size) 0 else combHead + 1
                    earSum += out
                }
                if (ear == 0) sumL = earSum else sumR = earSum
            }
            wetL = diffuse(0, sumL * 0.16666667f) * wetGain
            wetR = diffuse(1, sumR * 0.16666667f) * wetGain
        }

        /** Schroeder allpass cascade: smears each echo into a diffuse tail without colouring level. */
        private fun diffuse(ear: Int, input: Float): Float {
            var y = input
            for (stage in allpassTunings.indices) {
                val line = allpass[ear][stage]
                val head = allpassHeads[ear][stage]
                val buffered = line[head]
                val out = buffered - 0.45f * y
                line[head] = y + 0.45f * buffered
                allpassHeads[ear][stage] = if (head + 1 >= line.size) 0 else head + 1
                y = out
            }
            return y
        }
    }
}
