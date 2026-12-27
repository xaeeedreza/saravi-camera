package com.saravi.camera.core

import android.content.Context
import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Closed-loop Self-Evolving Optical Auto-Calibration Engine (v3.2.0).
 * Persists per-lighting-band (DARK / INDOOR / DAYLIGHT) optical genomes in SharedPreferences.
 * Evaluates a real 5-axis Optical Fitness score (MTF clarity w/ ringing cap, flat SNR,
 * histogram dynamic range entropy - clipping, gray-world WB neutrality, frame latency budget)
 * and runs strict scene-stable hill-climbing with automatic rollback on regression.
 */
class SaraviAutoEvolutionEngine(context: Context) {

    enum class LightBand { DARK, INDOOR, DAYLIGHT }

    data class OpticalGenome(
        var denoiseBias: Float = 0.0f,       // [-0.18..+0.18]
        var sharpBoost: Float = 0.36f,       // [0.25..0.85]
        var claheBoost: Float = 0.30f,       // [0.12..0.55]
        var lowLightBias: Float = 0.0f,      // [-0.10..+0.18]
        var toneContrastBias: Float = 0.0f,  // [-0.12..+0.12]
        var generation: Int = 0,
        var bestFitness: Float = 0f,
        var acceptedCount: Int = 0,
        var rollbackCount: Int = 0
    ) {
        fun copyOf() = copy()
    }

    private val prefs = context.getSharedPreferences("saravi_optical_genome_v1", Context.MODE_PRIVATE)
    private val genomes = mutableMapOf<LightBand, OpticalGenome>()

    @Volatile
    var activeBand: LightBand = LightBand.INDOOR
        private set

    @Volatile
    var lastFitness: Float = 0f
        private set

    val activeGenome: OpticalGenome
        get() = synchronized(this) { (genomes[activeBand] ?: OpticalGenome()).copyOf() }

    private var prevMeanLuma = -1f
    private var trialActive = false
    private var trialGeneIndex = 0
    private var trialDirection = 1f
    private var trialBackup: OpticalGenome? = null
    private var trialAccumFitness = 0f
    private var trialSamples = 0
    private var geneCursor = 0

    init {
        for (band in LightBand.entries) {
            genomes[band] = loadGenome(band)
        }
    }

    fun observeFrameAndEvolve(sampleBmp: Bitmap, lowLightGain: Float, frameMs: Double) {
        val w = sampleBmp.width
        val h = sampleBmp.height
        if (w < 16 || h < 12) return

        val band = when {
            lowLightGain >= 0.48f -> LightBand.DARK
            lowLightGain >= 0.16f -> LightBand.INDOOR
            else -> LightBand.DAYLIGHT
        }

        val pixels = IntArray(w * h)
        sampleBmp.getPixels(pixels, 0, w, 0, 0, w, h)

        val (fitness, meanLuma) = computeOpticalFitness(pixels, w, h, frameMs)
        lastFitness = fitness

        synchronized(this) {
            if (band != activeBand) {
                if (trialActive && trialBackup != null) {
                    genomes[activeBand] = trialBackup!!
                }
                trialActive = false
                trialBackup = null
                trialSamples = 0
                trialAccumFitness = 0f
                activeBand = band
                prevMeanLuma = meanLuma
                return
            }

            val sceneStable = prevMeanLuma < 0f || abs(meanLuma - prevMeanLuma) < 7.0f
            prevMeanLuma = meanLuma
            val current = genomes.getOrPut(band) { OpticalGenome() }

            if (!sceneStable) {
                if (trialActive && trialBackup != null) {
                    genomes[band] = trialBackup!!
                    trialActive = false
                    trialBackup = null
                    trialSamples = 0
                    trialAccumFitness = 0f
                }
                return
            }

            if (current.bestFitness <= 0.1f) {
                current.bestFitness = fitness
                saveGenome(band, current)
                return
            }

            if (!trialActive) {
                trialBackup = current.copyOf()
                trialGeneIndex = geneCursor % 5
                geneCursor++
                mutateGene(current, trialGeneIndex, trialDirection)
                trialAccumFitness = 0f
                trialSamples = 0
                trialActive = true
            } else {
                trialAccumFitness += fitness
                trialSamples++
                if (trialSamples >= 6) {
                    val avgTrial = trialAccumFitness / trialSamples.toFloat()
                    val backup = trialBackup ?: current.copyOf()
                    if (avgTrial > backup.bestFitness + 0.30f && frameMs <= 34.0) {
                        current.bestFitness = avgTrial
                        current.generation++
                        current.acceptedCount++
                        saveGenome(band, current)
                    } else {
                        backup.rollbackCount++
                        // Track slow ambient drift gracefully without losing stability
                        if (avgTrial < backup.bestFitness - 8.0f) {
                            backup.bestFitness = backup.bestFitness * 0.85f + avgTrial * 0.15f
                        }
                        genomes[band] = backup
                        trialDirection = -trialDirection
                        saveGenome(band, backup)
                    }
                    trialActive = false
                    trialBackup = null
                    trialSamples = 0
                    trialAccumFitness = 0f
                }
            }
        }
    }

    private fun computeOpticalFitness(pixels: IntArray, w: Int, h: Int, frameMs: Double): Pair<Float, Float> {
        val hist = IntArray(32)
        var sumL = 0.0
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var lapSum = 0.0
        var lapSumSq = 0.0
        var flatDiffSum = 0.0
        var flatCount = 0
        var edgeCount = 0

        val lum = FloatArray(w * h)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val y = 0.299f * r + 0.587f * g + 0.114f * b
            lum[i] = y
            sumL += y
            sumR += r
            sumG += g
            sumB += b
            hist[(y.toInt() shr 3).coerceIn(0, 31)]++
        }

