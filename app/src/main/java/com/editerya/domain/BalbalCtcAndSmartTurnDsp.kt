package com.editerya.domain

import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Pure-JVM greedy CTC decoder for `erayyapagci/balbal-v2-manas` (`onnx/model-plain.onnx`)
 * returning cased, punctuated Turkish/English text AND exact 40 ms grid timestamps.
 */
object BalbalCtcDecoder {

    /** Balbal FastConformer 4× subsampling over 10 ms mel hop = 40 ms per CTC output frame. */
    const val FRAME_MS = 40L
    /** Balbal's convolutional subsampler requires at least 4000 samples (0.25 s @ 16 kHz). */
    const val MIN_SAMPLES = 4_000

    data class DecodedResult(
        val text: String,
        val firstFrame: Int,
        val lastFrame: Int
    ) {
        val startOffsetMs: Long get() = if (firstFrame >= 0) firstFrame * FRAME_MS else 0L
        val endOffsetMs: Long get() = if (lastFrame >= 0) (lastFrame + 1) * FRAME_MS else 0L
    }

    /**
     * Parses `tokenizer/vocab.txt` (2,048 SentencePiece pieces; line index = token ID).
     * Tokens starting with `##` are subword continuations or byte-fallback pieces (`##<0xHH>`);
     * tokens without `##` begin a new word.
     */
    fun parseVocabLines(rawVocabText: String): List<String> =
        rawVocabText
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .split('\n')
            .let { lines -> if (lines.isNotEmpty() && lines.last().isEmpty()) lines.dropLast(1) else lines }

    /**
     * Greedy CTC decode over `[numFrames, vocabPlusBlank]` log-probabilities (blank = last index).
     */
    fun decodeLogProbs(
        logProbs: Array<FloatArray>,
        vocab: List<String>
    ): DecodedResult {
        if (logProbs.isEmpty() || vocab.isEmpty()) return DecodedResult("", -1, -1)
        val blankId = vocab.size
        var prevId = -1
        var firstFrame = -1
        var lastFrame = -1

        val out = StringBuilder(128)
        val pendingBytes = ByteArrayOutputStream(16)

        fun flushPendingBytes() {
            if (pendingBytes.size() > 0) {
                out.append(String(pendingBytes.toByteArray(), Charsets.UTF_8))
                pendingBytes.reset()
            }
        }

        for (frameIdx in logProbs.indices) {
            val row = logProbs[frameIdx]
            if (row.isEmpty()) continue
            var bestId = 0
            var bestVal = row[0]
            val limit = min(row.size, blankId + 1)
            for (c in 1 until limit) {
                val v = row[c]
                if (v > bestVal) {
                    bestVal = v
                    bestId = c
                }
            }

            if (bestId == prevId) {
                if (bestId != blankId && bestId > 0) {
                    lastFrame = frameIdx
                }
                continue
            }
            prevId = bestId

            if (bestId == blankId || bestId <= 0 || bestId >= vocab.size) continue
            if (firstFrame < 0) firstFrame = frameIdx
            lastFrame = frameIdx

            val piece = vocab[bestId]
            if (piece.isEmpty() || piece == "##<unk>" || piece == "<unk>") continue

            // Byte-fallback token: `##<0xHH>`
            if (piece.length == 8 && piece.startsWith("##<0x") && piece.endsWith(">")) {
                val hex = piece.substring(5, 7)
                val byteVal = hex.toIntOrNull(16)
                if (byteVal != null) {
                    pendingBytes.write(byteVal)
                    continue
                }
            }

            flushPendingBytes()
            if (piece.startsWith("##")) {
                out.append(piece.substring(2))
            } else {
                if (out.isNotEmpty() && out[out.length - 1] != ' ') {
                    out.append(' ')
                }
                out.append(piece)
            }
        }
        flushPendingBytes()

        val text = out.toString().trim()
        return DecodedResult(text = text, firstFrame = firstFrame, lastFrame = lastFrame)
    }
}

