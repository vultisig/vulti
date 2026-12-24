// Scan card's and Scan ID's text reader: PaddleOCR's PP-OCRv3 English models
// (assets/ocr, converted to ONNX Runtime's format from android/ocr) run on the
// device by our own minimal ONNX Runtime build (scripts/build-onnxruntime.sh). DB text detection finds the
// words, CTC recognition reads each one, and the words are put back into lines
// top to bottom, left to right. Nothing leaves the device, the photo stays in
// memory and nothing read is logged.
package com.vulti.app

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

object PaddleOcr {
    /** The longest side the photo is read at (the crops for recognition come from it). */
    private const val PHOTO_SIDE = 3200
    /** The longest side text is looked for at, each side a multiple of 32. */
    private const val DET_SIDE = 960
    private const val REC_HEIGHT = 48
    private const val REC_MAX_WIDTH = 1600
    private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
    private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)

    private class Models(val env: OrtEnvironment, val det: OrtSession, val rec: OrtSession, val chars: List<String>)

    @Volatile private var models: Models? = null

    /** The two sessions, made once from the app's assets and kept for the app's life. */
    private fun models(context: Context): Models = models ?: synchronized(this) {
        models ?: run {
            val assets = context.applicationContext.assets
            val env = OrtEnvironment.getEnvironment()
            // No usage events to Microsoft: our build has no telemetry; this says so again.
            runCatching { env.setTelemetry(false) }
            fun session(name: String) = OrtSession.SessionOptions().use { o ->
                env.createSession(assets.open("ocr/$name").use { it.readBytes() }, o)
            }
            val dict = assets.open("ocr/en_dict.txt").bufferedReader().use { it.readLines() }
            Models(env, session("det.ort"), session("rec.ort"), listOf("blank") + dict + " ")
        }.also { models = it }
    }

    /** The lines of text in a JPEG photo, turned upright by [rotation] degrees. */
    fun lines(context: Context, jpeg: ByteArray, rotation: Int): List<String> = try {
        val photo = CardOcr.upright(CardOcr.decode(jpeg, PHOTO_SIDE) ?: return emptyList(), rotation)
        val m = models(context)
        val w = photo.width; val h = photo.height
        val boxes = detect(m, photo)
        val words = boxes.mapNotNull { b ->
            val x1 = max(0f, b.x1).toInt(); val y1 = max(0f, b.y1).toInt()
            val x2 = min(w.toFloat(), b.x2).toInt(); val y2 = min(h.toFloat(), b.y2).toInt()
            if (x2 - x1 < 4 || y2 - y1 < 4) return@mapNotNull null
            val (text, conf) = recognise(m, Bitmap.createBitmap(photo, x1, y1, x2 - x1, y2 - y1))
            if (text.isBlank() || conf <= 0.5f) null else Word(x1.toFloat(), y1.toFloat(), y2.toFloat(), text)
        }
        groupLines(words)
    } catch (e: Exception) {
        emptyList()
    } catch (e: OutOfMemoryError) {
        emptyList()
    }

    /** The word boxes, in photo pixels. */
    private fun detect(m: Models, photo: Bitmap): List<Box> {
        val w = photo.width; val h = photo.height
        val s = DET_SIDE.toFloat() / max(w, h)
        val nw = max(32, (w * s).toInt() / 32 * 32); val nh = max(32, (h * s).toInt() / 32 * 32)
        val x = chw(pixels(scaled(photo, nw, nh)), nw, nh)
        val plane = nw * nh
        for (c in 0 until 3) for (i in 0 until plane) {
            val k = c * plane + i
            x[k] = (x[k] / 255f - MEAN[c]) / STD[c]
        }
        val prob = run(m, m.det, x, longArrayOf(1, 3, nh.toLong(), nw.toLong())).first
        val sx = w.toFloat() / nw; val sy = h.toFloat() / nh
        return textBoxes(prob, nw, nh).map { Box(it.x1 * sx, it.y1 * sy, it.x2 * sx, it.y2 * sy) }
    }

    /** The text in one word's crop and its mean confidence. */
    private fun recognise(m: Models, crop: Bitmap): Pair<String, Float> {
        val rw = (crop.width * REC_HEIGHT / crop.height).coerceIn(1, REC_MAX_WIDTH)
        val x = chw(pixels(scaled(crop, rw, REC_HEIGHT)), rw, REC_HEIGHT)
        for (i in x.indices) x[i] = (x[i] / 255f - 0.5f) / 0.5f
        val (out, shape) = run(m, m.rec, x, longArrayOf(1, 3, REC_HEIGHT.toLong(), rw.toLong()))
        return ctcDecode(out, shape[1].toInt(), shape[2].toInt(), m.chars)
    }

    /**
     * [b] resized to [nw] x [nh] by bilinear steps of at most half, so
     * shrinking a lot averages pixels rather than skipping them.
     */
    private fun scaled(b: Bitmap, nw: Int, nh: Int): Bitmap {
        var cur = b
        while (cur.width > nw * 2 || cur.height > nh * 2)
            cur = Bitmap.createScaledBitmap(cur, max(nw, cur.width / 2), max(nh, cur.height / 2), true)
        return if (cur.width == nw && cur.height == nh) cur else Bitmap.createScaledBitmap(cur, nw, nh, true)
    }

    private fun pixels(b: Bitmap): IntArray = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    private fun run(m: Models, session: OrtSession, input: FloatArray, shape: LongArray): Pair<FloatArray, LongArray> =
        OnnxTensor.createTensor(m.env, FloatBuffer.wrap(input), shape).use { t ->
            session.run(mapOf(session.inputNames.first() to t)).use { r ->
                val out = r[0] as OnnxTensor
                val fb = out.floatBuffer
                FloatArray(fb.remaining()).also { fb.get(it) } to out.info.shape
            }
        }

    // Pure parts (no Android types), covered by PaddleOcrTest.

    internal data class Box(val x1: Float, val y1: Float, val x2: Float, val y2: Float)

    internal data class Word(val x1: Float, val y1: Float, val y2: Float, val text: String)

    /**
     * DB post-processing: the probability map [prob] (w x h) is thresholded at
     * [threshold]; each 4-connected region of at least [minPixels] pixels whose
     * mean probability is at least [minScore] becomes its bounding box,
     * grown on every side by [unclip] times its height (DB's shrunk text
     * regions are widened back out). In map pixels.
     */
    internal fun textBoxes(
        prob: FloatArray, w: Int, h: Int,
        threshold: Float = 0.3f, minPixels: Int = 10, minScore: Float = 0.5f, unclip: Float = 0.6f,
    ): List<Box> {
        val seen = BooleanArray(w * h)
        val stack = IntArray(w * h)
        val boxes = ArrayList<Box>()
        for (seed in 0 until w * h) {
            if (seen[seed] || prob[seed] <= threshold) continue
            var top = 0
            stack[top++] = seed; seen[seed] = true
            var n = 0; var sum = 0.0
            var x1 = w; var y1 = h; var x2 = -1; var y2 = -1
            while (top > 0) {
                val i = stack[--top]
                val x = i % w; val y = i / w
                n++; sum += prob[i]
                if (x < x1) x1 = x; if (x > x2) x2 = x
                if (y < y1) y1 = y; if (y > y2) y2 = y
                fun visit(j: Int) {
                    if (!seen[j] && prob[j] > threshold) { seen[j] = true; stack[top++] = j }
                }
                if (x > 0) visit(i - 1)
                if (x < w - 1) visit(i + 1)
                if (y > 0) visit(i - w)
                if (y < h - 1) visit(i + w)
            }
            if (n < minPixels || sum / n < minScore) continue
            val e = (y2 - y1 + 1) * unclip
            boxes += Box(x1 - e, y1 - e, x2 + e, y2 + e)
        }
        return boxes
    }

    /**
     * CTC greedy decoding of [steps] x [classes] probabilities: the best class
     * at each step, repeats merged and blanks (class 0) dropped. The text and
     * the mean probability of the characters kept (0 for none).
     */
    internal fun ctcDecode(probs: FloatArray, steps: Int, classes: Int, chars: List<String>): Pair<String, Float> {
        val text = StringBuilder()
        var conf = 0.0; var kept = 0; var prev = 0
        for (t in 0 until steps) {
            var best = 0; var p = probs[t * classes]
            for (c in 1 until classes) if (probs[t * classes + c] > p) { best = c; p = probs[t * classes + c] }
            if (best != prev && best != 0) {
                text.append(chars.getOrElse(best) { "" }); conf += p; kept++
            }
            prev = best
        }
        return text.toString() to if (kept == 0) 0f else (conf / kept).toFloat()
    }

    /**
     * Words into lines: top to bottom by vertical centre, a word joining the
     * line above when its centre is within 0.4 of its height of that line's
     * first centre; each line's words left to right, joined by a space.
     */
    internal fun groupLines(words: List<Word>): List<String> {
        val lines = ArrayList<Pair<Float, MutableList<Word>>>()
        for (word in words.sortedBy { (it.y1 + it.y2) / 2 }) {
            val cy = (word.y1 + word.y2) / 2
            val last = lines.lastOrNull()
            if (last != null && abs(last.first - cy) < (word.y2 - word.y1) * 0.4f) last.second += word
            else lines += cy to mutableListOf(word)
        }
        return lines.map { (_, ws) -> ws.sortedBy { it.x1 }.joinToString(" ") { it.text } }
    }

    /** ARGB pixels (w x h) as RGB planes (CHW) of 0-255 floats. */
    internal fun chw(px: IntArray, w: Int, h: Int): FloatArray {
        val plane = w * h
        val out = FloatArray(3 * plane)
        for (i in 0 until plane) {
            val p = px[i]
            out[i] = ((p shr 16) and 0xFF).toFloat()
            out[plane + i] = ((p shr 8) and 0xFF).toFloat()
            out[2 * plane + i] = (p and 0xFF).toFloat()
        }
        return out
    }
}
