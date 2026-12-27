package com.lastwave.app.playback

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh

/** Spatializer modes selectable from the Now Playing pill & controls panel. */
enum class SpatializationMode(val label: String) {
    OFF("Off"),
    D8("8D"),
    D16("16D"),
}

/** Motion paths selectable inside the 8D / 16D controls panel. */
enum class SpatialPath(val label: String) {
    CLASSIC("Classic"),
    ORBIT("Orbit"),
    FIGURE8("Figure 8"),
}

/**
 * Psychoacoustic binaural 8D / 16D spatializer running in the Float32 DSP chain.
 *
 * Replaces flat amplitude panning with externalized headphone cues:
 * - Mono-bass anchor (< 115 Hz) keeps kick/sub-bass centered while mids/highs orbit.
 * - Full 360-degree polar azimuth rotation across Classic, Orbit, and Figure-8 paths.
 * - Stereo-preserving virtual speaker pair for 8D; dual counter-orbiting core/halo layers
 *   with overhead elevation pinna shimmer for 16D.
 * - Woodworth spherical-head ITD on the contralateral (far) ear only, fractional linear delay.
 * - Contralateral acoustic head-shadow lowpass (16 kHz -> 1.4 kHz).
 * - Fixed-frequency Cytomic TPT SVFs for click-free front/back pinna EQ & behind-head notch.
 * - Pre-delayed stereo cross-ear early reflections + 4-line pairwise-coprime Householder Jot
 *   FDN hall reverb controlled by [roomSpace], with equal-loudness calibration and zero-GC processing.
 */
class SpatializationStage {
    @Volatile var mode: SpatializationMode = SpatializationMode.OFF
    @Volatile var path: SpatialPath = SpatialPath.CLASSIC
    @Volatile var speedScale: Float = 1f
    @Volatile var intensity: Float = 1f
    @Volatile var roomSpace: Float = 0.65f
    @Volatile var vocalFocus: Float = 0.65f
    @Volatile var beatSync: Boolean = false
    @Volatile private var externalBeatEnvelope: Float = 0f

    fun setBeatEnvelope(level: Float) {
        externalBeatEnvelope = level.coerceIn(0f, 1f)
    }

    private var configuredRate = 0
    private var invSampleRate = 1.0 / 48000.0
    private var rampAlpha = 0.001f
    private var bassAlpha = 0.015f
    private var haloSplitAlpha = 0.25f
    private var fastEnvAlpha = 0.005f
    private var slowEnvAlpha = 0.0001f
    private var beatFollowAlpha = 0.003f

    // Continuous LFO phase in [0, 2*PI) + smoothly interpolated parameter targets.
    private var phase = 0.0
    private var modeBlend = 0f
    private var smooth16D = 0f
    private var smoothIntensity = 1f
    private var smoothSpace = 0.65f
    private var smoothSpeed = 1f
    private var smoothVocal = 0.65f
    private var smoothBeatSync = 0f
    private var fastBassEnv = 0f
    private var slowBassEnv = 0f
    private var beatFollower = 0f
    private var dirty = false

    // Mono-bass anchor and 16D high-frequency halo splitter state.
    private var bassLpL = 0f
    private var bassLpR = 0f
    private var haloLpL = 0f
    private var haloLpR = 0f

    // Preallocated stereo virtual-source ITD delay rings + contralateral head-shadow LPFs.
    private var itdCap = 0
    private var itdRingA = FloatArray(0)
    private var itdRingB = FloatArray(0)
    private var itdPos = 0
    private var shadow1L = 0f
    private var shadow1R = 0f
    private var shadow2L = 0f
    private var shadow2R = 0f

    // 16D micro-allpass decorrelator on halo layer for spaciousness even on mono vocals.
    private var haloApBuf = FloatArray(0)
    private var haloApLen = 0
    private var haloApPos = 0

    // Fixed-frequency Cytomic TPT SVFs: coefficients cached cleanly at control rate.
    private val vocalBodyM = TptBellSvf()
    private val vocalPresM = TptBellSvf()
    private val torsoSvfL = TptBellSvf()
    private val torsoSvfR = TptBellSvf()
    private val pinnaPresL = TptBellSvf()
    private val pinnaPresR = TptBellSvf()
    private val pinnaNotchL = TptBellSvf()
    private val pinnaNotchR = TptBellSvf()
    private val elevSvfL = TptBellSvf()
    private val elevSvfR = TptBellSvf()

