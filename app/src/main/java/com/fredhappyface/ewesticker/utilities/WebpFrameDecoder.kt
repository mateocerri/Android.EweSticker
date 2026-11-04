package com.fredhappyface.ewesticker.utilities

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import com.elvishew.xlog.XLog
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Decodes animated WebP files with framework APIs only.
 *
 * MediaMetadataRetriever cannot open WebP at all, so this parses the
 * VP8X/ANIM/ANMF container by hand, decodes each frame payload by wrapping
 * it in a minimal still-WebP RIFF file for BitmapFactory, and composites the
 * (possibly partial) frames onto a canvas honouring the blend/dispose flags.
 * Returns full-canvas snapshots with their durations.
 */
object WebpFrameDecoder {

	data class Decoded(val bitmap: Bitmap, val delayMs: Int)

	private const val MAX_CHUNKS = 300

	fun decode(source: File): List<Decoded> {
		try {
			val bytes = source.readBytes()
			if (bytes.size < 30 || ascii(bytes, 0, 4) != "RIFF" || ascii(bytes, 8, 4) != "WEBP") {
				return emptyList()
			}
			var canvasW = 0
			var canvasH = 0
			var animated = false
			data class Raw(val x: Int, val y: Int, val w: Int, val h: Int, val dur: Int, val blend: Boolean, val dispose: Boolean, val codec: String, val payload: ByteArray, val alpha: ByteArray? = null)
			val raws = ArrayList<Raw>()
			var offset = 12
			var guard = 0
			while (offset + 8 <= bytes.size && guard++ < MAX_CHUNKS) {
				val tag = ascii(bytes, offset, 4)
				val size = le32(bytes, offset + 4)
				if (size < 0 || offset + 8 + size > bytes.size) {
					break
				}
				val data = offset + 8
				when (tag) {
					"VP8X" -> {
						if (size >= 10) {
							val flags = bytes[data].toInt() and 0xFF
							animated = (flags and 0x02) != 0 // VP8X bit 1 (0x02) = animation; 0x10 is alpha
							canvasW = u24(bytes, data + 4) + 1
							canvasH = u24(bytes, data + 7) + 1
						}
					}
					"ANMF" -> {
						if (size >= 16 + 8) {
							// A frame holds one or more sub-chunks (VP8/VP8L plus
							// optional ALPH/EXIF...). The old code assumed a single
							// 8-byte-header chunk, so frames with VP8+ALPH wrapped
							// trailing-chunk garbage into the still and decoded
							// corrupt (or dropped the frame entirely).
							var p = data + 16
							val end = data + size
							var vCodec: String? = null
							var vPay: ByteArray? = null
							var aPay: ByteArray? = null
							var guard2 = 0
							while (p + 8 <= end && guard2++ < 8) {
								val ctag = ascii(bytes, p, 4)
								val csize = le32(bytes, p + 4)
								if (csize < 0 || p + 8 + csize > end) {
									break
								}
								if ((ctag == "VP8 " || ctag == "VP8L") && vPay == null) {
									vCodec = ctag
									vPay = bytes.copyOfRange(p + 8, p + 8 + csize)
								} else if (ctag == "ALPH" && aPay == null) {
									aPay = bytes.copyOfRange(p + 8, p + 8 + csize)
								}
								p += 8 + csize + (csize and 1)
							}
							if (vCodec != null && vPay != null) {
								if (raws.size < 4) {
									XLog.i("WebpFrameDecoder ${source.name} f${raws.size}: rect=${u24(bytes, data)},${u24(bytes, data + 3)} ${u24(bytes, data + 6) + 1}x${u24(bytes, data + 9) + 1} flags=0x${"%02x".format(bytes[data + 15])} $vCodec:${vPay.size}B alpha=${aPay?.size ?: "none"}")
								}
								raws.add(
									Raw(
										u24(bytes, data), u24(bytes, data + 3),
										u24(bytes, data + 6) + 1, u24(bytes, data + 9) + 1,
										u24(bytes, data + 12),
										// Mapping-A (proven by snapshot dumps, build68):
										// bit 1 (0x02) = BLEND, bit 0 (0x01) = DISPOSAL. The container
										// spec reads them swapped, but honoring 0x02 as dispose wipes the
										(bytes[data + 15].toInt() and 0x02) != 0,
										(bytes[data + 15].toInt() and 0x01) != 0,
										vCodec,
										vPay,
										aPay,
									),
								)
							}
						}
					}
				}
				offset = data + size + (size and 1)
			}
			if (!animated || canvasW <= 0 || canvasH <= 0 || canvasW > 2048 || canvasH > 2048 || raws.isEmpty()) {
				XLog.w("WebpFrameDecoder: not an animated WebP (${source.name})")
				return emptyList()
			}
			val canvas = Bitmap.createBitmap(canvasW, canvasH, Bitmap.Config.ARGB_8888)
			// Opaque black base. Real-world animated WebP (fire emoji etc)
			// is fire-on-TRANSPARENT: a zero-filled canvas leaves holes
			// that flatten to white flashes. WhatsApp/reference decoders
			// render these over black, so the canvas starts black and
			// every reset/dispose restores black, never transparent.
			canvas.eraseColor(Color.BLACK)
			val view = Canvas(canvas)
			val bgFill = Paint().apply { color = Color.BLACK }
			val out = ArrayList<Decoded>(raws.size)
			for (raw in raws) {
				val patch = decodePayload(raw.codec, raw.payload, raw.alpha, raw.w, raw.h) ?: continue
				val dst = Rect(raw.x, raw.y, raw.x + raw.w, raw.y + raw.h)
				// Full-canvas frames are scene resets: restore black
				// BEFORE drawing. Without this, a keyframe drawn with
				// alpha-blend over stale content leaves the previous scene
				// showing through transparent regions (ghost/double image).
				// Partials keep compositing over the persistent canvas (see
				// NOTE below): only full-canvas frames reset.
				if (raw.x == 0 && raw.y == 0 && raw.w == canvasW && raw.h == canvasH) {
					view.drawRect(dst, bgFill)
				}
				// NOTE: no pre-clear for !blend frames. Spec says overwrite,
				// but real-world partials (VP8L deltas) carry transparent
				// pixels; clearing first leaves transparent holes that later
				// flatten to white flashes. Compositing over the persistent
				// canvas fills holes with previous content: identical output
				// for well-formed opaque patches, flicker-free otherwise.
				view.drawBitmap(patch, null, dst, null)
				patch.recycle()
				out.add(Decoded(canvas.copy(Bitmap.Config.ARGB_8888, false), maxOf(20, raw.dur)))
				if (raw.dispose) {
					view.drawRect(dst, bgFill)
				}
			}
			canvas.recycle()
			return out
		} catch (e: Exception) {
			XLog.e("WebpFrameDecoder failed for ${source.name}", e)
			return emptyList()
		}
	}