/**
 * Pure-JVM Whisper-compatible 80-bin log-Mel spectrogram extractor for Pipecat **Smart-Turn v3.2**
 * (`smart-turn-v3.2-cpu.onnx`, input `"input_features"` of shape `[1, 80, 800]`, output sigmoid
 * end-of-turn completion probability in `[0..1]`).
 *
 * Matches Hugging Face `WhisperFeatureExtractor(chunk_length=8)`:
 * - 16 kHz mono, 8 s = 128,000 samples (keeps last 8 s or left-pads with zeros)
 * - Periodic Hann window `N = 400`, hop `160` -> `800` frames (`center = true` reflect padding)
 * - 80-bin Slaney Mel filterbank (`0..8000 Hz`) over `201` FFT power bins
 * - Whisper log10 dynamic range clamp (`max - 8.0`) + `(x + 4.0) / 4.0` normalization
 */
object SmartTurnMelExtractor {

    const val SAMPLE_RATE = 16_000
    const val CHUNK_SECONDS = 8
    const val MAX_SAMPLES = SAMPLE_RATE * CHUNK_SECONDS // 128,000
    const val N_FFT = 400
    const val HOP_LENGTH = 160
    const val N_MELS = 80
    const val N_FRAMES = MAX_SAMPLES / HOP_LENGTH // 800
    private const val N_FREQ_BINS = N_FFT / 2 + 1 // 201
    private const val FFT_PAD = 512 // Power-of-2 radix-2 FFT with exact Mel frequency mapping

    private val hannWindow: FloatArray by lazy {
        FloatArray(N_FFT) { n ->
            (0.5 * (1.0 - cos(2.0 * PI * n / N_FFT))).toFloat()
        }
    }

    private val melFilters: Array<FloatArray> by lazy {
        buildSlaneyMelFilterbank(
            sampleRate = SAMPLE_RATE,
            nFft = FFT_PAD,
            nMels = N_MELS
        )
    }

    /**
     * Extracts flat `[80 * 800]` row-major `FloatArray` representing `[1, 80, 800]` input features
     * for `smart-turn-v3.2-cpu.onnx`.
     */
    fun extractFeatures(audioSamples: FloatArray): FloatArray {
        // 1. Right-align to 8 seconds (keep last 8 s or left-pad with zeros, matching audio_utils.py)
        val padded = FloatArray(MAX_SAMPLES)
        if (audioSamples.size >= MAX_SAMPLES) {
            System.arraycopy(audioSamples, audioSamples.size - MAX_SAMPLES, padded, 0, MAX_SAMPLES)
        } else if (audioSamples.isNotEmpty()) {
            val offset = MAX_SAMPLES - audioSamples.size
            System.arraycopy(audioSamples, 0, padded, offset, audioSamples.size)
        }

        // Normalize waveform zero-mean unit-variance gently only if non-silent (Whisper do_normalize=True)
        var sum = 0.0
        for (v in padded) sum += v
        val mean = sum / MAX_SAMPLES
        var varSum = 0.0
        for (v in padded) {
            val d = v - mean
            varSum += d * d
        }
        val std = kotlin.math.sqrt(varSum / MAX_SAMPLES + 1e-7)
        if (std > 1e-4) {
            val invStd = (1.0 / std).toFloat()
            val meanF = mean.toFloat()
            for (i in padded.indices) {
                padded[i] = ((padded[i] - meanF) * invStd).coerceIn(-10f, 10f)
            }
        }

        val re = FloatArray(FFT_PAD)
        val im = FloatArray(FFT_PAD)
        val magSq = FloatArray(FFT_PAD / 2 + 1)
        val melSpec = FloatArray(N_MELS * N_FRAMES)
        val win = hannWindow
        val filters = melFilters
        val halfWin = N_FFT / 2
        var globalMaxLog = Float.NEGATIVE_INFINITY

        for (frame in 0 until N_FRAMES) {
            val center = frame * HOP_LENGTH
            re.fill(0f)
            im.fill(0f)
            for (n in 0 until N_FFT) {
                val srcIdx = center - halfWin + n
                val sample = when {
                    srcIdx < 0 -> padded[(-srcIdx).coerceAtMost(MAX_SAMPLES - 1)]
                    srcIdx >= MAX_SAMPLES -> padded[(2 * MAX_SAMPLES - 2 - srcIdx).coerceIn(0, MAX_SAMPLES - 1)]
                    else -> padded[srcIdx]
                }
                re[n] = sample * win[n]
            }

            fftRadix2(re, im)

            val nBins = FFT_PAD / 2 + 1
            for (k in 0 until nBins) {
                magSq[k] = re[k] * re[k] + im[k] * im[k]
            }

            for (m in 0 until N_MELS) {
                val fRow = filters[m]
                var energy = 0f
                for (k in 0 until nBins) {
                    val w = fRow[k]
                    if (w > 0f) energy += w * magSq[k]
                }
                val logVal = log10(max(energy, 1e-10f))
                if (logVal > globalMaxLog) globalMaxLog = logVal
                melSpec[m * N_FRAMES + frame] = logVal
            }
        }

        val minLog = globalMaxLog - 8.0f
        for (i in melSpec.indices) {
            val clamped = max(melSpec[i], minLog)
            melSpec[i] = (clamped + 4.0f) / 4.0f
        }
        return melSpec
    }