    private var aNearCoeff = 0.90f
    private var limAttackCoeff = 0.04f
    private var limReleaseCoeff = 0.0003f
    private var envLimGain = 1f

    // Block-rate (CONTROL_INTERVAL) interpolated binaural controls for Sources A and B.
    private var ctrlCountdown = 0
    private var curGL_A = 1f; private var stepGL_A = 0f
    private var curGR_A = 1f; private var stepGR_A = 0f
    private var curItdA = 0f; private var stepItdA = 0f
    private var curAFarA = 0.5f; private var stepAFarA = 0f
    private var curEffSA = 0f
    private var curGL_B = 1f; private var stepGL_B = 0f
    private var curGR_B = 1f; private var stepGR_B = 0f
    private var curItdB = 0f; private var stepItdB = 0f
    private var curAFarB = 0.5f; private var stepAFarB = 0f
    private var curEffSB = 0f
    private var curBassPan = 0f; private var stepBassPan = 0f

    // Stereo pre-delay & cross-ear early reflection buffers.
    private var preCap = 0
    private var preBufL = FloatArray(0)
    private var preBufR = FloatArray(0)
    private var prePos = 0
    private var preDelay8DSamps = 0
    private var preDelay16DSamps = 0
    private var erTapCross1 = 0
    private var erTapCross2 = 0
    private var erTapSame1 = 0
    private var erTapSame2 = 0

    // 4-line pairwise-coprime Householder FDN hall reverb.
    private val fdnBufs = Array(FDN_LINES) { FloatArray(0) }
    private val fdnLens = IntArray(FDN_LINES)
    private val fdnPos = IntArray(FDN_LINES)
    private val fdnDamp = FloatArray(FDN_LINES)
    private val fdnGains8D = FloatArray(FDN_LINES)
    private val fdnGains16D = FloatArray(FDN_LINES)
    private var dampAlpha8D = 0.35f
    private var dampAlpha16D = 0.45f

    // Reusable scratch outputs (zero per-sample allocations).
    private var panResL = 0f
    private var panResR = 0f
    private var calcGL = 1f
    private var calcGR = 1f
    private var calcItd = 0f
    private var calcAFar = 0.5f
    private var calcEffS = 0f

