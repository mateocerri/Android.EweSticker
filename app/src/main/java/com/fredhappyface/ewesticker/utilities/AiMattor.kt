package com.fredhappyface.ewesticker.utilities

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.elvishew.xlog.XLog
import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.net.URL
import java.nio.FloatBuffer
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * BiRefNet-Lite salient-object masker (preprocess-stage keyOut upgrade).
 * Model: emoro24/birefnet-lite-onnx v1, 384x384 float32 (~180 MB, MIT).
 * Validated locally: bg prob 0.019 / subject 0.996 on the fire sticker,
 * ~1.6 s desktop CPU. On-device: statics get a direct mask; animated
 * clips mask frame 0 once and reuse it (per-frame inference is too
 * slow for 30-65 frames). Flood-fill stays the default; this only runs
 * when keyOutAi is on and the model file is present.
 */
object AiMattor {
	const val MODEL_SIZE = 384
	private const val MODEL_NAME = "birefnet-lite-384.onnx"
	private const val MODEL_URL =
		"https://github.com/emoro24/birefnet-lite-onnx/releases/download/v1/birefnet-lite-384.onnx"
	private const val MODEL_BYTES = 188675201L
	private const val MODEL_SHA256 =
		"ce5dd7c713f4573b0a7a6ea7abb8aca6728eb585b5fe0f38a6f3ae0eee44f2ba"
	private const val INPUT_NAME = "image"

	private var appContext: Context? = null
	private var session: OrtSession? = null
	private val lock = Any()
	private var loggedFail = false

	fun init(context: Context) {
		appContext = context.applicationContext
	}

	fun modelFile(): File? {
		val ctx = appContext ?: return null
		return File(File(ctx.filesDir, "aimodel"), MODEL_NAME)
	}

	fun isReady(): Boolean {
		val f = modelFile() ?: return false
		return f.length() == MODEL_BYTES
	}

	private fun failLog(msg: String, e: Exception? = null) {
		if (!loggedFail) {
			loggedFail = true
			XLog.w("AiMattor: $msg", e)
		}
	}

	/** Download + SHA-256 verify the model on first enable. Runs on IO. */
	suspend fun ensureModel(onProgress: (Int) -> Unit = {}): Boolean = withContext(Dispatchers.IO) {
		if (isReady()) return@withContext true
		try {
			val out = modelFile() ?: return@withContext false
			out.parentFile?.mkdirs()
			val tmp = File(out.parentFile, "$MODEL_NAME.tmp")
			val conn = URL(MODEL_URL).openConnection()
			conn.connectTimeout = 30000
			conn.readTimeout = 60000
			val total = conn.contentLengthLong.takeIf { it > 0 } ?: MODEL_BYTES
			conn.getInputStream().use { inp ->
				tmp.outputStream().use { o ->
					val buf = ByteArray(1 shl 20)
					var done = 0L
					var last = -1
					while (true) {
						val n = inp.read(buf)
						if (n < 0) break
						o.write(buf, 0, n)
						done += n
						val p = ((done * 100) / total).toInt().coerceIn(0, 100)
						if (p != last) {
							last = p
							onProgress(p)
						}
					}
				}
			}
			val md = MessageDigest.getInstance("SHA-256")
			tmp.inputStream().use { inp ->
				val buf = ByteArray(1 shl 20)
				while (true) {
					val n = inp.read(buf)
					if (n < 0) break
					md.update(buf, 0, n)
				}
			}
			val hex = md.digest().joinToString("") { "%02x".format(it) }
			if (!hex.equals(MODEL_SHA256, ignoreCase = true)) {
				tmp.delete()
				failLog("model SHA mismatch ($hex)")
				return@withContext false
			}
			tmp.renameTo(out)
			synchronized(lock) {
				session?.close()
				session = null
			}
			XLog.i("AiMattor: model ready (${out.length()} bytes)")
			true
		} catch (e: Exception) {
			failLog("download failed", e)
			false
		}
	}

