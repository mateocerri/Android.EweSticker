package com.fredhappyface.ewesticker.utilities

import android.graphics.Bitmap
import com.elvishew.xlog.XLog
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Minimal GIF89a encoder: median-cut 256-color global palette, LZW
 * bit-packer, NETSCAPE infinite loop. Exists so animated WebP can be
 * offered to WhatsApp as image/gif (its dialog converts those to animated
 * stickers reliably, while direct .wasticker sends go straight to the
 * chat). No transparency: frames arrive flattened opaque.
 */
object GifEncoder {
	private const val VERSION = 78

	fun encode(
		source: File,
		internalDir: File,
		fitMode: Int, edit: Utils.Edit,
		keyOut: Boolean,
		trimStartMs: Long = 0,
		trimEndMs: Long = 0,
		keyOutAi: Boolean = false,
		autoCenter: Int = 0,
		speed: Float = 1f,
		keepAlpha: Boolean = false,
	): File? {
		val frames = AnimatedStickerEncoder.webpSnapshotsForGif(source, fitMode, edit, keyOut, trimStartMs, trimEndMs, autoCenter, keyOutAi, keepAlpha) ?: return null
		return encodeFrames(
			frames,
			internalDir,
			"__converted__/g${source.hashCode()}_c${fitMode}${edit.key()}k${if (keyOut) 1 else 0}a${autoCenter}x${speed}i${if (keyOutAi) 1 else 0}p${if (keepAlpha) 1 else 0}t${trimStartMs}-${trimEndMs}v$VERSION.gif",
			source.name,
			speed,
		)
	}

	/**
	 * Video source variant: sample frames, then encode as looping GIF.
	 */
	fun encodeVideo(
		source: File,
		internalDir: File,
		fitMode: Int, edit: Utils.Edit,
		keyOut: Boolean,
		trimStartMs: Long = 0,
		trimEndMs: Long = 0,
		keyOutAi: Boolean = false,
		autoCenter: Int = 0,
		speed: Float = 1f,
		keepAlpha: Boolean = false,
	): File? {
		val frames = AnimatedStickerEncoder.videoSnapshotsForGif(source, fitMode, edit, keyOut, trimStartMs, trimEndMs, autoCenter, keyOutAi, keepAlpha) ?: return null
		return encodeFrames(
			frames,
			internalDir,
			"__converted__/v${source.hashCode()}_c${fitMode}${edit.key()}k${if (keyOut) 1 else 0}t${trimStartMs}-${trimEndMs}a${autoCenter}x${speed}i${if (keyOutAi) 1 else 0}p${if (keepAlpha) 1 else 0}v$VERSION.gif",
			source.name,
			speed,
		)
	}

	/**
	 * GIF source variant (dialog-mode GIFs from the sheet): decode, trim
	 * to the inicio-fin window, normalize, encode. Same cache-key shape
	 * as [encode] plus the trim segment.
	 */
	fun encodeGif(
		source: File,
		internalDir: File,
		fitMode: Int, edit: Utils.Edit,
		keyOut: Boolean,
		trimStartMs: Long = 0,
		trimEndMs: Long = 0,
		keyOutAi: Boolean = false,
		autoCenter: Int = 0,
		speed: Float = 1f,
		keepAlpha: Boolean = false,
	): File? {
		val frames = AnimatedStickerEncoder.gifSnapshots(source, fitMode, edit, keyOut, trimStartMs, trimEndMs, autoCenter, keyOutAi, keepAlpha) ?: return null
		return encodeFrames(
			frames,
			internalDir,
			"__converted__/g${source.hashCode()}_c${fitMode}${edit.key()}k${if (keyOut) 1 else 0}t${trimStartMs}-${trimEndMs}a${autoCenter}x${speed}i${if (keyOutAi) 1 else 0}p${if (keepAlpha) 1 else 0}v$VERSION.gif",
			source.name,
			speed,
		)
	}