    fun process(output: ByteBuffer, channelCount: Int, sampleRateHz: Int) {
        if (channelCount != 2 || sampleRateHz <= 0) return

        val activeMode = mode
        val targetOn = if (activeMode != SpatializationMode.OFF) 1f else 0f
        if (targetOn == 0f && modeBlend < 1e-4f) {
            modeBlend = 0f
            if (dirty) resetAudioState()
            return
        }

        ensureConfigured(sampleRateHz)

        val buf = output.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val startByte = buf.position()
        val frameCount = buf.remaining() / 8
        if (frameCount <= 0) return

        dirty = true
        val target16D = if (activeMode == SpatializationMode.D16) 1f else 0f
        val targetIntensity = intensity.coerceIn(0f, 1f)
        val targetSpace = roomSpace.coerceIn(0f, 1f)
        val targetSpeed = speedScale.coerceIn(0.4f, 2.2f)
        val targetVocal = vocalFocus.coerceIn(0f, 1f)
        val targetBeatSync = if (beatSync) 1f else 0f
        val extBeat = externalBeatEnvelope.coerceIn(0f, 1f)
        val currentPath = path

        val rAlpha = rampAlpha
        val bAlpha = bassAlpha
        val hAlpha = haloSplitAlpha
        val fAlpha = fastEnvAlpha
        val sAlpha = slowEnvAlpha
        val bfAlpha = beatFollowAlpha
        val sr = sampleRateHz
        val twoPi = TWO_PI
        val baseInc = twoPi * BASE_ORBIT_HZ * invSampleRate
        val invCtrl = 1f / CONTROL_INTERVAL
        val aNear = aNearCoeff
        val limAtt = limAttackCoeff
        val limRel = limReleaseCoeff

        var blend = modeBlend
        var blend16 = smooth16D
        var effInt = smoothIntensity
        var effSpc = smoothSpace
        var spd = smoothSpeed
        var effVoc = smoothVocal
        var syncOn = smoothBeatSync
        var fBass = fastBassEnv
        var sBass = slowBassEnv
        var bFollow = beatFollower
        var ph = phase
        var limGain = envLimGain

        var bLpL = bassLpL
        var bLpR = bassLpR
        var hLpL = haloLpL
        var hLpR = haloLpR

        var byteIdx = startByte
        for (i in 0 until frameCount) {
            blend += (targetOn - blend) * rAlpha
            blend16 += (target16D - blend16) * rAlpha
            effInt += (targetIntensity - effInt) * rAlpha
            effSpc += (targetSpace - effSpc) * rAlpha
            spd += (targetSpeed - spd) * rAlpha
            effVoc += (targetVocal - effVoc) * rAlpha
            syncOn += (targetBeatSync - syncOn) * rAlpha

            val rawL = buf.getFloat(byteIdx)
            val rawR = buf.getFloat(byteIdx + 4)

            // 1. Sub/low-bass anchor (< 115 Hz) preserves center punch while highs orbit.
            bLpL += (rawL - bLpL) * bAlpha
            bLpR += (rawR - bLpR) * bAlpha
            val hiL = rawL - bLpL
            val hiR = rawR - bLpR
            val bassM = (bLpL + bLpR) * 0.5f
            val absBass = if (bassM >= 0f) bassM else -bassM
            fBass += (absBass - fBass) * fAlpha
            sBass += (absBass - sBass) * sAlpha
            val kickOnset = ((fBass - sBass * 1.12f) / (sBass + 0.03f)).coerceIn(0f, 1f)
            val targetBeat = (if (kickOnset > extBeat) kickOnset else extBeat) * syncOn
            bFollow += (targetBeat - bFollow) * bfAlpha

            // 2. Update trigonometric orbit geometry, Woodworth ITD/ILD ramps & SVF coeffs
            //    every CONTROL_INTERVAL (16 frames = 0.33 ms @ 48kHz), saving ~90% renderer CPU.
            if (ctrlCountdown <= 0) {
                ctrlCountdown = CONTROL_INTERVAL - 1
                val futurePh = (ph + baseInc * spd * (1f + 0.72f * bFollow) * CONTROL_INTERVAL) % twoPi
                val phEval = if (futurePh < 0.0) futurePh + twoPi else futurePh
                val theta1: Double
                val theta2: Double
                val baseProximity: Float
                when (currentPath) {
                    SpatialPath.CLASSIC -> {
                        theta1 = phEval
                        theta2 = -phEval + 0.85
                        baseProximity = 1f
                    }
                    SpatialPath.ORBIT -> {
                        theta1 = phEval + 0.25 * sin(2.0 * phEval)
                        theta2 = -(phEval * 1.25) + 1.1
                        baseProximity = (0.88 + 0.22 * (-cos(2.0 * phEval))).toFloat()
                    }
                    SpatialPath.FIGURE8 -> {
                        val x = sin(phEval)
                        val y = cos(2.0 * phEval)
                        theta1 = atan2(x, y)
                        theta2 = atan2(-x, -y)
                        baseProximity = (0.90 + 0.18 * cos(phEval)).toFloat()
                    }
                }
                val proximity = baseProximity * (1f + 0.14f * bFollow)
                val depth = (effInt * proximity).coerceIn(0f, 1.15f)
                val inv16 = 1f - blend16
                val thA = theta1 * inv16 + theta1 * blend16
                val thB = (theta1 + PI * 0.48) * inv16 + theta2 * blend16

                computeBinauralParams(thA, depth, sr, effVoc)
                stepGL_A = (calcGL - curGL_A) * invCtrl
                stepGR_A = (calcGR - curGR_A) * invCtrl
                stepItdA = (calcItd - curItdA) * invCtrl
                stepAFarA = (calcAFar - curAFarA) * invCtrl
                curEffSA = calcEffS

                computeBinauralParams(thB, depth, sr, 0f)
                stepGL_B = (calcGL - curGL_B) * invCtrl
                stepGR_B = (calcGR - curGR_B) * invCtrl
                stepItdB = (calcItd - curItdB) * invCtrl
                stepAFarB = (calcAFar - curAFarB) * invCtrl
                curEffSB = calcEffS

                val targetBassPan = sin(theta1).toFloat() * 0.22f * effInt
                stepBassPan = (targetBassPan - curBassPan) * invCtrl

                // Update Cytomic TPT SVF bell parameters at block rate (zero per-sample exp()).
                vocalBodyM.updateCoeffs(0.80, 2.4 * effVoc)
                vocalPresM.updateCoeffs(0.78, 2.9 * effVoc)

                val elev = sin(phEval * 1.5) * effInt * blend16
                elevSvfL.updateCoeffs(1.5, 2.8 * elev)
                elevSvfR.updateCoeffs(1.5, -2.5 * elev)

                val fbCos = cos(theta1).toFloat()
                val frontness = if (fbCos > 0f) fbCos else 0f
                val backness = if (fbCos < 0f) -fbCos else 0f
                val torsoDb = (1.0f * effVoc * effInt).toDouble()
                val presDb = ((1.4f + 0.6f * effVoc) * frontness - 1.35f * (1f - 0.55f * effVoc) * backness) * effInt
                val notchDb = (-3.6f * (1f - 0.35f * effVoc) * backness.pow(1.1f)) * effInt
                torsoSvfL.updateCoeffs(1.0, torsoDb)
                torsoSvfR.updateCoeffs(1.0, torsoDb)
                pinnaPresL.updateCoeffs(1.1, presDb.toDouble())
                pinnaPresR.updateCoeffs(1.1, presDb.toDouble())
                pinnaNotchL.updateCoeffs(2.2, notchDb.toDouble())
                pinnaNotchR.updateCoeffs(2.2, notchDb.toDouble())
            } else {
                ctrlCountdown -= 1
            }

            curGL_A += stepGL_A
            curGR_A += stepGR_A
            curItdA += stepItdA
            curAFarA += stepAFarA
            curGL_B += stepGL_B
            curGR_B += stepGR_B
            curItdB += stepItdB
            curAFarB += stepAFarB
            curBassPan += stepBassPan

            // 3. Orthogonal Mid / Side decomposition (zero comb notch on centered vocals).
            hLpL += (hiL - hLpL) * hAlpha
            hLpR += (hiR - hLpR) * hAlpha
            val rawMidHi = (hiL + hiR) * 0.5f
            val sideHi = (hiL - hiR) * 0.5f
            val airL = hiL - hLpL
            val airR = hiR - hLpR

            var vocalMid = vocalBodyM.tick(rawMidHi)
            vocalMid = vocalPresM.tick(vocalMid)

            val d8SrcA = vocalMid * (1.01f + 0.14f * effVoc)
            val d8SrcB = sideHi * (0.92f - 0.12f * effVoc)

            val haloDelayed = haloApBuf[haloApPos]
            val haloRaw = sideHi * (1.10f - 0.14f * effVoc) +
                (airL - airR) * 0.34f +
                (airL + airR) * (0.14f * (1f - 0.65f * effVoc))
            val haloDiffused = -0.42f * haloRaw + haloDelayed
            haloApBuf[haloApPos] = haloRaw + 0.42f * haloDiffused
            haloApPos = if (haloApPos + 1 >= haloApLen) 0 else haloApPos + 1

            val d16SrcA = vocalMid * (1.01f + 0.16f * effVoc)
            val d16SrcB = haloDiffused * (0.86f - 0.10f * effVoc)

            val inv16 = 1f - blend16
            val srcA = d8SrcA * inv16 + d16SrcA * blend16
            val srcB = d8SrcB * inv16 + d16SrcB * blend16

            // 4. Binaural Woodworth ITD + ILD + Contralateral Head-Shadow LPF for both sources.
            itdRingA[itdPos] = srcA
            itdRingB[itdPos] = srcB
            applyBinauralSource(srcA, itdRingA, curGL_A, curGR_A, curItdA, curAFarA, aNear, curEffSA, isSourceA = true)
            val lA = panResL
            val rA = panResR
            applyBinauralSource(srcB, itdRingB, curGL_B, curGR_B, curItdB, curAFarB, aNear, curEffSB, isSourceA = false)
            var lB = panResL
            var rB = panResR
            itdPos = if (itdPos + 1 >= itdCap) 0 else itdPos + 1

            // 5. 16D Overhead Elevation Pinna Shimmer applied selectively to the Halo layer.
            lB = elevSvfL.tick(lB)
            rB = elevSvfR.tick(rB)

            var earL = lA + lB
            var earR = rA + rB

            // 6. KEMAR Torso & Front / Back Pinna TPT SVF.
            earL = torsoSvfL.tick(earL)
            earR = torsoSvfR.tick(earR)
            earL = pinnaPresL.tick(earL)
            earR = pinnaPresR.tick(earR)
            earL = pinnaNotchL.tick(earL)
            earR = pinnaNotchR.tick(earR)

            // 7. Re-anchor low-end bass cleanly.
            val bassS = (bLpL - bLpR) * 0.5f
            earL += bassM * (1f - curBassPan) + bassS * 0.5f
            earR += bassM * (1f + curBassPan) - bassS * 0.5f

            // 8. Pre-delayed cross-ear early reflections + 4-line Householder FDN reverb.
            preBufL[prePos] = earL
            preBufR[prePos] = earR

            val preL8 = preBufL[wrapIdx(prePos - preDelay8DSamps, preCap)]
            val preR8 = preBufR[wrapIdx(prePos - preDelay8DSamps, preCap)]
            val preL16 = preBufL[wrapIdx(prePos - preDelay16DSamps, preCap)]
            val preR16 = preBufR[wrapIdx(prePos - preDelay16DSamps, preCap)]
            val pL = preL8 * inv16 + preL16 * blend16
            val pR = preR8 * inv16 + preR16 * blend16

            val erL = preBufR[wrapIdx(prePos - erTapCross1, preCap)] * 0.24f +
                preBufL[wrapIdx(prePos - erTapSame1, preCap)] * 0.14f
            val erR = preBufL[wrapIdx(prePos - erTapCross2, preCap)] * 0.24f +
                preBufR[wrapIdx(prePos - erTapSame2, preCap)] * 0.14f
            prePos = if (prePos + 1 >= preCap) 0 else prePos + 1

            val injM = (pL + pR) * (0.28f - 0.08f * effVoc)
            val injS = (pL - pR) * 0.42f
            val dAlpha = dampAlpha8D * inv16 + dampAlpha16D * blend16

            var t0 = 0f
            var t1 = 0f
            var t2 = 0f
            var t3 = 0f
            for (j in 0 until FDN_LINES) {
                val p = fdnPos[j]
                val rawTap = fdnBufs[j][p]
                val d = fdnDamp[j] + (rawTap - fdnDamp[j]) * dAlpha
                fdnDamp[j] = d
                val loopG = fdnGains8D[j] * inv16 + fdnGains16D[j] * blend16
                val weighted = d * loopG
                when (j) {
                    0 -> t0 = weighted
                    1 -> t1 = weighted
                    2 -> t2 = weighted
                    else -> t3 = weighted
                }
            }
            val hSum = 0.5f * (t0 + t1 + t2 + t3)
            writeFdnLine(0, (t0 - hSum) + (injM + injS))
            writeFdnLine(1, (t1 - hSum) + (injM - injS))
            writeFdnLine(2, (t2 - hSum) + (injM - injS * 0.7f))
            writeFdnLine(3, (t3 - hSum) + (injM + injS * 0.7f))

            val revL = (t0 + t2 - t1 - t3) * 0.5f
            val revR = (t0 - t2 + t1 - t3) * 0.5f

            val wetScale = (0.19f * inv16 + 0.26f * blend16) * effSpc
            val dryScale = 1f / (1f + 0.04f * effSpc)
            val makeup = 1.01f * inv16 + 1.04f * blend16

            val wetL = (earL * dryScale + (revL + erL) * wetScale) * makeup
            val wetR = (earR * dryScale + (revR + erR) * wetScale) * makeup

            val mixedL = rawL + (wetL - rawL) * blend
            val mixedR = rawR + (wetR - rawR) * blend

            // Smooth stereo-linked peak-riding envelope limiter eliminates 808 waveshaper IM chop.
            val absL = if (mixedL >= 0f) mixedL else -mixedL
            val absR = if (mixedR >= 0f) mixedR else -mixedR
            val peak = if (absL > absR) absL else absR
            val targetGain = if (peak > 0.945f) 0.945f / peak else 1f
            limGain = if (targetGain < limGain) {
                limGain + (targetGain - limGain) * limAtt
            } else {
                val r = limGain + (1f - limGain) * limRel
                if (1f - r < 1e-5f) 1f else r
            }
            val outL = safetyClip(mixedL * limGain)
            val outR = safetyClip(mixedR * limGain)

            buf.putFloat(byteIdx, outL)
            buf.putFloat(byteIdx + 4, outR)
            byteIdx += 8

            ph += baseInc * spd * (1f + 0.72f * bFollow)
            if (ph >= twoPi) ph -= twoPi
        }

        modeBlend = blend
        smooth16D = blend16
        smoothIntensity = effInt
        smoothSpace = effSpc
        smoothSpeed = spd
        smoothVocal = effVoc
        smoothBeatSync = syncOn
        fastBassEnv = fBass
        slowBassEnv = sBass
        beatFollower = bFollow
        phase = ph
        bassLpL = bLpL
        bassLpR = bLpR
        haloLpL = hLpL
        haloLpR = hLpR
        envLimGain = limGain
    }