	/**
	 * Wrap a raw VP8/VP8L frame payload in a still-WebP RIFF file so
	 * BitmapFactory can decode it. When an ALPH chunk is present a VP8X
	 * header with the alpha flag is mandatory: without it decoders silently
	 * ignore ALPH and transparent regions decode as opaque garbage, which
	 * accumulates into a ghost over the animation.
	 */
	private fun decodePayload(codec: String, payload: ByteArray, alpha: ByteArray?, w: Int, h: Int): Bitmap? {
		if (codec != "VP8 " && codec != "VP8L") {
			return null
		}
		try {
			val cw = w.coerceAtLeast(1)
			val ch = h.coerceAtLeast(1)
			val vp8xSize = 8 + 10
			val alphaSize = if (alpha != null) 8 + alpha.size + (alpha.size and 1) else 0
			val file = ByteArrayOutputStream(32 + vp8xSize + payload.size + alphaSize)
			file.write("RIFF".toByteArray(Charsets.US_ASCII))
			writeU32(file, 4 + vp8xSize + 8 + payload.size + (payload.size and 1) + alphaSize)
			file.write("WEBP".toByteArray(Charsets.US_ASCII))
			file.write("VP8X".toByteArray(Charsets.US_ASCII))
			writeU32(file, 10)
			file.write(if (alpha != null) 0x10 else 0x00)
			file.write(0)
			file.write(0)
			file.write(0)
			writeU24(file, cw - 1)
			writeU24(file, ch - 1)
			file.write(codec.toByteArray(Charsets.US_ASCII))
			writeU32(file, payload.size)
			file.write(payload)
			if ((payload.size and 1) == 1) {
				file.write(0)
			}
			if (alpha != null) {
				file.write("ALPH".toByteArray(Charsets.US_ASCII))
				writeU32(file, alpha.size)
				file.write(alpha)
				if ((alpha.size and 1) == 1) {
					file.write(0)
				}
			}
			val fileBytes = file.toByteArray()
			// VP8L carries its own internal alpha (no ALPH chunk); some
			// Android decoders drop it when a VP8X header is present, so
			// also try the bare lossless still (VP8L directly under RIFF).
			val bareBytes = if (codec == "VP8L" && alpha == null) {
				val bare = ByteArrayOutputStream(12 + payload.size)
				bare.write("RIFF".toByteArray(Charsets.US_ASCII))
				writeU32(bare, 4 + 8 + payload.size + (payload.size and 1))
				bare.write("WEBP".toByteArray(Charsets.US_ASCII))
				bare.write("VP8L".toByteArray(Charsets.US_ASCII))
				writeU32(bare, payload.size)
				bare.write(payload)
				if ((payload.size and 1) == 1) {
					bare.write(0)
				}
				bare.toByteArray()
			} else {
				null
			}
			// BitmapFactory returns null for hand-wrapped VP8/VP8L+ALPH
			// stills (frames get skipped -> static output). ImageDecoder
			// (API 28+) handles the VP8X container properly.
			fun decode(bytes: ByteArray): Bitmap? {
				val decoded = if (Build.VERSION.SDK_INT >= 28) {
					try {
						ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes)))
					} catch (_: Exception) {
						BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
					}
				} else {
					BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
				}
				return decoded?.copy(Bitmap.Config.ARGB_8888, true)
			}
			fun transCount(b: Bitmap?): Int {
				if (b == null) {
					return -1
				}
				var trans = 0
				var y = 0
				while (y < b.height) {
					var x = 0
					while (x < b.width) {
						if (b.getPixel(x, y) ushr 24 == 0) {
							trans++
						}
						x += 8
					}
					y += 8
				}
				return trans
			}
			val wrapped = decode(fileBytes)
			val tw = transCount(wrapped)
			val bare = if (bareBytes != null) decode(bareBytes) else null
			val tb = if (bareBytes != null) transCount(bare) else -2
			// Prefer whichever decode preserved transparency (more fully
			// transparent samples); fall back to the wrapped still.
			val bmp = if (tb > tw) bare else wrapped
			if (bmp !== wrapped) {
				wrapped?.recycle()
			}
			if (bmp !== bare) {
				bare?.recycle()
			}
			XLog.i("decodePayload $codec ${w}x$h wrap=${wrapped?.width}x${wrapped?.height} tw=$tw bare=${bare?.width}x${bare?.height} tb=$tb picked=${if (tb > tw) "bare" else "wrap"}")
			return bmp
		} catch (e: Exception) {
			return null
		}
	}

	private fun ascii(bytes: ByteArray, offset: Int, length: Int): String {
		return String(bytes, offset, length, Charsets.US_ASCII)
	}

	private fun le32(bytes: ByteArray, offset: Int): Int {
		return ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
	}

	private fun u24(bytes: ByteArray, offset: Int): Int {
		return (bytes[offset].toInt() and 0xFF) or
			((bytes[offset + 1].toInt() and 0xFF) shl 8) or
			((bytes[offset + 2].toInt() and 0xFF) shl 16)
	}

	private fun writeU24(out: ByteArrayOutputStream, value: Int) {
		out.write(value and 0xFF)
		out.write((value shr 8) and 0xFF)
		out.write((value shr 16) and 0xFF)
	}

	private fun writeU32(out: ByteArrayOutputStream, value: Int) {
		val buffer = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value)
		out.write(buffer.array())
	}
}