	/**
	 * Encode already-normalized 512 snapshots (any source: animated WebP,
	 * video frames, …) as looping GIF89a. Takes ownership of the bitmaps.
	 */
	fun encodeFrames(
		frames: List<Pair<Bitmap, Int>>,
		internalDir: File,
		name: String,
		tag: String,
		speed: Float = 1f,
	): File? {
		try {
			if (frames.isEmpty()) {
				XLog.w("GIF encode skipped for $tag: no frames")
				return null
			}
			val outFile = File(internalDir, name)
			if (outFile.exists() && outFile.length() > 0) {
				return outFile
			}
			outFile.parentFile?.mkdirs()
			val size = AnimatedStickerEncoder.STICKER_SIZE
			// Palette covers opaque pixels only (255 entries); index 255 is
			// reserved for transparency so padding never bakes to black.
			val palette = medianCut(samplePixels(frames.map { it.first }), 255)
			val lut = buildLut(palette)
			val out = ByteArrayOutputStream()
			out.write("GIF89a".toByteArray())
			writeU16(out, size)
			writeU16(out, size)
			out.write(0xF7) // GCT flag, 8-bit resolution, 256 colors
			out.write(255) // background = transparent index
			out.write(0) // aspect
			for (c in palette) {
				out.write((c shr 16) and 0xFF)
				out.write((c shr 8) and 0xFF)
				out.write(c and 0xFF)
			}
			out.write(0) // dummy entry for reserved transparent index 255
			out.write(0)
			out.write(0)
			// NETSCAPE infinite loop.
			out.write(0x21)
			out.write(0xFF)
			out.write(0x0B)
			out.write("NETSCAPE2.0".toByteArray())
			out.write(0x03)
			out.write(0x01)
			out.write(0x00)
			out.write(0x00)
			out.write(0x00)
			for ((bitmap, delayMs) in frames) {
				val indices = mapFrame(bitmap, lut, size)
				out.write(0x21) // graphic control: transparent flag, no disposal
				out.write(0xF9)
				out.write(0x04)
				out.write(0x01)
				writeU16(out, maxOf(2, (delayMs / speed).toInt() / 10))
				out.write(255) // transparent color index
				out.write(0x00)
				out.write(0x2C) // full-canvas image descriptor
				writeU16(out, 0)
				writeU16(out, 0)
				writeU16(out, size)
				writeU16(out, size)
				out.write(0x00)
				out.write(8) // LZW min code size for 256 colors
				val lzw = ByteArrayOutputStream()
				lzwFrame(indices, lzw)
				val data = lzw.toByteArray()
				var o = 0
				while (o < data.size) {
					val n = minOf(255, data.size - o)
					out.write(n)
					out.write(data, o, n)
					o += n
				}
				out.write(0)
			}
			out.write(0x3B)
			FileOutputStream(outFile).use { it.write(out.toByteArray()) }
			XLog.i("Encoded $tag to GIF (${outFile.length()} bytes, ${frames.size} frames)")
			return outFile
		} catch (e: Exception) {
			XLog.e("GIF encode failed for $tag", e)
			return null
		} finally {
			for ((bitmap, _) in frames) {
				if (!bitmap.isRecycled) bitmap.recycle()
			}
		}
	}

	private fun writeU16(out: ByteArrayOutputStream, v: Int) {
		out.write(v and 0xFF)
		out.write((v shr 8) and 0xFF)
	}

	private fun samplePixels(bitmaps: List<Bitmap>): IntArray {
		val size = AnimatedStickerEncoder.STICKER_SIZE
		val total = bitmaps.size * size * size
		val step = maxOf(1, total / 150_000)
		val buf = IntArray(size * size)
		val samples = ArrayList<Int>(150_000)
		for (b in bitmaps) {
			b.getPixels(buf, 0, size, 0, 0, size, size)
			var p = 0
			while (p < buf.size) {
				if ((buf[p] ushr 24) >= 128) {
					samples.add(buf[p])
				}
				p += step
			}
		}
		return samples.toIntArray()
	}