    fun reset() {
        phase = 0.0
        modeBlend = 0f
        smooth16D = if (mode == SpatializationMode.D16) 1f else 0f
        smoothIntensity = intensity.coerceIn(0f, 1f)
        smoothSpace = roomSpace.coerceIn(0f, 1f)
        smoothSpeed = speedScale.coerceIn(0.4f, 2.2f)
        smoothVocal = vocalFocus.coerceIn(0f, 1f)
        smoothBeatSync = if (beatSync) 1f else 0f
        resetAudioState()
    }

    private fun resetAudioState() {
        fastBassEnv = 0f
        slowBassEnv = 0f
        beatFollower = 0f
        bassLpL = 0f
        bassLpR = 0f
        haloLpL = 0f
        haloLpR = 0f
        shadow1L = 0f
        shadow1R = 0f
        shadow2L = 0f
        shadow2R = 0f
        itdPos = 0
        haloApPos = 0
        prePos = 0
        ctrlCountdown = 0
        envLimGain = 1f
        curGL_A = 1f; stepGL_A = 0f; curGR_A = 1f; stepGR_A = 0f
        curItdA = 0f; stepItdA = 0f; curAFarA = 0.5f; stepAFarA = 0f; curEffSA = 0f
        curGL_B = 1f; stepGL_B = 0f; curGR_B = 1f; stepGR_B = 0f
        curItdB = 0f; stepItdB = 0f; curAFarB = 0.5f; stepAFarB = 0f; curEffSB = 0f
        curBassPan = 0f; stepBassPan = 0f
        if (itdRingA.isNotEmpty()) itdRingA.fill(0f)
        if (itdRingB.isNotEmpty()) itdRingB.fill(0f)
        if (haloApBuf.isNotEmpty()) haloApBuf.fill(0f)
        if (preBufL.isNotEmpty()) preBufL.fill(0f)
        if (preBufR.isNotEmpty()) preBufR.fill(0f)
        vocalBodyM.reset()
        vocalPresM.reset()
        torsoSvfL.reset()
        torsoSvfR.reset()
        pinnaPresL.reset()
        pinnaPresR.reset()
        pinnaNotchL.reset()
        pinnaNotchR.reset()
        elevSvfL.reset()
        elevSvfR.reset()
        for (j in 0 until FDN_LINES) {
            if (fdnBufs[j].isNotEmpty()) fdnBufs[j].fill(0f)
            fdnPos[j] = 0
            fdnDamp[j] = 0f
        }
        dirty = false
    }

