package com.fredhappyface.ewesticker.utilities

import java.io.File
import java.io.FileInputStream

/**
 * Minimal RIFF/WebP probe: detects animation (ANMF chunks) and checks whether
 * an animated WebP already satisfies the WhatsApp sticker spec
 * (512x512 canvas, at most 500 KiB, at most 10s total).
 */
object WebpProbe {
	const val STICKER_SIZE = 512
	const val MAX_ANIMATED_BYTES = 500 * 1000
	private const val MAX_DURATION_MS = 10_000
	private const val HEADER_BYTES = 64 * 1024

	fun isAnimated(file: File): Boolean {
		try {
			FileInputStream(file).use { stream ->
				val head = ByteArray(HEADER_BYTES)
				var read = 0
				while (read < head.size) {
					val count = stream.read(head, read, head.size - read)
					if (count < 0) {
						break
					}
					read += count
				}
				if (read < 20 || String(head, 0, 4, Charsets.US_ASCII) != "RIFF" ||
					String(head, 8, 4, Charsets.US_ASCII) != "WEBP"
				) {
					return false
				}
				var offset = 12
				var guard = 0
				while (offset + 8 <= read && guard++ < 64) {
					val tag = String(head, offset, 4, Charsets.US_ASCII)
					val size = le32(head, offset + 4)
					if (size < 0 || offset + 8 + size > read) {
						return tag == "ANMF"
					}
					if (tag == "ANMF") {
						return true
					}
					offset += 8 + size + (size and 1)
				}
			}
		} catch (ignore: Exception) {
		}
		return false
	}

	fun animatedCompliant(file: File, maxBytes: Int = MAX_ANIMATED_BYTES): Boolean {
		if (file.length() > maxBytes || file.length() <= 0) {
			return false
		}
		try {
			FileInputStream(file).use { stream ->
				val head = ByteArray(HEADER_BYTES)
				var read = 0
				while (read < head.size) {
					val count = stream.read(head, read, head.size - read)
					if (count < 0) {
						break
					}
					read += count
				}
				if (read < 30 || String(head, 0, 4, Charsets.US_ASCII) != "RIFF" ||
					String(head, 8, 4, Charsets.US_ASCII) != "WEBP"
				) {
					return false
				}
				var canvasOk = false
				var sawAnim = false
				var sawFrame = false
				var exifEarly = false
				var totalMs = 0
				var offset = 12
				var guard = 0
				while (offset + 8 <= read && guard++ < 512) {
					val tag = String(head, offset, 4, Charsets.US_ASCII)
					val size = le32(head, offset + 4)
					if (size < 0) {
						return false
					}
					when (tag) {
						"VP8X" -> {
							if (size < 10 || offset + 8 + size > read) {
								return false
							}
							// As-is solo para el shape probado (golden: 0x0A).
							// STK-20261102-WA0070 (0x1A, EXIF trailing igual que
							// golden, 512x512, 466 KiB) como as-is llega "no
							// carga": difieren en el bit 0x10 = ALPHA (STK declara
							// alfa, golden no), no en animacion (0x02 en ambos).
							// Esos van al conversor, que emite flags honestos.
							if (head[offset + 8].toInt() and 0xFF != 0x0A) {
								return false
							}
							val width = u24(head, offset + 12) + 1
							val height = u24(head, offset + 15) + 1
							canvasOk = width == STICKER_SIZE && height == STICKER_SIZE
						}
						"ANIM" -> sawAnim = true
						// EXIF antes del primer frame: precaucion, al conversor.
						// (Nota: el STK no era early-EXIF — su EXIF es trailing
						// como el golden; lo que lo mata as-is son sus flags.)
						"EXIF" -> if (!sawFrame) {
							exifEarly = true
						}
						"ANMF" -> {
							if (offset + 24 > read) {
								return sawFrame && canvasOk
							}
							sawFrame = true
							totalMs += u24(head, offset + 20)
							if (totalMs > MAX_DURATION_MS) {
								return false
							}
						}
					}
					if (offset + 8 + size > read) {
						break
					}
					offset += 8 + size + (size and 1)
				}
				return canvasOk && (sawAnim || sawFrame) && !exifEarly
			}
		} catch (ignore: Exception) {
			return false
		}
	}

	/**
	 * Frame count + total duration of an animated WebP (whole-file walk).
	 * Returns (0, 0) when the file is not a readable animated WebP.
	 * Used by the pre-send sheet to show what the converted bytes hold.
	 */
	fun frames(file: File): Pair<Int, Long> {
		try {
			if (file.length() <= 0 || file.length() > 8 * 1024 * 1024) {
				return Pair(0, 0)
			}
			val data = file.readBytes()
			if (data.size < 20 ||
				String(data, 0, 4, Charsets.US_ASCII) != "RIFF" ||
				String(data, 8, 4, Charsets.US_ASCII) != "WEBP"
			) {
				return Pair(0, 0)
			}
			var count = 0
			var total = 0L
			var offset = 12
			var guard = 0
			while (offset + 24 <= data.size && guard++ < 4096) {
				val tag = String(data, offset, 4, Charsets.US_ASCII)
				val size = le32(data, offset + 4)
				if (size < 0 || offset + 8 + size > data.size) {
					break
				}
				if (tag == "ANMF") {
					count++
					total += u24(data, offset + 20)
				}
				offset += 8 + size + (size and 1)
			}
			return Pair(count, total)
		} catch (ignore: Exception) {
			return Pair(0, 0)
		}
	}

	private fun le32(data: ByteArray, offset: Int): Int {
		return (data[offset].toInt() and 0xFF) or
			((data[offset + 1].toInt() and 0xFF) shl 8) or
			((data[offset + 2].toInt() and 0xFF) shl 16) or
			((data[offset + 3].toInt() and 0xFF) shl 24)
	}

	private fun u24(data: ByteArray, offset: Int): Int {
		return (data[offset].toInt() and 0xFF) or
			((data[offset + 1].toInt() and 0xFF) shl 8) or
			((data[offset + 2].toInt() and 0xFF) shl 16)
	}
}