	private fun medianCut(samples: IntArray, maxColors: Int): IntArray {
		val boxes = ArrayList<MutableList<Int>>()
		boxes.add(samples.toMutableList())
		while (boxes.size < maxColors) {
			var bi = -1
			var best = -1L
			for ((idx, box) in boxes.withIndex()) {
				if (box.size < 2) continue
				var r0 = 255
				var r1 = 0
				var g0 = 255
				var g1 = 0
				var b0 = 255
				var b1 = 0
				for (c in box) {
					val r = (c shr 16) and 0xFF
					val g = (c shr 8) and 0xFF
					val b = c and 0xFF
					if (r < r0) r0 = r
					if (r > r1) r1 = r
					if (g < g0) g0 = g
					if (g > g1) g1 = g
					if (b < b0) b0 = b
					if (b > b1) b1 = b
				}
				val score = maxOf(r1 - r0, g1 - g0, b1 - b0).toLong() * box.size
				if (score > best) {
					best = score
					bi = idx
				}
			}
			if (bi < 0) break
			val box = boxes.removeAt(bi)
			var r0 = 255
			var r1 = 0
			var g0 = 255
			var g1 = 0
			var b0 = 255
			var b1 = 0
			for (c in box) {
				val r = (c shr 16) and 0xFF
				val g = (c shr 8) and 0xFF
				val b = c and 0xFF
				if (r < r0) r0 = r
				if (r > r1) r1 = r
				if (g < g0) g0 = g
				if (g > g1) g1 = g
				if (b < b0) b0 = b
				if (b > b1) b1 = b
			}
			val channel = if (r1 - r0 >= g1 - g0 && r1 - r0 >= b1 - b0) 16
			else if (g1 - g0 >= b1 - b0) 8 else 0
			val sorted = box.sortedBy { (it shr channel) and 0xFF }
			val half = sorted.size / 2
			boxes.add(sorted.subList(0, half).toMutableList())
			boxes.add(sorted.subList(half, sorted.size).toMutableList())
		}
		return IntArray(256) { i ->
			if (i >= boxes.size) 0
			else {
				val box = boxes[i]
				var r = 0
				var g = 0
				var b = 0
				for (c in box) {
					r += (c shr 16) and 0xFF
					g += (c shr 8) and 0xFF
					b += c and 0xFF
				}
				val n = box.size
				(0xFF shl 24) or ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
			}
		}
	}

	/** 15-bit RGB cube to palette index, computed once per encode. */
	private fun buildLut(palette: IntArray): IntArray {
		val lut = IntArray(32 * 32 * 32)
		for (i in lut.indices) {
			val r = ((i shr 10) and 0x1F) * 255 / 31
			val g = ((i shr 5) and 0x1F) * 255 / 31
			val b = (i and 0x1F) * 255 / 31
			var best = 0
			var bestDist = Int.MAX_VALUE
			for ((j, c) in palette.withIndex()) {
				val dr = r - ((c shr 16) and 0xFF)
				val dg = g - ((c shr 8) and 0xFF)
				val db = b - (c and 0xFF)
				val dist = dr * dr + dg * dg + db * db
				if (dist < bestDist) {
					bestDist = dist
					best = j
				}
			}
			lut[i] = best
		}
		return lut
	}

	private fun mapFrame(bitmap: Bitmap, lut: IntArray, size: Int): ByteArray {
		val px = IntArray(size * size)
		bitmap.getPixels(px, 0, size, 0, 0, size, size)
		val out = ByteArray(px.size)
		for (i in px.indices) {
			val c = px[i]
			if ((c ushr 24) < 128) {
				out[i] = 255.toByte() // transparent index
				continue
			}
			val key = ((((c shr 16) and 0xFF) shr 3) shl 10) or
				((((c shr 8) and 0xFF) shr 3) shl 5) or
				((c and 0xFF) shr 3)
			out[i] = lut[key].toByte()
		}
		return out
	}

	private fun lzwFrame(indices: ByteArray, out: ByteArrayOutputStream) {
		val minCode = 8
		val clear = 1 shl minCode
		val eoi = clear + 1
		var codeSize = minCode + 1
		var free = eoi + 1
		val dict = HashMap<Int, Int>(4096)
		var buf = 0
		var bits = 0
		fun emit(code: Int) {
			buf = buf or (code shl bits)
			bits += codeSize
			while (bits >= 8) {
				out.write(buf and 0xFF)
				buf = buf ushr 8
				bits -= 8
			}
		}
		emit(clear)
		var prefix = indices[0].toInt() and 0xFF
		for (i in 1 until indices.size) {
			val b = indices[i].toInt() and 0xFF
			val key = prefix * 256 + b
			val hit = dict[key]
			if (hit != null) {
				prefix = hit
			} else {
				emit(prefix)
				if (free < 4096) {
					dict[key] = free
					free++
					// Grow AFTER the table actually overflows the current
					// width (free > 2^codeSize), not when it merely reaches
					// it: the decoder switches width one code later, and
					// emitting wider one code early corrupts the stream
					// (verified: == variant fails reference decoders).
					if (free > (1 shl codeSize) && codeSize < 12) codeSize++
				} else {
					emit(clear)
					dict.clear()
					free = eoi + 1
					codeSize = minCode + 1
				}
				prefix = b
			}
		}
		emit(prefix)
		emit(eoi)
		if (bits > 0) out.write(buf and 0xFF)
	}
}