    private fun writeFdnLine(idx: Int, value: Float) {
        val len = fdnLens[idx]
        var p = fdnPos[idx]
        fdnBufs[idx][p] = value
        p += 1
        fdnPos[idx] = if (p >= len) 0 else p
    }

    private fun computeBinauralParams(
        theta: Double,
        depth: Float,
        sr: Int,
        vocalSupport: Float,
    ) {
        val s = sin(theta).toFloat()
        val effS = (s * depth).coerceIn(-1f, 1f)
        val rightW = 0.5f * (1f + effS)
        val leftW = 1f - rightW

        val floorSpan = 0.76f - 0.14f * vocalSupport.coerceIn(0f, 1f)
        val floor = 1f - floorSpan * depth.coerceIn(0f, 1f)
        val span = 1.02f - floor
        var gL = floor + span * leftW.pow(0.72f)
        var gR = floor + span * rightW.pow(0.72f)
        val rmsNorm = sqrt((gL * gL + gR * gR) * 0.5f)
        if (rmsNorm > 1e-4f) {
            gL /= rmsNorm
            gR /= rmsNorm
        }

        val latAbs = abs(asin(effS.coerceIn(-1f, 1f)))
        val itdSamps = WOODWORTH_SCALE * (latAbs + abs(effS)) * sr
        val fcFar = 16000.0 - 14600.0 * abs(effS).toDouble().pow(0.85)

        calcGL = gL
        calcGR = gR
        calcItd = itdSamps
        calcAFar = onePoleCoeff(fcFar, sr)
        calcEffS = effS
    }

