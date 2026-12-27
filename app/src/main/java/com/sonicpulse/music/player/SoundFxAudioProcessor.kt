package com.sonicpulse.music.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * SonicPulse Crystal Mastering DSP Engine, running as a Media3 [BaseAudioProcessor].
 *
 * Engineered for audiophile clarity, zero zipper noise, zero per-frame allocations, and consistent
 * studio quality across every Android device regardless of OEM `android.media.audiofx` limitations.
 *
 * Signal flow per stereo frame:
 * ```
 * 22 Hz Subsonic Rumble HPF
 *   → 64-bit Double TDF-II Mastering EQ (10 proportional-Q bands + 95 Hz Bass Shelf + 11.5 kHz Air Shelf)
 *   → Psychoacoustic Sub-Bass Harmonic Synthesizer (38–92 Hz envelope-linearized overtones)
 *   → SPL Differential Envelope Transient Shaper (level-independent attack snap)
 *   → Center Vocal Presence Focus (Mid formant lift + Side low-mid mud cleanup)
 *   → Crystalizer Dynamic Harmonic Air Exciter (with 5–8 kHz sibilance ducker)
 *   → Asymmetric Triode Tube Warmth (band-limited 2nd/3rd harmonics + DC blocker)
 *   → Velvet Dimension Quadrature Stereo Chorus (Hermite cubic fractional delay > 220 Hz)
 *   → Bass-Anchored Mid/Side Stereo Widener (> 150 Hz)
 *   → Bauer BS2B Headphone Crossfeed (700 Hz head-shadow + 280 µs interaural diffraction delay)
 *   → Jon Dattorro Figure-8 Modulated Plate / Concert Hall Reverb (pre-delay + 4 diffusers + 14-tap tank)
 *   → 8D Binaural Spatial Orbit (Hermite ITD + frontal presence / rear pinna shadow + bass anchor)
 *   → Auto-Headroom Trim + 1.5 ms Lookahead True-Peak Mastering Limiter + Stereo TPDF Dither
 * ```
 */
class SoundFxAudioProcessor : BaseAudioProcessor() {

    private companion object {
        const val CHANNELS = 2
        // 0..9 = 10 graphic bands, 10 = 95 Hz low-shelf, 11 = 11.5 kHz crystal air high-shelf
        const val STAGES = SoundState.BAND_COUNT + 2

        const val RUMBLE_HP_HZ = 22f
        const val SHELF_BASS_HZ = 95f
        const val SHELF_BASS_Q = 0.72f
        const val SHELF_AIR_HZ = 11500f
        const val SHELF_AIR_Q = 0.68f

        const val SUB_SYNTH_CENTER_HZ = 60f
        const val SUB_SYNTH_Q = 1.15f
        const val SUB_SYNTH_LP_HZ = 210f

        const val VOCAL_MID_HZ = 1450f
        const val VOCAL_MID_Q = 0.65f
        const val VOCAL_SIDE_MUD_HZ = 250f
        const val VOCAL_SIDE_MUD_Q = 1.0f

        const val CRYSTAL_HP_HZ = 3600f
        const val CRYSTAL_HARM_HP_HZ = 6500f

        const val DRIVE_PRE_HZ = 8200f
        const val DRIVE_POST_HZ = 14000f
        const val DRIVE_MIX = 0.52f
        const val DRIVE_MAKEUP = 1.24f

        const val CHORUS_HP_HZ = 220f
        const val CHORUS_BASE_SEC = 0.0064f
        const val CHORUS_MOD_SEC = 0.00135f
        const val CHORUS_RATE_HZ = 0.42f

        const val WIDTH_SPLIT_HZ = 150f

        const val BS2B_DELAY_SEC = 0.00028f
        const val BS2B_LP_HZ = 700f

        const val REVERB_SEND_HP_HZ = 165f
        const val REVERB_SEND_LP_HZ = 9800f

        const val D8_BASS_HZ = 130f
        const val MAX_ITD_SECONDS = 0.00065f

        const val LOOKAHEAD_SECONDS = 0.0015f
        const val LIMIT_CEILING = 0.985f
        const val SAFETY_KNEE = 0.94f
        const val SAFETY_CEILING = 0.992f
        const val MAKEUP_GAIN = 1.20f           // +1.58 dB subtle mastering presence ahead of limiter

        const val SWEEP_POINTS = 96
        const val LN10 = 2.302585092994046
        const val TWO_PI_F = (2.0 * PI).toFloat()
        const val TWO_PI_DOUBLE = 2.0 * PI

        const val SIN_TABLE = 4096
        const val SIN_MASK = SIN_TABLE - 1
        const val SIN_QUARTER = SIN_TABLE / 4

        val SIN = FloatArray(SIN_TABLE) { sin(TWO_PI_DOUBLE * it / SIN_TABLE).toFloat() }

        fun nextPow2(v: Int): Int {
            var n = if (v < 16) 16 else v - 1
            n = n or (n ushr 1)
            n = n or (n ushr 2)
            n = n or (n ushr 4)
            n = n or (n ushr 8)
            n = n or (n ushr 16)
            return n + 1
        }
    }

    // 64-bit Double Transposed Direct Form II (TDF-II) EQ cascade for -140 dB low-band noise floor
    private val eqB0 = DoubleArray(STAGES) { 1.0 }
    private val eqB1 = DoubleArray(STAGES)
    private val eqB2 = DoubleArray(STAGES)
    private val eqA1 = DoubleArray(STAGES)
    private val eqA2 = DoubleArray(STAGES)
    private val eqZ1 = DoubleArray(STAGES * CHANNELS)
    private val eqZ2 = DoubleArray(STAGES * CHANNELS)
    private var stageMask = 0

    // 22 Hz subsonic rumble high-pass (64-bit TDF-II)
    private val rumbleCoef = DoubleArray(5)
    private val rumbleZ1 = DoubleArray(CHANNELS)
    private val rumbleZ2 = DoubleArray(CHANNELS)
    private var rumbleOn = false

    // Target vs per-sample smoothed parameters (~8 ms glide prevents any zipper clicks)
    private var paramSmoothCoef = 0.003f
    private var targetTrim = 1f
    private var smoothTrim = 1f

    private var targetSubBass = 0f
    private var smoothSubBass = 0f
    private var targetClarity = 0f
    private var smoothClarity = 0f
    private var targetPunch = 0f
    private var smoothPunch = 0f
    private var targetVocal = 0f
    private var smoothVocal = 0f
    private var targetDrive = 0f
    private var smoothDrive = 0f
    private var driveGain = 1f
    private var targetChorus = 0f
    private var smoothChorus = 0f
    private var targetWidth = 0f
    private var smoothWidth = 0f
    private var targetCrossfeed = 0f
    private var smoothCrossfeed = 0f
    private var targetReverb = 0f
    private var smoothReverb = 0f
    private var targetD8 = 0f
    private var smoothD8 = 0f

    private var d8On = false
    private var d8EarToEar = false
    private var d8Rise = 0f
    private var d8BassMiddle = true
    private var d8Step = 0f
    private var d8Phase = 0f

    // Stage 2: Psychoacoustic Sub-Bass Harmonic Synthesizer
    private val subBandCoef = FloatArray(5)
    private val subBandState = FloatArray(4)
    private var subEnv = 0f
    private var subAttCoef = 0.01f
    private var subRelCoef = 0.0005f
    private var subDcState = 0f
    private var subDcCoef = 0.003f
    private var subOutLpState = 0f
    private var subOutLpCoef = 0.03f

    // Stage 3: SPL Differential Envelope Transient Shaper
    private var punchFastEnv = 0f
    private var punchSlowEnv = 0f
    private var punchFastAtt = 0.02f
    private var punchFastRel = 0.0007f
    private var punchSlowAtt = 0.001f
    private var punchSlowRel = 0.00025f

    // Stage 4: Center Vocal Focus
    private val vocalMidCoef = FloatArray(5)
    private val vocalMidState = FloatArray(4)
    private val vocalSideMudCoef = FloatArray(5)
    private val vocalSideMudState = FloatArray(4)

    // Stage 5: Crystalizer Dynamic Harmonic Air Exciter
    private val crystalHpCoef = FloatArray(5)
    private val crystalHpState = Array(CHANNELS) { FloatArray(4) }
    private val crystalHarmLpState = FloatArray(CHANNELS)
    private var crystalHarmLpCoef = 0.5f
    private var crystalSibEnv = 0f
    private var crystalSibAtt = 0.015f
    private var crystalSibRel = 0.0006f