	/**
	 * Foreground probability map (384x384, row-major) for [src],
	 * or null when the model is missing/broken.
	 */
	fun mask(src: Bitmap): FloatArray? {
		val f = modelFile()
		if (f == null || !isReady()) return null
		return try {
			synchronized(lock) {
				var s = session
				if (s == null) {
					val env = OrtEnvironment.getEnvironment()
					val opts = OrtSession.SessionOptions()
					opts.setIntraOpNumThreads(
						Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
					)
					s = env.createSession(f.absolutePath, opts)
					session = s
					XLog.i("AiMattor: session created")
				}
				val t0 = android.os.SystemClock.elapsedRealtime()
				val scaled = Bitmap.createScaledBitmap(src, MODEL_SIZE, MODEL_SIZE, true)
				val px = IntArray(MODEL_SIZE * MODEL_SIZE)
				scaled.getPixels(px, 0, MODEL_SIZE, 0, 0, MODEL_SIZE, MODEL_SIZE)
				if (scaled !== src) scaled.recycle()
				val n = MODEL_SIZE * MODEL_SIZE
				val data = FloatArray(3 * n)
				for (i in px.indices) {
					val c = px[i]
					data[i] = ((((c shr 16) and 0xFF) / 255f) - 0.485f) / 0.229f
					data[n + i] = ((((c shr 8) and 0xFF) / 255f) - 0.456f) / 0.224f
					data[2 * n + i] = (((c and 0xFF) / 255f) - 0.406f) / 0.225f
				}
				val tensor = OnnxTensor.createTensor(
					OrtEnvironment.getEnvironment(),
					FloatBuffer.wrap(data),
					longArrayOf(1, 3, MODEL_SIZE.toLong(), MODEL_SIZE.toLong()),
				)
				tensor.use {
					val res = s!!.run(mapOf(INPUT_NAME to it))
					res.use {
						val t = res[0] as OnnxTensor
						val probs = FloatArray(n)
						t.floatBuffer.get(probs)
						XLog.i("AiMattor: inference ${android.os.SystemClock.elapsedRealtime() - t0}ms")
						probs
					}
				}
			}
		} catch (e: Exception) {
			failLog("inference failed", e)
			null
		}
	}

	/**
	 * Multiply [frame] alpha by the bilinearly upsampled 384 mask.
	 * Mutates and returns [frame].
	 */
	/** Background seed color from a frame-0 mask: mean RGB of the
	 * pixels the model calls background (prob < 0.15). Null when the
	 * mask shows almost no background (unreliable mask: caller falls
	 * back to corner sampling). The seed feeds per-frame flood-fill,
	 * which follows moving subjects; the mask itself is NEVER pasted
	 * onto other frames (that froze the frame-0 cutout onto motion). */
	fun seedFromMask(src: Bitmap, mask: FloatArray): Int? {
		val w = src.width
		val h = src.height
		val px = IntArray(w * h)
		src.getPixels(px, 0, w, 0, 0, w, h)
		var r = 0L
		var g = 0L
		var b = 0L
		var n = 0L
		for (y in 0 until MODEL_SIZE) {
			val by = (y * h / MODEL_SIZE).coerceIn(0, h - 1)
			for (x in 0 until MODEL_SIZE) {
				if (mask[y * MODEL_SIZE + x] < 0.15f) {
					val bx = (x * w / MODEL_SIZE).coerceIn(0, w - 1)
					val p = px[by * w + bx]
					r += (p shr 16) and 0xFF
					g += (p shr 8) and 0xFF
					b += p and 0xFF
					n++
				}
			}
		}
		if (n * 100 < MODEL_SIZE * MODEL_SIZE) return null
		return -0x1000000 or ((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (b / n).toInt()
	}

	fun applyMask(frame: Bitmap, mask: FloatArray): Bitmap {
		val w = frame.width
		val h = frame.height
		val px = IntArray(w * h)
		frame.getPixels(px, 0, w, 0, 0, w, h)
		for (y in 0 until h) {
			val gy = (y + 0.5f) * MODEL_SIZE / h - 0.5f
			val y0 = gy.toInt().coerceIn(0, MODEL_SIZE - 1)
			val y1 = (y0 + 1).coerceIn(0, MODEL_SIZE - 1)
			val fy = (gy - y0).coerceIn(0f, 1f)
			for (x in 0 until w) {
				val gx = (x + 0.5f) * MODEL_SIZE / w - 0.5f
				val x0 = gx.toInt().coerceIn(0, MODEL_SIZE - 1)
				val x1 = (x0 + 1).coerceIn(0, MODEL_SIZE - 1)
				val fx = (gx - x0).coerceIn(0f, 1f)
				val p = mask[y0 * MODEL_SIZE + x0] * (1 - fx) * (1 - fy) +
					mask[y0 * MODEL_SIZE + x1] * fx * (1 - fy) +
					mask[y1 * MODEL_SIZE + x0] * (1 - fx) * fy +
					mask[y1 * MODEL_SIZE + x1] * fx * fy
				val i = y * w + x
				val c = px[i]
				val a = (((c ushr 24) and 0xFF) * p + 0.5f).toInt().coerceIn(0, 255)
				px[i] = (a shl 24) or (c and 0x00FFFFFF)
			}
		}
		frame.setPixels(px, 0, w, 0, 0, w, h)
		return frame
	}
}