    private fun applyBinauralSource(
        srcVal: Float,
        ring: FloatArray,
        gL: Float,
        gR: Float,
        itdSamps: Float,
        aFar: Float,
        aNear: Float,
        effS: Float,
        isSourceA: Boolean,
    ) {
        val farRaw = readItdFractional(ring, itdSamps)
        var shL = if (isSourceA) shadow1L else shadow2L
        var shR = if (isSourceA) shadow1R else shadow2R

        if (effS >= 0f) {
            shR += (srcVal - shR) * aNear
            shL += (farRaw - shL) * aFar
            panResL = shL * gL
            panResR = srcVal * gR
        } else {
            shL += (srcVal - shL) * aNear
            shR += (farRaw - shR) * aFar
            panResL = srcVal * gL
            panResR = shR * gR
        }

        if (isSourceA) {
            shadow1L = shL
            shadow1R = shR
        } else {
            shadow2L = shL
            shadow2R = shR
        }
    }

    private fun readItdFractional(ring: FloatArray, delaySamples: Float): Float {
        val d = delaySamples.coerceIn(0f, (itdCap - 3).toFloat())
        val intDelay = d.toInt()
        val frac = d - intDelay
        val idxA = wrapIdx(itdPos - intDelay, itdCap)
        val idxB = wrapIdx(idxA - 1, itdCap)
        return ring[idxA] * (1f - frac) + ring[idxB] * frac
    }