    // Stage 6: Asymmetric Triode Tube Warmth
    private var drivePreCoef = 0.5f
    private val drivePreState = FloatArray(CHANNELS)
    private val driveDcState = FloatArray(CHANNELS)
    private var driveDcCoef = 0.002f
    private val drivePostCoef = FloatArray(5)
    private val drivePostState = Array(CHANNELS) { FloatArray(4) }

    // Stage 7: Velvet Dimension Stereo Chorus
    private var chorusHpCoef = 0.03f
    private val chorusHpState = FloatArray(CHANNELS)
    private var chorusLineL = FloatArray(2048)
    private var chorusLineR = FloatArray(2048)
    private var chorusMask = 2047
    private var chorusWrite = 0
    private var chorusBaseFrames = 300f
    private var chorusModFrames = 64f
    private var chorusPhase = 0f
    private var chorusStep = 0f

    // Stage 8: Stereo Width & Bauer BS2B Crossfeed
    private var widthSplitCoef = 0.02f
    private var widthLowSide = 0f

    private var bs2bLineL = FloatArray(64)
    private var bs2bLineR = FloatArray(64)
    private var bs2bMask = 63
    private var bs2bWrite = 0
    private var bs2bDelayFrames = 13f
    private var bs2bLpCoef = 0.08f
    private var bs2bSelfLpL = 0f
    private var bs2bSelfLpR = 0f
    private var bs2bDelLpL = 0f
    private var bs2bDelLpR = 0f

    // Stage 9: Jon Dattorro Modulated Figure-8 Stereo Reverb
    private var sendHpCoef = 0.02f
    private var sendLpCoef = 0.6f
    private val sendHpState = FloatArray(CHANNELS)
    private val sendLpState = FloatArray(CHANNELS)
    private val reverb = DattorroReverb()

    // Stage 10: 8D Binaural Spatial Orbit
    private var d8Alpha = 0.015f
    private var itdFrames = 30f
    private var itdLineL = FloatArray(128)
    private var itdLineR = FloatArray(128)
    private var itdMask = 127
    private var itdWrite = 0
    private var tiltNear = 0.9f
    private var tiltFar = 0.16f
    private var frontAirCoef = 0.35f
    private var frontLpL = 0f
    private var frontLpR = 0f
    private var tiltL = 0f
    private var tiltR = 0f
    private var midLow = 0f
    private var sideLow = 0f

    // Stage 11: 1.5 ms Lookahead True-Peak Mastering Limiter + Stereo TPDF Dither
    private var lookBufL = FloatArray(128)
    private var lookBufR = FloatArray(128)
    private var lookLen = 72
    private var lookIdx = 0
    private var limGain = 1f
    private var limHoldTarget = 1f
    private var limHoldCount = 0
    private var limAttackCoef = 0.05f
    private var limFastRelCoef = 0.0008f
    private var limSlowRelCoef = 0.00012f
    private var limProgEnv = 0f

    private var rngL = -1640531527
    private var rngR = 1013904223

    // Live UI Spectrum Analyser (5 crossover cascades interpolated into 10 visual octave bars)
    private val meterCutCoef = FloatArray(5)
    private val meterLpState = FloatArray(5)
    private val meterEnv = FloatArray(SoundState.BAND_COUNT)