    private fun fftRadix2(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val ang = -2.0 * PI / len
            val wLenRe = cos(ang).toFloat()
            val wLenIm = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var wRe = 1f
                var wIm = 0f
                for (k in 0 until half) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + half] * wRe - im[i + k + half] * wIm
                    val vIm = re[i + k + half] * wIm + im[i + k + half] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + half] = uRe - vRe
                    im[i + k + half] = uIm - vIm
                    val nextWRe = wRe * wLenRe - wIm * wLenIm
                    val nextWIm = wRe * wLenIm + wIm * wLenRe
                    wRe = nextWRe
                    wIm = nextWIm
                }
                i += len
            }
            len = len shl 1
        }
    }

    private fun hzToSlaneyMel(hz: Double): Double {
        val fSp = 200.0 / 3.0
        val minLogHz = 1000.0
        val minLogMel = minLogHz / fSp
        val logStep = ln(6.4) / 27.0
        return if (hz < minLogHz) hz / fSp else minLogMel + ln(hz / minLogHz) / logStep
    }

    private fun slaneyMelToHz(mel: Double): Double {
        val fSp = 200.0 / 3.0
        val minLogHz = 1000.0
        val minLogMel = minLogHz / fSp
        val logStep = ln(6.4) / 27.0
        return if (mel < minLogMel) mel * fSp else minLogHz * kotlin.math.exp(logStep * (mel - minLogMel))
    }

    private fun buildSlaneyMelFilterbank(
        sampleRate: Int,
        nFft: Int,
        nMels: Int
    ): Array<FloatArray> {
        val nBins = nFft / 2 + 1
        val minMel = hzToSlaneyMel(0.0)
        val maxMel = hzToSlaneyMel(sampleRate / 2.0)
        val melPoints = DoubleArray(nMels + 2) { i ->
            minMel + (maxMel - minMel) * i / (nMels + 1)
        }
        val hzPoints = DoubleArray(nMels + 2) { i -> slaneyMelToHz(melPoints[i]) }
        val binFreqs = DoubleArray(nBins) { k -> (k.toDouble() * sampleRate) / nFft.toDouble() }

        return Array(nMels) { m ->
            val left = hzPoints[m]
            val center = hzPoints[m + 1]
            val right = hzPoints[m + 2]
            val enorm = 2.0 / (right - left).coerceAtLeast(1e-6)
            FloatArray(nBins) { k ->
                val f = binFreqs[k]
                val w = when {
                    f < left || f > right -> 0.0
                    f <= center -> (f - left) / (center - left).coerceAtLeast(1e-6)
                    else -> (right - f) / (right - center).coerceAtLeast(1e-6)
                }
                (w * enorm).toFloat()
            }
        }
    }
}