    private fun ensureConfigured(sampleRateHz: Int) {
        if (configuredRate == sampleRateHz && itdCap > 0) return
        configuredRate = sampleRateHz
        invSampleRate = 1.0 / sampleRateHz.toDouble()

        rampAlpha = (1.0 - exp(-1.0 / (0.025 * sampleRateHz))).toFloat().coerceIn(0.0002f, 0.5f)
        bassAlpha = onePoleCoeff(115.0, sampleRateHz)
        haloSplitAlpha = onePoleCoeff(2400.0, sampleRateHz)
        fastEnvAlpha = onePoleCoeff(22.0, sampleRateHz)
        slowEnvAlpha = onePoleCoeff(0.55, sampleRateHz)
        beatFollowAlpha = onePoleCoeff(18.0, sampleRateHz)
        aNearCoeff = onePoleCoeff(18000.0, sampleRateHz)
        limAttackCoeff = (1.0 - exp(-1.0 / (0.0008 * sampleRateHz))).toFloat().coerceIn(0.005f, 1.0f)
        limReleaseCoeff = (1.0 - exp(-1.0 / (0.075 * sampleRateHz))).toFloat().coerceIn(0.00005f, 0.1f)

        vocalBodyM.configure(260.0, sampleRateHz)
        vocalPresM.configure(2650.0, sampleRateHz)
        torsoSvfL.configure(1150.0, sampleRateHz)
        torsoSvfR.configure(1150.0, sampleRateHz)
        pinnaPresL.configure(3200.0, sampleRateHz)
        pinnaPresR.configure(3200.0, sampleRateHz)
        pinnaNotchL.configure(7600.0, sampleRateHz)
        pinnaNotchR.configure(7600.0, sampleRateHz)
        elevSvfL.configure(9200.0, sampleRateHz)
        elevSvfR.configure(9200.0, sampleRateHz)

        itdCap = (sampleRateHz * 0.002f).toInt().coerceAtLeast(64)
        itdRingA = FloatArray(itdCap)
        itdRingB = FloatArray(itdCap)

        haloApLen = ((sampleRateHz * 0.0041f).toInt().coerceAtLeast(19)) or 1
        haloApBuf = FloatArray(haloApLen)

        preCap = (sampleRateHz * 0.040f).toInt().coerceAtLeast(64)
        preBufL = FloatArray(preCap)
        preBufR = FloatArray(preCap)
        preDelay8DSamps = (sampleRateHz * 0.015f).toInt().coerceIn(8, preCap - 2)
        preDelay16DSamps = (sampleRateHz * 0.025f).toInt().coerceIn(12, preCap - 2)
        erTapCross1 = (sampleRateHz * 0.011f).toInt().coerceIn(4, preCap - 2)
        erTapCross2 = (sampleRateHz * 0.013f).toInt().coerceIn(4, preCap - 2)
        erTapSame1 = (sampleRateHz * 0.019f).toInt().coerceIn(6, preCap - 2)
        erTapSame2 = (sampleRateHz * 0.022f).toInt().coerceIn(6, preCap - 2)

        dampAlpha8D = onePoleCoeff(4200.0, sampleRateHz)
        dampAlpha16D = onePoleCoeff(5200.0, sampleRateHz)

        // Pairwise-coprime prime-derived delay lengths eliminate metallic flutter modes.
        val baseMs = floatArrayOf(27.1f, 35.3f, 44.9f, 56.3f)
        for (j in 0 until FDN_LINES) {
            var len = (sampleRateHz * baseMs[j] / 1000f).toInt().coerceAtLeast(31) or 1
            while (hasCommonFactor(len, fdnLens, j)) {
                len += 2
            }
            fdnLens[j] = len
            fdnBufs[j] = FloatArray(len)
            val delaySec = len.toDouble() / sampleRateHz.toDouble()
            fdnGains8D[j] = 10.0.pow(-3.0 * delaySec / 0.55).toFloat()
            fdnGains16D[j] = 10.0.pow(-3.0 * delaySec / 1.15).toFloat()
        }

        resetAudioState()
    }