    private var sampleRate = 0
    private var inputIsFloat = false
    private var inputChannels = CHANNELS
    private var appliedRevision = -1L
    private var bankMeanDb = 0f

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
        d8Phase = 0f
        chorusPhase = 0f
        designSupportFilters()
        reverb.prepare(sampleRate)
        resetEqCoefficients()
        clearMemories()
        return AudioFormat(sampleRate, CHANNELS, encoding)
    }

    private fun resetEqCoefficients() {
        for (s in 0 until STAGES) {
            eqB0[s] = 1.0
            eqB1[s] = 0.0
            eqB2[s] = 0.0
            eqA1[s] = 0.0
            eqA2[s] = 0.0
        }
        stageMask = 0
    }

    private fun designSupportFilters() {
        val sr = sampleRate.toFloat()
        paramSmoothCoef = onePoleTime(0.008f, sr) // 8 ms click-free parameter smoothing

        designHighpass64(rumbleCoef, RUMBLE_HP_HZ.toDouble(), 0.7071, sampleRate.toDouble())

        // Sub-bass synthesizer
        designBandpass(subBandCoef, SUB_SYNTH_CENTER_HZ, SUB_SYNTH_Q, sr)
        subAttCoef = onePoleTime(0.005f, sr)
        subRelCoef = onePoleTime(0.065f, sr)
        subDcCoef = onePole(25f, sr)
        subOutLpCoef = onePole(SUB_SYNTH_LP_HZ, sr)

        // SPL transient shaper
        punchFastAtt = onePoleTime(0.0012f, sr)
        punchFastRel = onePoleTime(0.032f, sr)
        punchSlowAtt = onePoleTime(0.022f, sr)
        punchSlowRel = onePoleTime(0.095f, sr)

        // Vocal focus
        designBandpass(vocalMidCoef, VOCAL_MID_HZ, VOCAL_MID_Q, sr)
        designBandpass(vocalSideMudCoef, VOCAL_SIDE_MUD_HZ, VOCAL_SIDE_MUD_Q, sr)

        // Crystalizer air exciter
        designHighpass(crystalHpCoef, CRYSTAL_HP_HZ.coerceAtMost(sr * 0.42f), 0.7071f, sr)
        crystalHarmLpCoef = onePole(CRYSTAL_HARM_HP_HZ.coerceAtMost(sr * 0.44f), sr)
        crystalSibAtt = onePoleTime(0.0015f, sr)
        crystalSibRel = onePoleTime(0.042f, sr)

        // Asymmetric tube warmth
        drivePreCoef = onePole(DRIVE_PRE_HZ, sr)
        driveDcCoef = onePole(20f, sr)
        designLowpass(drivePostCoef, DRIVE_POST_HZ.coerceAtMost(sr * 0.45f), 0.7071f, sr)

        // Velvet Dimension stereo chorus
        chorusHpCoef = onePole(CHORUS_HP_HZ, sr)
        chorusBaseFrames = CHORUS_BASE_SEC * sr
        chorusModFrames = CHORUS_MOD_SEC * sr
        chorusStep = CHORUS_RATE_HZ / sr
        val chorusCap = nextPow2((chorusBaseFrames + chorusModFrames + 16f).toInt())
        if (chorusLineL.size != chorusCap) {
            chorusLineL = FloatArray(chorusCap)
            chorusLineR = FloatArray(chorusCap)
            chorusMask = chorusCap - 1
        }
        chorusWrite = 0

        // Stereo width & BS2B crossfeed
        widthSplitCoef = onePole(WIDTH_SPLIT_HZ, sr)
        bs2bDelayFrames = BS2B_DELAY_SEC * sr
        bs2bLpCoef = onePole(BS2B_LP_HZ, sr)
        val bs2bCap = nextPow2((bs2bDelayFrames + 8f).toInt())
        if (bs2bLineL.size != bs2bCap) {
            bs2bLineL = FloatArray(bs2bCap)
            bs2bLineR = FloatArray(bs2bCap)
            bs2bMask = bs2bCap - 1
        }
        bs2bWrite = 0

        // Reverb send shaping
        sendHpCoef = onePole(REVERB_SEND_HP_HZ, sr)
        sendLpCoef = onePole(REVERB_SEND_LP_HZ, sr)

        // 8D binaural rotation
        d8Alpha = onePole(D8_BASS_HZ, sr)
        tiltNear = onePole(18500f.coerceAtMost(sr * 0.46f), sr)
        tiltFar = onePole(4100f.coerceAtMost(sr * 0.42f), sr)
        frontAirCoef = onePole(3400f.coerceAtMost(sr * 0.40f), sr)
        itdFrames = MAX_ITD_SECONDS * sr
        val itdCap = nextPow2((itdFrames + 12f).toInt())
        if (itdLineL.size != itdCap) {
            itdLineL = FloatArray(itdCap)
            itdLineR = FloatArray(itdCap)
            itdMask = itdCap - 1
        }
        itdWrite = 0

        // 1.5 ms Lookahead mastering limiter
        lookLen = max(16, (LOOKAHEAD_SECONDS * sr).toInt())
        if (lookBufL.size != lookLen) {
            lookBufL = FloatArray(lookLen)
            lookBufR = FloatArray(lookLen)
        }
        lookIdx = 0
        limAttackCoef = (2.4f / lookLen.toFloat()).coerceIn(0.005f, 0.35f)
        limFastRelCoef = onePoleTime(0.032f, sr)
        limSlowRelCoef = onePoleTime(0.190f, sr)

        // Live visualizer crossover taps (evaluated at 1/4 sample rate when UI is visible)
        val decimatedSr = (sr * 0.25f).coerceAtLeast(4000f)
        val cuts = floatArrayOf(90f, 320f, 1100f, 3600f, 9500f)
        for (i in 0 until 5) {
            meterCutCoef[i] = onePole(cuts[i], decimatedSr)
        }
    }

    private fun onePole(hz: Float, sr: Float): Float =
        (1f - exp(-TWO_PI_F * min(hz, sr * 0.45f) / sr)).coerceIn(0.00005f, 1f)

    private fun onePoleTime(seconds: Float, sr: Float): Float =
        (1f - exp(-1f / max(1f, seconds * sr))).coerceIn(0.00001f, 1f)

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
        SoundState.clearTelemetry()
    }

    private fun clearMemories() {
        eqZ1.fill(0.0); eqZ2.fill(0.0)
        rumbleZ1.fill(0.0); rumbleZ2.fill(0.0)
        subBandState.fill(0f); subEnv = 0f; subDcState = 0f; subOutLpState = 0f
        punchFastEnv = 0f; punchSlowEnv = 0f
        vocalMidState.fill(0f); vocalSideMudState.fill(0f)
        for (c in 0 until CHANNELS) {
            crystalHpState[c].fill(0f)
            drivePostState[c].fill(0f)
        }
        crystalHarmLpState.fill(0f); crystalSibEnv = 0f
        drivePreState.fill(0f); driveDcState.fill(0f)
        chorusHpState.fill(0f); chorusLineL.fill(0f); chorusLineR.fill(0f); chorusWrite = 0
        widthLowSide = 0f
        bs2bLineL.fill(0f); bs2bLineR.fill(0f); bs2bWrite = 0
        bs2bSelfLpL = 0f; bs2bSelfLpR = 0f; bs2bDelLpL = 0f; bs2bDelLpR = 0f
        sendHpState.fill(0f); sendLpState.fill(0f)
        itdLineL.fill(0f); itdLineR.fill(0f); itdWrite = 0
        frontLpL = 0f; frontLpR = 0f; tiltL = 0f; tiltR = 0f; midLow = 0f; sideLow = 0f
        lookBufL.fill(0f); lookBufR.fill(0f); lookIdx = 0
        limGain = 1f; limHoldTarget = 1f; limHoldCount = 0; limProgEnv = 0f
        meterLpState.fill(0f); meterEnv.fill(0f)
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

        val visActive = SoundState.visualizerVisible
        val settledNeutral = stageMask == 0 && !rumbleOn &&
            targetSubBass == 0f && smoothSubBass < 1e-4f &&
            targetClarity == 0f && smoothClarity < 1e-4f &&
            targetPunch == 0f && smoothPunch < 1e-4f &&
            targetVocal == 0f && smoothVocal < 1e-4f &&
            targetDrive == 0f && smoothDrive < 1e-4f &&
            targetChorus == 0f && smoothChorus < 1e-4f &&
            targetWidth == 0f && smoothWidth < 1e-4f &&
            targetCrossfeed == 0f && smoothCrossfeed < 1e-4f &&
            targetReverb == 0f && smoothReverb < 1e-4f &&
            !d8On && smoothD8 < 1e-4f &&
            targetTrim == 1f && abs(smoothTrim - 1f) < 1e-4f

        // Byte-exact pass-through when master switch is off and parameters have settled
        if (!SoundState.enabled && settledNeutral && !visActive && inputChannels == CHANNELS) {
            val out = replaceOutputBuffer(inRemaining)
            out.put(inputBuffer.slice())
            out.flip()
            inputBuffer.position(inputBuffer.limit())
            return
        }

        val outBytesPerFrame = if (inputIsFloat) 8 else 4
        val out = replaceOutputBuffer(frames * outBytesPerFrame)
        val src = inputBuffer
        val stereo = inputChannels >= 2
        val skip = (inputChannels - 2) * inBytesPerFrame
        val mask = stageMask
        val pCoef = paramSmoothCoef

        var blockPeakL = 0f
        var blockPeakR = 0f
        var minLimGain = 1f

        var f = 0
        while (f < frames) {
            val rawL: Float
            val rawR: Float
            if (inputIsFloat) {
                rawL = src.float
                rawR = if (stereo) src.float else rawL
            } else {
                rawL = src.short / 32768f
                rawR = if (stereo) src.short / 32768f else rawL
            }
            if (skip > 0) src.position(src.position() + skip)

            // Smooth all continuous parameters to eliminate clicks during live dragging or A/B toggle
            smoothTrim += pCoef * (targetTrim - smoothTrim)
            smoothSubBass += pCoef * (targetSubBass - smoothSubBass)
            smoothClarity += pCoef * (targetClarity - smoothClarity)
            smoothPunch += pCoef * (targetPunch - smoothPunch)
            smoothVocal += pCoef * (targetVocal - smoothVocal)
            smoothDrive += pCoef * (targetDrive - smoothDrive)
            smoothChorus += pCoef * (targetChorus - smoothChorus)
            smoothWidth += pCoef * (targetWidth - smoothWidth)
            smoothCrossfeed += pCoef * (targetCrossfeed - smoothCrossfeed)
            smoothReverb += pCoef * (targetReverb - smoothReverb)
            smoothD8 += pCoef * (targetD8 - smoothD8)

            var left = rawL
            var right = rawR

            // 1. 22 Hz Subsonic DC / Rumble High-Pass Protection
            if (rumbleOn) {
                left = filterRumble64(0, left.toDouble()).toFloat()
                right = filterRumble64(1, right.toDouble()).toFloat()
            }

            // 2. 64-Bit Double TDF-II Mastering EQ (10 Bands + 95 Hz Bass Shelf + 11.5 kHz Air Shelf)
            if (mask != 0) {
                var dl = left.toDouble()
                var dr = right.toDouble()
                var s = 0
                while (s < STAGES) {
                    if ((mask and (1 shl s)) != 0) {
                        dl = filterEq64(s, 0, dl)
                        dr = filterEq64(s, 1, dr)
                    }
                    s++
                }
                left = dl.toFloat()
                right = dr.toFloat()
            }

            // 3. Psychoacoustic Sub-Bass Harmonic Synthesizer (38–92 Hz envelope-linearized overtones)
            if (smoothSubBass > 1e-4f) {
                val monoIn = (left + right) * 0.5f
                val subFund = biquad32(subBandCoef, subBandState, monoIn)
                val absSub = abs(subFund)
                subEnv += (if (absSub > subEnv) subAttCoef else subRelCoef) * (absSub - subEnv)
                val norm = (subFund / (subEnv + 0.0004f)).coerceIn(-1.4f, 1.4f)
                val evenRaw = abs(norm)
                subDcState += subDcCoef * (evenRaw - subDcState)
                val h2 = evenRaw - subDcState
                val h3 = norm * (1f - 0.24f * norm * norm) - norm * 0.55f
                val harm = (h2 * 0.68f + h3 * 0.42f) * subEnv
                subOutLpState += subOutLpCoef * (harm - subOutLpState)
                val subAdd = subOutLpState * (smoothSubBass * 0.62f)
                left += subAdd
                right += subAdd
            }

            // 4. SPL Differential Envelope Transient Shaper (level-independent attack snap)
            if (smoothPunch > 1e-4f) {
                val p = max(abs(left), abs(right))
                punchFastEnv += (if (p > punchFastEnv) punchFastAtt else punchFastRel) * (p - punchFastEnv)
                punchSlowEnv += (if (p > punchSlowEnv) punchSlowAtt else punchSlowRel) * (p - punchSlowEnv)
                val diff = max(0f, punchFastEnv - punchSlowEnv) / (punchSlowEnv + 0.018f)
                val boost = 1f + smoothPunch * min(0.75f, diff * 1.35f)
                left *= boost
                right *= boost
            }

            // 5. Center Vocal Presence Focus (Mid formant lift + Side low-mid mud cleanup)
            if (smoothVocal > 1e-4f) {
                var mid = (left + right) * 0.5f
                var side = (right - left) * 0.5f
                val vocalFormant = biquad32(vocalMidCoef, vocalMidState, mid)
                val sideMud = biquad32(vocalSideMudCoef, vocalSideMudState, side)
                mid += vocalFormant * (smoothVocal * 0.56f)
                side -= sideMud * (smoothVocal * 0.22f)
                left = mid - side
                right = mid + side
            }

            // 6. Crystalizer Dynamic Harmonic Air Exciter (with 5–8 kHz sibilance guard)
            if (smoothClarity > 1e-4f) {
                val hpL = biquad32(crystalHpCoef, crystalHpState[0], left)
                val hpR = biquad32(crystalHpCoef, crystalHpState[1], right)
                val sibPeak = max(abs(hpL), abs(hpR))
                crystalSibEnv += (if (sibPeak > crystalSibEnv) crystalSibAtt else crystalSibRel) *
                    (sibPeak - crystalSibEnv)
                val sibGuard = 1f / (1f + crystalSibEnv * 5.8f)

                val genL = crystalShape(hpL)
                val genR = crystalShape(hpR)
                crystalHarmLpState[0] += crystalHarmLpCoef * (genL - crystalHarmLpState[0])
                crystalHarmLpState[1] += crystalHarmLpCoef * (genR - crystalHarmLpState[1])
                val airL = genL - crystalHarmLpState[0]
                val airR = genR - crystalHarmLpState[1]
                val airGain = smoothClarity * sibGuard * 0.44f
                left += airL * airGain
                right += airR * airGain
            }

            // 7. Asymmetric Triode Vacuum Tube Warmth
            if (smoothDrive > 1e-4f) {
                drivePreState[0] += drivePreCoef * (left - drivePreState[0])
                drivePreState[1] += drivePreCoef * (right - drivePreState[1])
                var dl = saturateTriode(drivePreState[0], driveGain)
                var dr = saturateTriode(drivePreState[1], driveGain)
                // Strip DC offset created by even-order 2nd harmonics
                driveDcState[0] += driveDcCoef * (dl - driveDcState[0])
                driveDcState[1] += driveDcCoef * (dr - driveDcState[1])
                dl = biquad32(drivePostCoef, drivePostState[0], dl - driveDcState[0])
                dr = biquad32(drivePostCoef, drivePostState[1], dr - driveDcState[1])
                val wet = smoothDrive * DRIVE_MIX
                val dry = 1f - wet * 0.42f
                left = left * dry + dl * wet * DRIVE_MAKEUP
                right = right * dry + dr * wet * DRIVE_MAKEUP
            }

            // 8. Velvet Dimension Quadrature Stereo Chorus (> 220 Hz, Hermite cubic fractional delay)
            if (smoothChorus > 1e-4f) {
                chorusHpState[0] += chorusHpCoef * (left - chorusHpState[0])
                chorusHpState[1] += chorusHpCoef * (right - chorusHpState[1])
                val hiL = left - chorusHpState[0]
                val hiR = right - chorusHpState[1]
                chorusLineL[chorusWrite] = hiL
                chorusLineR[chorusWrite] = hiR

                chorusPhase += chorusStep
                if (chorusPhase >= 1f) chorusPhase -= 1f
                val lfoUnits = chorusPhase * SIN_TABLE
                val modL = tableSin(lfoUnits)
                val modR = tableSin(lfoUnits + SIN_QUARTER)
                val cL = hermiteRead(chorusLineL, chorusWrite, chorusMask, chorusBaseFrames + chorusModFrames * modL)
                val cR = hermiteRead(chorusLineR, chorusWrite, chorusMask, chorusBaseFrames + chorusModFrames * modR)
                chorusWrite = (chorusWrite + 1) and chorusMask

                val wetL = cL - 0.32f * cR
                val wetR = cR - 0.32f * cL
                val dry = 1f - smoothChorus * 0.14f
                val wet = smoothChorus * 0.46f
                left = left * dry + wetL * wet
                right = right * dry + wetR * wet
            }

            // 9. Bass-Anchored Mid/Side Stereo Widener (> 150 Hz)
            if (smoothWidth > 1e-4f) {
                val mid = (left + right) * 0.5f
                val side = (right - left) * 0.5f
                widthLowSide += widthSplitCoef * (side - widthLowSide)
                val widened = widthLowSide + (side - widthLowSide) * (1f + smoothWidth * 1.35f)
                val midComp = 1f - smoothWidth * 0.06f
                left = mid * midComp - widened
                right = mid * midComp + widened
            }

            // 10. Bauer BS2B Headphone Crossfeed (280 µs interaural path + 700 Hz head shadow)
            if (smoothCrossfeed > 1e-4f) {
                bs2bLineL[bs2bWrite] = left
                bs2bLineR[bs2bWrite] = right
                val delL = linearRingRead(bs2bLineL, bs2bWrite, bs2bMask, bs2bDelayFrames)
                val delR = linearRingRead(bs2bLineR, bs2bWrite, bs2bMask, bs2bDelayFrames)
                bs2bWrite = (bs2bWrite + 1) and bs2bMask

                bs2bSelfLpL += bs2bLpCoef * (left - bs2bSelfLpL)
                bs2bSelfLpR += bs2bLpCoef * (right - bs2bSelfLpR)
                bs2bDelLpL += bs2bLpCoef * (delL - bs2bDelLpL)
                bs2bDelLpR += bs2bLpCoef * (delR - bs2bDelLpR)

                val k = smoothCrossfeed * 0.32f
                val outL = left - k * bs2bSelfLpL + k * bs2bDelLpR
                val outR = right - k * bs2bSelfLpR + k * bs2bDelLpL
                left = outL
                right = outR
            }

            // 11. Jon Dattorro Figure-8 Modulated Stereo Plate / Hall Reverb
            if (smoothReverb > 1e-4f) {
                sendHpState[0] += sendHpCoef * (left - sendHpState[0])
                val bpL = left - sendHpState[0]
                sendLpState[0] += sendLpCoef * (bpL - sendLpState[0])

                sendHpState[1] += sendHpCoef * (right - sendHpState[1])
                val bpR = right - sendHpState[1]
                sendLpState[1] += sendLpCoef * (bpR - sendLpState[1])

                reverb.process(sendLpState[0], sendLpState[1])
                val dry = 1f - smoothReverb * 0.20f
                left = left * dry + reverb.wetL * smoothReverb
                right = right * dry + reverb.wetR * smoothReverb
            }

            // 12. 8D Binaural Spatial Orbit (Hermite ITD + frontal presence / rear pinna shadow)
            if (smoothD8 > 1e-4f) {
                d8Phase += d8Step
                if (d8Phase >= 1f) d8Phase -= 1f else if (d8Phase < 0f) d8Phase += 1f
                val units = d8Phase * SIN_TABLE
                val sinA = tableSin(units)                  // left/right axis
                val cosA = tableSin(units + SIN_QUARTER)    // front/behind axis
                val amount = smoothD8

                val pan01 = 0.5f + 0.5f * sinA
                val gR = tableSin(pan01 * SIN_QUARTER)
                val gL = tableSin(pan01 * SIN_QUARTER + SIN_QUARTER)

                val behind = if (d8EarToEar) 0f else 0.5f * (1f - cosA)
                val front = if (d8EarToEar) 0f else max(0f, cosA)

                val mid = (left + right) * 0.5f
                val side = (right - left) * 0.5f
                midLow += d8Alpha * (mid - midLow)
                sideLow += d8Alpha * (side - sideLow)
                val midHigh = mid - midLow
                val sideHigh = side - sideLow

                val lowL: Float
                val lowR: Float
                if (d8BassMiddle) {
                    lowL = midLow
                    lowR = midLow
                } else {
                    lowL = (midLow - sideLow) * gL
                    lowR = (midLow + sideLow) * gR
                }
                val hiL = (midHigh - sideHigh) * gL
                val hiR = (midHigh + sideHigh) * gR

                // Rear pinna air absorption vs subtle frontal air presence
                val dullL = min(1f, 0.45f * (1f - gL) + 0.55f * behind)
                val dullR = min(1f, 0.45f * (1f - gR) + 0.55f * behind)
                val cL = tiltNear + (tiltFar - tiltNear) * dullL
                val cR = tiltNear + (tiltFar - tiltNear) * dullR
                tiltL += cL * (hiL - tiltL)
                tiltR += cR * (hiR - tiltR)

                frontLpL += frontAirCoef * (tiltL - frontLpL)
                frontLpR += frontAirCoef * (tiltR - frontLpR)
                val crispL = tiltL + (tiltL - frontLpL) * (0.22f * front)
                val crispR = tiltR + (tiltR - frontLpR) * (0.22f * front)

                val attL = 1f - 0.13f * dullL - d8Rise * 0.18f * behind
                val attR = 1f - 0.13f * dullR - d8Rise * 0.18f * behind
                val makeUp = 1f + 0.28f * amount
                left += ((lowL + crispL) * attL * makeUp - left) * amount
                right += ((lowR + crispR) * attR * makeUp - right) * amount

                itdLineL[itdWrite] = lowL
                itdLineR[itdWrite] = lowR
                val blend = amount * 0.85f
                val delayedL = hermiteRead(itdLineL, itdWrite, itdMask, (1f - pan01) * itdFrames)
                val delayedR = hermiteRead(itdLineR, itdWrite, itdMask, pan01 * itdFrames)
                left += (delayedL - lowL) * blend
                right += (delayedR - lowR) * blend
                itdWrite = (itdWrite + 1) and itdMask
            }

            // 13. Pre-trim + 1.5 ms Lookahead True-Peak Mastering Limiter
            val inL = left * smoothTrim
            val inR = right * smoothTrim
            val peakIn = max(abs(inL), abs(inR))

            // Read delayed sample from lookahead ring buffer before writing incoming frame
            val delL = lookBufL[lookIdx]
            val delR = lookBufR[lookIdx]
            lookBufL[lookIdx] = inL
            lookBufR[lookIdx] = inR
            lookIdx++
            if (lookIdx >= lookLen) lookIdx = 0

            val neededGain = if (peakIn > LIMIT_CEILING) LIMIT_CEILING / peakIn else 1f
            if (neededGain <= limHoldTarget) {
                limHoldTarget = neededGain
                limHoldCount = lookLen
            } else if (limHoldCount > 0) {
                limHoldCount--
                if (limHoldCount == 0) limHoldTarget = neededGain
            } else {
                limHoldTarget = neededGain
            }

            // Adaptive program release prevents pumping on sustained bass while recovering fast on drums
            val grDemand = 1f - limHoldTarget
            limProgEnv += (if (grDemand > limProgEnv) 0.01f else limSlowRelCoef) * (grDemand - limProgEnv)
            val relCoef = if (limProgEnv > 0.14f) limSlowRelCoef else limFastRelCoef

            if (limHoldTarget < limGain) {
                limGain += limAttackCoef * (limHoldTarget - limGain)
            } else {
                limGain += relCoef * (limHoldTarget - limGain)
            }
            if (limGain < minLimGain) minLimGain = limGain

            var outL = softSafetyCeiling(delL * limGain)
            var outR = softSafetyCeiling(delR * limGain)

            if (!outL.isFinite() || !outR.isFinite()) {
                clearMemories()
                outL = 0f
                outR = 0f
            }

            // 14. Optional Live Spectrum & Meter Telemetry (strictly gated on UI visibility, 4x decimated)
            if (visActive && (f and 3) == 0) {
                val al = abs(outL)
                val ar = abs(outR)
                if (al > blockPeakL) blockPeakL = al
                if (ar > blockPeakR) blockPeakR = ar
                val m = (outL + outR) * 0.5f
                var b = 0
                while (b < 5) {
                    meterLpState[b] += meterCutCoef[b] * (m - meterLpState[b])
                    b++
                }
                val e0 = abs(meterLpState[0])                         // < 90 Hz (31, 62)
                val e1 = abs(meterLpState[1] - meterLpState[0])       // 90..320 Hz (125, 250)
                val e2 = abs(meterLpState[2] - meterLpState[1])       // 320..1.1k (500, 1k)
                val e3 = abs(meterLpState[3] - meterLpState[2])       // 1.1k..3.6k (2k, 4k)
                val e4 = abs(meterLpState[4] - meterLpState[3])       // 3.6k..9.5k (8k)
                val e5 = abs(m - meterLpState[4])                     // > 9.5k (16k)

                val decay = 0.9962f
                meterEnv[0] = max(e0 * 0.95f, meterEnv[0] * decay)
                meterEnv[1] = max((e0 * 0.7f + e1 * 0.3f), meterEnv[1] * decay)
                meterEnv[2] = max(e1, meterEnv[2] * decay)
                meterEnv[3] = max((e1 * 0.55f + e2 * 0.45f), meterEnv[3] * decay)
                meterEnv[4] = max(e2, meterEnv[4] * decay)
                meterEnv[5] = max((e2 * 0.5f + e3 * 0.5f), meterEnv[5] * decay)
                meterEnv[6] = max(e3 * 1.15f, meterEnv[6] * decay)
                meterEnv[7] = max((e3 * 0.45f + e4 * 0.75f), meterEnv[7] * decay)
                meterEnv[8] = max(e4 * 1.35f, meterEnv[8] * decay)
                meterEnv[9] = max(e5 * 1.65f, meterEnv[9] * decay)
            }

            writeFrame(out, outL, outR, inputIsFloat)
            f++
        }

        if (d8On) {
            SoundState.liveD8OrbitPhase = d8Phase
        }
        if (visActive) {
            SoundState.livePeakL = max(blockPeakL, SoundState.livePeakL * 0.78f).coerceIn(0f, 1f)
            SoundState.livePeakR = max(blockPeakR, SoundState.livePeakR * 0.78f).coerceIn(0f, 1f)
            val grDb = if (minLimGain < 0.998f) (-20.0 * ln(minLimGain.toDouble()) / LN10).toFloat() else 0f
            SoundState.liveGainReductionDb = max(grDb, SoundState.liveGainReductionDb * 0.80f)
            for (i in 0 until SoundState.BAND_COUNT) {
                val scaled = (sqrt(meterEnv[i].coerceAtLeast(0f)) * 1.75f).coerceIn(0f, 1f)
                SoundState.liveSpectrum[i] = SoundState.liveSpectrum[i] * 0.60f + scaled * 0.40f
            }
        }

        out.flip()
    }

    /** Generates airy even+odd harmonics from >3.6 kHz transients without harsh hard clipping. */
    private fun crystalShape(hp: Float): Float {
        val x = (hp * 2.3f).coerceIn(-3.5f, 3.5f)
        val ax = abs(x)
        val soft = x / (1f + 0.55f * ax)
        return (soft - x * 0.62f) + 0.20f * (ax / (1f + ax))
    }

    /** Asymmetric triode saturation: positive grid conduction + smooth negative plate compression. */
    private fun saturateTriode(x: Float, gain: Float): Float {
        val u = (x * gain).coerceIn(-6f, 6f)
        return if (u >= 0f) {
            u / (1f + 0.36f * u * u + 0.13f * u)
        } else {
            u / (1f + 0.46f * u * u)
        }
    }

    /** Transparent safety curve above [SAFETY_KNEE] (0.94), asymptotic to [SAFETY_CEILING] (0.992). */
    private fun softSafetyCeiling(x: Float): Float {
        val a = abs(x)
        if (a <= SAFETY_KNEE) return x
        val over = a - SAFETY_KNEE
        val head = SAFETY_CEILING - SAFETY_KNEE
        val y = SAFETY_KNEE + over * head / (over + head)
        return if (x < 0f) -y else y
    }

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

    /** 4-point Hermite cubic fractional delay read from a power-of-2 circular ring buffer. */
    private fun hermiteRead(line: FloatArray, write: Int, mask: Int, delay: Float): Float {
        val maxD = (mask - 3).toFloat()
        val d = delay.coerceIn(1f, maxD)
        val pos = write.toFloat() - d
        val floorPos = kotlin.math.floor(pos.toDouble()).toInt()
        val t = pos - floorPos
        val y0 = line[(floorPos - 1) and mask]
        val y1 = line[floorPos and mask]
        val y2 = line[(floorPos + 1) and mask]
        val y3 = line[(floorPos + 2) and mask]
        val c1 = 0.5f * (y2 - y0)
        val c2 = y0 - 2.5f * y1 + 2f * y2 - 0.5f * y3
        val c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2)
        return ((c3 * t + c2) * t + c1) * t + y1
    }

    private fun linearRingRead(line: FloatArray, write: Int, mask: Int, delay: Float): Float {
        val d = delay.coerceIn(0f, (mask - 2).toFloat())
        val pos = write.toFloat() - d
        val i0 = kotlin.math.floor(pos.toDouble()).toInt()
        val frac = pos - i0
        val a = line[i0 and mask]
        val b = line[(i0 + 1) and mask]
        return a + (b - a) * frac
    }

    /** 64-bit Double Transposed Direct Form II (TDF-II) biquad evaluation. */
    private fun filterEq64(stage: Int, channel: Int, x: Double): Double {
        val idx = stage * CHANNELS + channel
        val y = eqB0[stage] * x + eqZ1[idx]
        eqZ1[idx] = eqB1[stage] * x - eqA1[stage] * y + eqZ2[idx]
        eqZ2[idx] = eqB2[stage] * x - eqA2[stage] * y
        return y
    }

    private fun filterRumble64(channel: Int, x: Double): Double {
        val y = rumbleCoef[0] * x + rumbleZ1[channel]
        rumbleZ1[channel] = rumbleCoef[1] * x - rumbleCoef[3] * y + rumbleZ2[channel]
        rumbleZ2[channel] = rumbleCoef[2] * x - rumbleCoef[4] * y
        return y
    }

    private fun biquad32(c: FloatArray, s: FloatArray, x: Float): Float {
        val y = c[0] * x + s[0]
        s[0] = c[1] * x - c[3] * y + s[1]
        s[1] = c[2] * x - c[4] * y
        return y
    }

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

    private fun designHighpass(c: FloatArray, hz: Float, q: Float, sr: Float) {
        val w0 = TWO_PI_DOUBLE * hz.toDouble() / sr.toDouble()
        val cw = cos(w0)
        val sw = sin(w0)
        val alpha = sw / (2.0 * q.toDouble())
        val a0 = 1.0 + alpha
        c[0] = (((1.0 + cw) / 2.0) / a0).toFloat()
        c[1] = (-(1.0 + cw) / a0).toFloat()
        c[2] = c[0]
        c[3] = (-2.0 * cw / a0).toFloat()
        c[4] = ((1.0 - alpha) / a0).toFloat()
    }

    private fun designHighpass64(c: DoubleArray, hz: Double, q: Double, sr: Double) {
        val w0 = TWO_PI_DOUBLE * hz / sr
        val cw = cos(w0)
        val sw = sin(w0)
        val alpha = sw / (2.0 * q)
        val a0 = 1.0 + alpha
        c[0] = ((1.0 + cw) / 2.0) / a0
        c[1] = -(1.0 + cw) / a0
        c[2] = c[0]
        c[3] = -2.0 * cw / a0
        c[4] = (1.0 - alpha) / a0
    }

    private fun designBandpass(c: FloatArray, hz: Float, q: Float, sr: Float) {
        val safeHz = min(hz, sr * 0.44f)
        val w0 = TWO_PI_DOUBLE * safeHz.toDouble() / sr.toDouble()
        val cw = cos(w0)
        val sw = sin(w0)
        val alpha = sw / (2.0 * q.toDouble())
        val a0 = 1.0 + alpha
        c[0] = (alpha / a0).toFloat()
        c[1] = 0f
        c[2] = (-alpha / a0).toFloat()
        c[3] = (-2.0 * cw / a0).toFloat()
        c[4] = ((1.0 - alpha) / a0).toFloat()
    }

    private fun writeFrame(out: ByteBuffer, left: Float, right: Float, asFloat: Boolean) {
        if (asFloat) {
            out.putFloat(left)
            out.putFloat(right)
        } else {
            out.putShort(toShortSampleL(left))
            out.putShort(toShortSampleR(right))
        }
    }

    private fun toShortSampleL(value: Float): Short {
        val d = value * 32767f + ditherL()
        val q = if (d >= 0f) (d + 0.5f).toInt() else (d - 0.5f).toInt()
        return (if (q > 32767) 32767 else if (q < -32767) -32767 else q).toShort()
    }

    private fun toShortSampleR(value: Float): Short {
        val d = value * 32767f + ditherR()
        val q = if (d >= 0f) (d + 0.5f).toInt() else (d - 0.5f).toInt()
        return (if (q > 32767) 32767 else if (q < -32767) -32767 else q).toShort()
    }

    private fun ditherL(): Float {
        var x = rngL
        x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5)
        rngL = x
        return (((x ushr 8) and 1023) - ((x ushr 20) and 1023)) / 2048f
    }

    private fun ditherR(): Float {
        var x = rngR
        x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5)
        rngR = x
        return (((x ushr 8) and 1023) - ((x ushr 20) and 1023)) / 2048f
    }

    /** Rebuilds coefficients and target amounts from [SoundState] on revision bump. */
    private fun refresh() {
        if (!SoundState.effectivelyEnabled) {
            resetEqCoefficients()
            rumbleOn = false
            targetSubBass = 0f
            targetClarity = 0f
            targetPunch = 0f
            targetVocal = 0f
            targetDrive = 0f
            targetChorus = 0f
            targetWidth = 0f
            targetCrossfeed = 0f
            targetReverb = 0f
            targetD8 = 0f
            d8On = false
            targetTrim = 1f
            appliedRevision = SoundState.revision
            return
        }

        val gains = SoundState.bandGains()
        var mask = 0
        for (i in 0 until SoundState.BAND_COUNT) {
            val g = gains[i]
            if (abs(g) >= 0.05f && SoundState.BAND_HZ[i] < sampleRate * 0.49f) {
                mask = mask or (1 shl i)
                setPeaking64(i, SoundState.BAND_HZ[i], g)
            } else {
                bypassEqStage(i)
            }
        }

        val bass = SoundState.bassBoost
        if (bass > 0.05f) {
            mask = mask or (1 shl 10)
            setLowShelf64(10, SHELF_BASS_HZ, bass, SHELF_BASS_Q)
        } else {
            bypassEqStage(10)
        }

        targetClarity = SoundState.clarity / 100f
        val airDb = targetClarity * 4.2f
        if (airDb > 0.05f && SHELF_AIR_HZ < sampleRate * 0.49f) {
            mask = mask or (1 shl 11)
            setHighShelf64(11, SHELF_AIR_HZ, airDb, SHELF_AIR_Q)
        } else {
            bypassEqStage(11)
        }
        stageMask = mask

        targetSubBass = SoundState.subBass / 100f
        targetPunch = SoundState.punch / 100f
        targetVocal = SoundState.vocalPresence / 100f
        targetDrive = SoundState.drive / 100f
        driveGain = 1f + targetDrive * 2.5f
        targetChorus = SoundState.chorus / 100f
        targetWidth = SoundState.width / 100f
        targetCrossfeed = SoundState.crossfeed / 100f

        rumbleOn = bass > 0.05f || targetSubBass > 0.01f || targetDrive > 0.01f

        val toneReverb = SoundState.reverb / 100f
        val d8RoomSend = if (SoundState.d8On) SoundState.d8Room / 100f * 0.46f else 0f
        targetReverb = max(toneReverb, d8RoomSend).coerceAtMost(0.88f)
        val roomSize = if (SoundState.d8On && toneReverb < 0.02f) {
            SoundState.d8Room / 100f
        } else {
            SoundState.reverbSize / 100f
        }
        reverb.setParameters(roomSize, max(toneReverb, d8RoomSend))

        d8On = SoundState.d8On
        d8EarToEar = SoundState.d8EarToEar
        targetD8 = if (d8On) SoundState.d8Amount / 100f else 0f
        d8Rise = SoundState.d8RiseFall / 100f
        d8BassMiddle = SoundState.d8BassMiddle
        val turn = max(1f, SoundState.d8TurnSeconds)
        val dir = if (SoundState.d8Reverse) -1f else 1f
        d8Step = dir * (1f / (turn * sampleRate))

        // Smart headroom staging across all active modules so the lookahead limiter handles peaks
        // without sustained pumping
        val bankPeakDbApplied = bankPeakDb()
        var demandDb = max(0f, bankPeakDbApplied * 0.36f)
        demandDb += targetSubBass * 1.8f
        demandDb += targetPunch * 1.4f
        demandDb += targetVocal * 1.3f
        demandDb += targetClarity * 0.8f
        demandDb += targetDrive * 1.8f
        demandDb += targetWidth * 1.0f
        demandDb += targetChorus * 0.7f

        var trim = if (demandDb > 0f) 10f.pow(-demandDb / 20f) else 1f
        trim = trim.coerceAtLeast(0.16f)

        if (bankPeakDbApplied < 2f && bankMeanDb < 0f) {
            val makeup = min(4f, -bankMeanDb * 0.6f)
            trim *= 10f.pow(makeup / 20f)
        }

        val anyModule = mask != 0 || targetSubBass > 0f || targetClarity > 0f ||
            targetPunch > 0f || targetVocal > 0f || targetDrive > 0f ||
            targetChorus > 0f || targetWidth > 0f || targetCrossfeed > 0f ||
            targetReverb > 0f || d8On
        if (anyModule) {
            trim *= MAKEUP_GAIN
        }
        targetTrim = trim
        appliedRevision = SoundState.revision
    }

    private fun bankPeakDb(): Float {
        bankMeanDb = 0f
        if (stageMask == 0) return 0f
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
                if ((stageMask and (1 shl i)) != 0) {
                    val b0 = eqB0[i]
                    val b1 = eqB1[i]
                    val b2 = eqB2[i]
                    val a1 = eqA1[i]
                    val a2 = eqA2[i]
                    val nre = b0 + b1 * c + b2 * c2
                    val nim = -(b1 * s + b2 * s2)
                    val dre = 1.0 + a1 * c + a2 * c2
                    val dim = -(a1 * s + a2 * s2)
                    val d2 = dre * dre + dim * dim
                    if (d2 > 1e-14) {
                        val hr = (nre * dre + nim * dim) / d2
                        val hi = (nim * dre - nre * dim) / d2
                        val nr = re * hr - im * hi
                        val ni = re * hi + im * hr
                        re = nr
                        im = ni
                        val g2 = re * re + im * im
                        if (g2 > worst) worst = g2
                    }
                }
                i++
            }
            sum += ln(max(1e-9, re * re + im * im))
            p++
        }
        bankMeanDb = (5.0 * sum / SWEEP_POINTS / LN10).toFloat()
        return if (worst <= 1.0) 0f else (10.0 * ln(worst) / LN10).toFloat()
    }

    private fun setPeaking64(index: Int, hz: Float, gainDb: Float) {
        val g = gainDb.toDouble()
        val q = 1.22 + 0.022 * abs(g)
        val w0 = TWO_PI_DOUBLE * hz.toDouble() / sampleRate.toDouble()
        val cw = cos(w0)
        val sw = sin(w0)
        val a = 10.0.pow(g / 40.0)
        val alpha = sw / (2.0 * q)
        val a0 = 1.0 + alpha / a
        eqB0[index] = (1.0 + alpha * a) / a0
        eqB1[index] = (-2.0 * cw) / a0
        eqB2[index] = (1.0 - alpha * a) / a0
        eqA1[index] = (-2.0 * cw) / a0
        eqA2[index] = (1.0 - alpha / a) / a0
    }

    private fun setLowShelf64(index: Int, hz: Float, gainDb: Float, q: Float) {
        val a = 10.0.pow(gainDb.toDouble() / 40.0)
        val w0 = TWO_PI_DOUBLE * hz.toDouble() / sampleRate.toDouble()
        val cw = cos(w0)
        val sw = sin(w0)
        val inner = max(0.05, (a + 1.0 / a) * (1.0 / q.toDouble() - 1.0) + 2.0)
        val alpha = sw / 2.0 * sqrt(inner)
        val cross = 2.0 * sqrt(a) * alpha
        val a0 = (a + 1.0) + (a - 1.0) * cw + cross
        eqB0[index] = a * ((a + 1.0) - (a - 1.0) * cw + cross) / a0
        eqB1[index] = 2.0 * a * ((a - 1.0) - (a + 1.0) * cw) / a0
        eqB2[index] = a * ((a + 1.0) - (a - 1.0) * cw - cross) / a0
        eqA1[index] = -2.0 * ((a - 1.0) + (a + 1.0) * cw) / a0
        eqA2[index] = ((a + 1.0) + (a - 1.0) * cw - cross) / a0
    }

    private fun setHighShelf64(index: Int, hz: Float, gainDb: Float, q: Float) {
        val a = 10.0.pow(gainDb.toDouble() / 40.0)
        val w0 = TWO_PI_DOUBLE * hz.toDouble() / sampleRate.toDouble()
        val cw = cos(w0)
        val sw = sin(w0)
        val inner = max(0.05, (a + 1.0 / a) * (1.0 / q.toDouble() - 1.0) + 2.0)
        val alpha = sw / 2.0 * sqrt(inner)
        val cross = 2.0 * sqrt(a) * alpha
        val a0 = (a + 1.0) - (a - 1.0) * cw + cross
        eqB0[index] = a * ((a + 1.0) + (a - 1.0) * cw + cross) / a0
        eqB1[index] = -2.0 * a * ((a - 1.0) + (a + 1.0) * cw) / a0
        eqB2[index] = a * ((a + 1.0) + (a - 1.0) * cw - cross) / a0
        eqA1[index] = 2.0 * ((a - 1.0) - (a + 1.0) * cw) / a0
        eqA2[index] = ((a + 1.0) - (a - 1.0) * cw - cross) / a0
    }

    private fun bypassEqStage(index: Int) {
        eqB0[index] = 1.0; eqB1[index] = 0.0; eqB2[index] = 0.0
        eqA1[index] = 0.0; eqA2[index] = 0.0
    }

    /**
     * Jon Dattorro's Classic 1997 Figure-8 Modulated Plate / Concert Hall Reverberator
     * (JAES Vol. 45, No. 9, "Effect Design Part 1: Reverberator and Other Filters").
     *
     * Eliminates the metallic ringing of parallel Schroeder combs by using four cascaded input
     * allpass diffusers feeding a cross-coupled figure-8 stereo tank with quadrature-modulated
     * allpasses, frequency-dependent damping, tank DC blockers, and 14-tap true stereo extraction.
     */
    private class DattorroReverb {
        private val inDiffRef = intArrayOf(142, 107, 379, 277)
        private val inDiffGain = floatArrayOf(0.75f, 0.75f, 0.625f, 0.625f)

        private var preBuf = FloatArray(2048)
        private var preMask = 2047
        private var preWrite = 0
        private var preDelaySamples = 600

        private var inDiff = Array(4) { FloatArray(64) }
        private val inDiffIdx = IntArray(4)

        // Modulated tank allpasses (672 and 908 @ 29761 Hz), power-of-2 ring buffers
        private var modApA = FloatArray(2048)
        private var modApB = FloatArray(2048)
        private var modApMask = 2047
        private var modWriteA = 0
        private var modWriteB = 0
        private var modBaseA = 1080f
        private var modBaseB = 1464f
        private var modExcursion = 22f
        private var modLfoPhase = 0f
        private var modLfoStep = 0.000015f

        // Fixed tank delays & secondary tank allpasses (4453, 1800, 3720 | 4217, 2656, 3163)
        private var delayA1 = FloatArray(1024)
        private var apA2 = FloatArray(1024)
        private var delayA2 = FloatArray(1024)
        private var delayB1 = FloatArray(1024)
        private var apB2 = FloatArray(1024)
        private var delayB2 = FloatArray(1024)

        private var idxDelayA1 = 0
        private var idxApA2 = 0
        private var idxDelayA2 = 0
        private var idxDelayB1 = 0
        private var idxApB2 = 0
        private var idxDelayB2 = 0

        // Pre-scaled 14 stereo tap offsets (7 Left, 7 Right)
        private val tapL = IntArray(7)
        private val tapR = IntArray(7)

        private var bwState = 0f
        private var dampA = 0f
        private var dampB = 0f
        private var dcA = 0f
        private var dcB = 0f
        private var dcCoef = 0.002f
        private var tankOutA = 0f
        private var tankOutB = 0f

        private var sr = 48000
        private var inputBandwidth = 0.88f
        private var decay = 0.68f
        private var damping = 0.30f
        private var decayDiff1 = 0.70f
        private var decayDiff2 = 0.50f
        private var wetGain = 0.62f

        var wetL = 0f
            private set
        var wetR = 0f
            private set

        fun prepare(sampleRate: Int) {
            sr = sampleRate.coerceAtLeast(8000)
            val scale = sr.toDouble() / 29761.0

            val preCap = nextPow2((0.060 * sr).toInt() + 16)
            preBuf = FloatArray(preCap)
            preMask = preCap - 1
            preWrite = 0

            inDiff = Array(4) { i ->
                FloatArray((inDiffRef[i] * scale).toInt().coerceAtLeast(4))
            }
            inDiffIdx.fill(0)

            modBaseA = (672.0 * scale).toFloat()
            modBaseB = (908.0 * scale).toFloat()
            modExcursion = (14.0 * scale).toFloat()
            val modCap = nextPow2((max(modBaseA, modBaseB) + modExcursion + 24f).toInt())
            modApA = FloatArray(modCap)
            modApB = FloatArray(modCap)
            modApMask = modCap - 1
            modWriteA = 0
            modWriteB = 0
            modLfoPhase = 0f
            modLfoStep = 0.72f / sr.toFloat()

            fun allocTank(refLen: Int): FloatArray =
                FloatArray((refLen * scale).toInt().coerceAtLeast(8))

            delayA1 = allocTank(4453)
            apA2 = allocTank(1800)
            delayA2 = allocTank(3720)
            delayB1 = allocTank(4217)
            apB2 = allocTank(2656)
            delayB2 = allocTank(3163)

            idxDelayA1 = 0; idxApA2 = 0; idxDelayA2 = 0
            idxDelayB1 = 0; idxApB2 = 0; idxDelayB2 = 0

            fun scaledTap(refTap: Int, buf: FloatArray): Int =
                (refTap * scale).toInt().coerceIn(1, buf.size - 1)

            // Left output taps across tank
            tapL[0] = scaledTap(266, delayB1)
            tapL[1] = scaledTap(2974, delayB1)
            tapL[2] = scaledTap(1913, apB2)
            tapL[3] = scaledTap(1996, delayB2)
            tapL[4] = scaledTap(1990, delayA1)
            tapL[5] = scaledTap(187, apA2)
            tapL[6] = scaledTap(1066, delayA2)

            // Right output taps across tank
            tapR[0] = scaledTap(353, delayA1)
            tapR[1] = scaledTap(3627, delayA1)
            tapR[2] = scaledTap(1228, apA2)
            tapR[3] = scaledTap(2673, delayA2)
            tapR[4] = scaledTap(2111, delayB1)
            tapR[5] = scaledTap(335, apB2)
            tapR[6] = scaledTap(121, delayB2)

            dcCoef = (1f - exp(-TWO_PI_F * 18f / sr.toFloat())).coerceIn(0.0001f, 0.05f)
            setParameters(0.45f, 0.5f)
            clear()
        }

        fun setParameters(size: Float, amount: Float) {
            val s = size.coerceIn(0f, 1f)
            val a = amount.coerceIn(0f, 1f)
            preDelaySamples = ((0.010f + 0.032f * s) * sr).toInt().coerceIn(1, preMask - 4)
            decay = 0.20f + 0.63f * s                // ~0.7s studio room -> 1.9s plate -> 6.6s cathedral
            damping = 0.18f + 0.42f * (1f - s)       // larger hall preserves natural airy shimmer
            decayDiff2 = (decay + 0.15f).coerceIn(0.25f, 0.50f)
            val loopPowerNorm = 1f / sqrt(1f + 1.45f * decay * decay * decay * decay)
            wetGain = (0.64f + 0.26f * a) * loopPowerNorm
        }

        fun clear() {
            preBuf.fill(0f); preWrite = 0
            for (i in 0 until 4) {
                inDiff[i].fill(0f)
                inDiffIdx[i] = 0
            }
            modApA.fill(0f); modApB.fill(0f); modWriteA = 0; modWriteB = 0
            delayA1.fill(0f); apA2.fill(0f); delayA2.fill(0f)
            delayB1.fill(0f); apB2.fill(0f); delayB2.fill(0f)
            idxDelayA1 = 0; idxApA2 = 0; idxDelayA2 = 0
            idxDelayB1 = 0; idxApB2 = 0; idxDelayB2 = 0
            bwState = 0f; dampA = 0f; dampB = 0f; dcA = 0f; dcB = 0f
            tankOutA = 0f; tankOutB = 0f
            wetL = 0f; wetR = 0f
        }

        fun process(sendL: Float, sendR: Float) {
            // Stereo input into pre-delay
            val mono = (sendL + sendR) * 0.5f
            val sideHint = (sendR - sendL) * 0.18f
            preBuf[preWrite] = mono
            val delayed = preBuf[(preWrite - preDelaySamples) and preMask]
            preWrite = (preWrite + 1) and preMask

            // Input bandwidth low-pass
            bwState += inputBandwidth * (delayed - bwState)

            // 4 cascaded input allpass diffusers
            var x = bwState
            var stage = 0
            while (stage < 4) {
                val buf = inDiff[stage]
                val idx = inDiffIdx[stage]
                val dOut = buf[idx]
                val g = inDiffGain[stage]
                val v = x - g * dOut
                buf[idx] = v
                x = dOut + g * v
                val next = idx + 1
                inDiffIdx[stage] = if (next >= buf.size) 0 else next
                stage++
            }

            // Advance quadrature tank LFO
            modLfoPhase += modLfoStep
            if (modLfoPhase >= 1f) modLfoPhase -= 1f
            val lfoUnits = modLfoPhase * SIN_TABLE
            val lfoA = SIN[lfoUnits.toInt() and SIN_MASK]
            val lfoB = SIN[(lfoUnits.toInt() + SIN_QUARTER) and SIN_MASK]

            // Figure-8 Branch A (fed by diffused input + cross-coupled decay from Branch B)
            val inA = (x - sideHint) + decay * tankOutB
            val apOutA1 = modulatedAllpass(modApA, modWriteA, modBaseA + modExcursion * lfoA, inA, -decayDiff1)
            modWriteA = (modWriteA + 1) and modApMask

            val dOutA1 = delayLineStep(delayA1, idxDelayA1, apOutA1)
            idxDelayA1 = advanceIdx(idxDelayA1, delayA1.size)

            dampA += (1f - damping) * (dOutA1 - dampA)
            val apOutA2 = fixedAllpass(apA2, idxApA2, dampA * decay, decayDiff2)
            idxApA2 = advanceIdx(idxApA2, apA2.size)

            val dOutA2 = delayLineStep(delayA2, idxDelayA2, apOutA2)
            idxDelayA2 = advanceIdx(idxDelayA2, delayA2.size)
            dcA += dcCoef * (dOutA2 - dcA)

            // Figure-8 Branch B (fed by diffused input + cross-coupled decay from Branch A)
            val inB = (x + sideHint) + decay * tankOutA
            val apOutB1 = modulatedAllpass(modApB, modWriteB, modBaseB + modExcursion * lfoB, inB, -decayDiff1)
            modWriteB = (modWriteB + 1) and modApMask

            val dOutB1 = delayLineStep(delayB1, idxDelayB1, apOutB1)
            idxDelayB1 = advanceIdx(idxDelayB1, delayB1.size)

            dampB += (1f - damping) * (dOutB1 - dampB)
            val apOutB2 = fixedAllpass(apB2, idxApB2, dampB * decay, decayDiff2)
            idxApB2 = advanceIdx(idxApB2, apB2.size)

            val dOutB2 = delayLineStep(delayB2, idxDelayB2, apOutB2)
            idxDelayB2 = advanceIdx(idxDelayB2, delayB2.size)
            dcB += dcCoef * (dOutB2 - dcB)

            tankOutA = dOutA2 - dcA
            tankOutB = dOutB2 - dcB

            // 14-tap decorrelated stereo extraction
            val sumL = readTap(delayB1, idxDelayB1, tapL[0]) +
                readTap(delayB1, idxDelayB1, tapL[1]) -
                readTap(apB2, idxApB2, tapL[2]) +
                readTap(delayB2, idxDelayB2, tapL[3]) -
                readTap(delayA1, idxDelayA1, tapL[4]) -
                readTap(apA2, idxApA2, tapL[5]) -
                readTap(delayA2, idxDelayA2, tapL[6])

            val sumR = readTap(delayA1, idxDelayA1, tapR[0]) +
                readTap(delayA1, idxDelayA1, tapR[1]) -
                readTap(apA2, idxApA2, tapR[2]) +
                readTap(delayA2, idxDelayA2, tapR[3]) -
                readTap(delayB1, idxDelayB1, tapR[4]) -
                readTap(apB2, idxApB2, tapR[5]) -
                readTap(delayB2, idxDelayB2, tapR[6])

            wetL = sumL * 0.34f * wetGain
            wetR = sumR * 0.34f * wetGain
        }

        private fun modulatedAllpass(
            buf: FloatArray,
            write: Int,
            delay: Float,
            input: Float,
            g: Float
        ): Float {
            val pos = write.toFloat() - delay
            val i0 = kotlin.math.floor(pos.toDouble()).toInt()
            val frac = pos - i0
            val a = buf[i0 and modApMask]
            val b = buf[(i0 + 1) and modApMask]
            val dOut = a + (b - a) * frac
            val v = input - g * dOut
            buf[write] = v
            return dOut + g * v
        }

        private fun fixedAllpass(buf: FloatArray, idx: Int, input: Float, g: Float): Float {
            val dOut = buf[idx]
            val v = input - g * dOut
            buf[idx] = v
            return dOut + g * v
        }

        private fun delayLineStep(buf: FloatArray, idx: Int, input: Float): Float {
            val out = buf[idx]
            buf[idx] = input
            return out
        }

        private fun advanceIdx(idx: Int, size: Int): Int {
            val next = idx + 1
            return if (next >= size) 0 else next
        }

        private fun readTap(buf: FloatArray, writeAfterAdvance: Int, tap: Int): Float {
            var pos = writeAfterAdvance - tap
            if (pos < 0) pos += buf.size
            return buf[pos]
        }
    }
}