        val total = pixels.size.toDouble().coerceAtLeast(1.0)
        val meanL = (sumL / total).toFloat()

        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val c = lum[row + x]
                val nU = lum[row - w + x]
                val nD = lum[row + w + x]
                val nL = lum[row + x - 1]
                val nR = lum[row + x + 1]
                val lap = 4f * c - nU - nD - nL - nR
                lapSum += lap
                lapSumSq += lap * lap
                edgeCount++
                val gx = abs(nR - nL)
                val gy = abs(nD - nU)
                if (gx + gy < 14f) {
                    flatDiffSum += abs(lap)
                    flatCount++
                }
            }
        }

        // Axis 1: MTF sharpness (cap at sweet spot to penalize halo over-sharpening)
        val lapVar = if (edgeCount > 0) {
            val m = lapSum / edgeCount
            max(0.0, lapSumSq / edgeCount - m * m)
        } else 0.0
        val clarityScore = (min(lapVar, 900.0) / 900.0 * 30.0) - max(0.0, lapVar - 1600.0) / 400.0

        // Axis 2: Flat-region SNR (lower noise in smooth walls/skin => higher score)
        val noiseEst = if (flatCount > 0) flatDiffSum / flatCount else 6.0
        val snrScore = (1.0 - min(noiseEst, 18.0) / 18.0) * 22.0

        // Axis 3: Histogram dynamic range entropy minus highlight/shadow clipping penalty
        var entropy = 0.0
        for (bin in hist) {
            if (bin > 0) {
                val p = bin / total
                entropy -= p * ln(p)
            }
        }
        val clipFrac = (hist[0] + hist[31]) / total
        val drScore = (min(entropy / 3.3, 1.0) * 22.0) - (clipFrac * 18.0)

        // Axis 4: Gray-world color neutrality
        val mR = sumR / total
        val mG = sumG / total
        val mB = sumB / total
        val avg = max(1.0, (mR + mG + mB) / 3.0)
        val castErr = (abs(mR - avg) + abs(mG - avg) + abs(mB - avg)) / avg
        val wbScore = (1.0 - min(castErr, 0.45) / 0.45) * 14.0

        // Axis 5: Latency compliance (target <= 30ms)
        val latScore = if (frameMs <= 28.0) 12.0 else max(0.0, 12.0 - (frameMs - 28.0) * 0.4)

        val fitness = (clarityScore + snrScore + drScore + wbScore + latScore).coerceIn(0.0, 100.0).toFloat()
        return fitness to meanL
    }

    private fun mutateGene(g: OpticalGenome, index: Int, dir: Float) {
        when (index) {
            0 -> g.denoiseBias = (g.denoiseBias + 0.03f * dir).coerceIn(-0.18f, 0.18f)
            1 -> g.sharpBoost = (g.sharpBoost + 0.05f * dir).coerceIn(0.25f, 0.85f)
            2 -> g.claheBoost = (g.claheBoost + 0.04f * dir).coerceIn(0.12f, 0.55f)
            3 -> g.lowLightBias = (g.lowLightBias + 0.025f * dir).coerceIn(-0.10f, 0.18f)
            4 -> g.toneContrastBias = (g.toneContrastBias + 0.02f * dir).coerceIn(-0.12f, 0.12f)
        }
    }

    private fun loadGenome(band: LightBand): OpticalGenome {
        val p = "${band.name}_"
        return OpticalGenome(
            denoiseBias = prefs.getFloat("${p}nr", 0f),
            sharpBoost = prefs.getFloat("${p}sh", 0.36f),
            claheBoost = prefs.getFloat("${p}cl", 0.30f),
            lowLightBias = prefs.getFloat("${p}ll", 0f),
            toneContrastBias = prefs.getFloat("${p}tc", 0f),
            generation = prefs.getInt("${p}gen", 0),
            bestFitness = prefs.getFloat("${p}fit", 0f),
            acceptedCount = prefs.getInt("${p}acc", 0),
            rollbackCount = prefs.getInt("${p}rb", 0)
        )
    }

    private fun saveGenome(band: LightBand, g: OpticalGenome) {
        val p = "${band.name}_"
        prefs.edit()
            .putFloat("${p}nr", g.denoiseBias)
            .putFloat("${p}sh", g.sharpBoost)
            .putFloat("${p}cl", g.claheBoost)
            .putFloat("${p}ll", g.lowLightBias)
            .putFloat("${p}tc", g.toneContrastBias)
            .putInt("${p}gen", g.generation)
            .putFloat("${p}fit", g.bestFitness)
            .putInt("${p}acc", g.acceptedCount)
            .putInt("${p}rb", g.rollbackCount)
            .apply()
    }

    fun statusSummary(): String = synchronized(this) {
        val g = genomes[activeBand] ?: OpticalGenome()
        "Band=${activeBand.name} Gen=${g.generation} Fit=${String.format("%.1f", lastFitness)}/${String.format("%.1f", g.bestFitness)} " +
            "(+${g.acceptedCount}/-${g.rollbackCount}) NR=${String.format("%+.2f", g.denoiseBias)} SH=${String.format("%.2f", g.sharpBoost)}"
    }
}