    private fun onePoleCoeff(cutoffHz: Double, sr: Int): Float {
        val safeHz = cutoffHz.coerceIn(10.0, sr * 0.42)
        return (1.0 - exp(-TWO_PI * safeHz / sr)).toFloat().coerceIn(0.0001f, 0.99f)
    }

    private fun wrapIdx(idx: Int, cap: Int): Int {
        val m = idx % cap
        return if (m < 0) m + cap else m
    }

    private fun hasCommonFactor(candidate: Int, existing: IntArray, count: Int): Boolean {
        for (k in 0 until count) {
            if (gcd(candidate, existing[k]) != 1) return true
        }
        return false
    }

    private fun gcd(a: Int, b: Int): Int {
        var x = a
        var y = b
        while (y != 0) {
            val t = x % y
            x = y
            y = t
        }
        return x
    }

    /** Sub-millisecond transient safety catch only above 0.965, bounded below 0 dBFS. */
    private fun safetyClip(x: Float): Float {
        val a = if (x >= 0f) x else -x
        if (a <= 0.965f) return x
        val excess = a - 0.965f
        val limited = 0.965f + 0.032f * tanh((excess / 0.032f).toDouble()).toFloat()
        return if (x >= 0f) limited else -limited
    }

    /** Fixed-frequency Cytomic TPT SVF bell — block-rate updated coeffs, click-free audio tick. */
    private class TptBellSvf {
        private var g = 0.25
        private var ic1eq = 0.0
        private var ic2eq = 0.0
        private var cachedA1 = 0.5
        private var cachedA2 = 0.1
        private var cachedA3 = 0.02
        private var cachedKBoost = 0.0
        private var lastQ = Double.NaN
        private var lastGainDb = Double.NaN

        fun configure(freqHz: Double, sr: Int) {
            g = tan(PI * freqHz.coerceAtMost(sr * 0.42) / sr)
            lastQ = Double.NaN
            lastGainDb = Double.NaN
        }

        fun updateCoeffs(q: Double, gainDb: Double) {
            if (gainDb == lastGainDb && q == lastQ) return
            lastQ = q
            lastGainDb = gainDb
            val a = exp(gainDb * DB_TO_BELL_A)
            val k = 1.0 / (q * a)
            val a1 = 1.0 / (1.0 + g * (g + k))
            val a2 = g * a1
            cachedA1 = a1
            cachedA2 = a2
            cachedA3 = g * a2
            cachedKBoost = k * (a * a - 1.0)
        }

        fun tick(x: Float): Float {
            val xd = x.toDouble()
            val v3 = xd - ic2eq
            val v1 = cachedA1 * ic1eq + cachedA2 * v3
            val v2 = ic2eq + cachedA2 * ic1eq + cachedA3 * v3
            ic1eq = 2.0 * v1 - ic1eq
            ic2eq = 2.0 * v2 - ic2eq
            return (xd + cachedKBoost * v1).toFloat()
        }

        fun reset() {
            ic1eq = 0.0
            ic2eq = 0.0
            lastQ = Double.NaN
            lastGainDb = Double.NaN
        }

        private companion object {
            const val DB_TO_BELL_A = 0.05756462732485114 // ln(10) / 40
        }
    }

    private companion object {
        const val TWO_PI = 2.0 * PI
        const val BASE_ORBIT_HZ = 0.115
        const val WOODWORTH_SCALE = 0.0875f / 344.0f // ~254.36 us nominal head radius/speed of sound
        const val FDN_LINES = 4
        const val CONTROL_INTERVAL = 16
    }
}
