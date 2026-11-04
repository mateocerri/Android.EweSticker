package com.fredhappyface.ewesticker.utilities

import android.graphics.Bitmap
import com.elvishew.xlog.XLog
import java.io.File

/**
 * Minimal GIF89a decoder in pure Kotlin: LZW decompression, interlacing,
 * transparency and disposal methods. Exists because android.graphics.Movie
 * seeks unreliably and returns the same frame for every timestamp.
 */
object GifDecoder {
	data class DecodedFrame(val bitmap: Bitmap, val delayMs: Int)

	private const val MAX_FRAMES = 100
	private const val MAX_PIXELS = 2048 * 2048

	fun decode(source: File): List<DecodedFrame> {
		try {
			return decodeOrThrow(source.readBytes())
		} catch (e: Exception) {
			XLog.w("GIF decode failed for ${source.name}: ${e.message}")
			return emptyList()
		}
	}

	private fun decodeOrThrow(data: ByteArray): List<DecodedFrame> {
		val reader = Reader(data)
		val magic = reader.readAscii(6)
		if (magic != "GIF89a" && magic != "GIF87a") {
			throw IllegalArgumentException("Not a GIF")
		}
		val width = reader.readU16()
		val height = reader.readU16()
		if (width <= 0 || height <= 0 || width * height > MAX_PIXELS) {
			throw IllegalArgumentException("Bad GIF size ${width}x${height}")
		}
		val packed = reader.readByte()
		reader.skip(2)
		val globalTable = if (packed and 0x80 != 0) {
			reader.readColorTable(1 shl (packed and 0x07) + 1)
		} else {
			null
		}
		val canvas = IntArray(width * height)
		var snapshot: IntArray? = null
		var prevRect = intArrayOf(0, 0, width, height)
		var prevDisposal = 0
		var delayMs = 100
		var transparent = -1
		var disposal = 0
		val frames = ArrayList<DecodedFrame>()
		while (true) {
			when (reader.readByte()) {
				0x3B -> break
				0x21 -> {
					if (reader.readByte() == 0xF9) {
						reader.readByte()
						val gcePacked = reader.readByte()
						disposal = gcePacked shr 2 and 0x07
						delayMs = reader.readU16() * 10
						val transpIndex = reader.readByte()
						transparent = if (gcePacked and 0x01 != 0) transpIndex else -1
						reader.readByte()
					} else {
						reader.skipSubBlocks()
					}
				}
				0x2C -> {
					val left = reader.readU16()
					val top = reader.readU16()
					val frameWidth = reader.readU16()
					val frameHeight = reader.readU16()
					val framePacked = reader.readByte()
					val activeTable = if (framePacked and 0x80 != 0) {
						reader.readColorTable(1 shl (framePacked and 0x07) + 1)
					} else {
						globalTable ?: throw IllegalArgumentException("No color table")
					}
					val lzwMinCodeSize = reader.readByte()
					val compressed = reader.readSubBlocks()
					applyDisposal(canvas, width, height, snapshot, prevRect, prevDisposal)
					if (disposal == 3) {
						snapshot = canvas.copyOf()
					}
					val indices = lzwDecode(lzwMinCodeSize, compressed, frameWidth * frameHeight)
					if (indices != null) {
						blit(canvas, width, height, left, top, frameWidth, frameHeight, indices, activeTable, transparent, reader.isInterlaced(framePacked))
						val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
						bitmap.setPixels(canvas, 0, width, 0, 0, width, height)
						frames.add(DecodedFrame(bitmap, delayMs))
					}
					prevRect = intArrayOf(left, top, frameWidth, frameHeight)
					prevDisposal = disposal
					delayMs = 100
					transparent = -1
					disposal = 0
					if (frames.size >= MAX_FRAMES) {
						break
					}
				}
				else -> break
			}
		}
		return frames
	}

	private fun applyDisposal(
		canvas: IntArray,
		width: Int,
		height: Int,
		snapshot: IntArray?,
		rect: IntArray,
		disposal: Int,
	) {
		when (disposal) {
			2 -> {
				val x0 = rect[0].coerceIn(0, width)
				val y0 = rect[1].coerceIn(0, height)
				val x1 = (rect[0] + rect[2]).coerceIn(0, width)
				val y1 = (rect[1] + rect[3]).coerceIn(0, height)
				for (y in y0 until y1) {
					canvas.fill(0, y * width + x0, y * width + x1)
				}
			}
			3 -> {
				if (snapshot != null && snapshot.size == canvas.size) {
					snapshot.copyInto(canvas)
				}
			}
		}
	}

	private fun blit(
		canvas: IntArray,
		canvasWidth: Int,
		canvasHeight: Int,
		left: Int,
		top: Int,
		frameWidth: Int,
		frameHeight: Int,
		indices: IntArray,
		table: IntArray,
		transparent: Int,
		interlaced: Boolean,
	) {
		var p = 0
		for (row in 0 until frameHeight) {
			val srcRow = if (interlaced) {
				interlacedRow(row, frameHeight)
			} else {
				row
			}
			val y = top + srcRow
			if (y < 0 || y >= canvasHeight) {
				p += frameWidth
				continue
			}
			for (col in 0 until frameWidth) {
				val x = left + col
				val index = indices[p++]
				if (x in 0 until canvasWidth && index != transparent && index < table.size) {
					canvas[y * canvasWidth + x] = table[index]
				}
			}
		}
	}

	private fun interlacedRow(row: Int, height: Int): Int {
		var remaining = row
		var y = 0
		while (y < height) {
			if (remaining == 0) {
				return y
			}
			remaining--
			y += 8
		}
		y = 4
		while (y < height) {
			if (remaining == 0) {
				return y
			}
			remaining--
			y += 8
		}
		y = 2
		while (y < height) {
			if (remaining == 0) {
				return y
			}
			remaining--
			y += 4
		}
		return 1 + remaining * 2
	}

	private fun lzwDecode(minCodeSize: Int, data: ByteArray, pixelCount: Int): IntArray? {
		if (minCodeSize < 2 || minCodeSize > 8 || pixelCount <= 0) {
			return null
		}
		val clear = 1 shl minCodeSize
		val endOfInfo = clear + 1
		val prefix = IntArray(4096)
		val suffix = ByteArray(4096)
		for (i in 0 until clear) {
			suffix[i] = i.toByte()
		}
		val pixelStack = ByteArray(4097)
		val output = IntArray(pixelCount)
		var outPos = 0
		var datum = 0
		var bits = 0
		var dataPos = 0
		var codeSize = minCodeSize + 1
		var codeMask = (1 shl codeSize) - 1
		var nextCode = endOfInfo + 1
		var oldCode = -1
		var firstChar = 0
		fun readCode(): Int {
			while (bits < codeSize) {
				if (dataPos >= data.size) {
					return endOfInfo
				}
				datum = datum or ((data[dataPos++].toInt() and 0xFF) shl bits)
				bits += 8
			}
			val code = datum and codeMask
			datum = datum ushr codeSize
			bits -= codeSize
			return code
		}
		while (outPos < pixelCount) {
			val code = readCode()
			if (code == endOfInfo) {
				break
			}
			if (code == clear) {
				codeSize = minCodeSize + 1
				codeMask = (1 shl codeSize) - 1
				nextCode = endOfInfo + 1
				oldCode = -1
				continue
			}
			var current = code
			var stackTop = 0
			if (code >= nextCode) {
				if (oldCode < 0) {
					return null
				}
				pixelStack[stackTop++] = firstChar.toByte()
				current = oldCode
			}
			while (current >= clear) {
				pixelStack[stackTop++] = suffix[current]
				current = prefix[current]
			}
			firstChar = suffix[current].toInt() and 0xFF
			pixelStack[stackTop++] = firstChar.toByte()
			while (stackTop > 0 && outPos < pixelCount) {
				output[outPos++] = pixelStack[--stackTop].toInt() and 0xFF
			}
			if (oldCode >= 0 && nextCode < 4096) {
				prefix[nextCode] = oldCode
				suffix[nextCode] = firstChar.toByte()
				nextCode++
				if (nextCode == (1 shl codeSize) && codeSize < 12) {
					codeSize++
					codeMask = (1 shl codeSize) - 1
				}
			}
			oldCode = code
		}
		return if (outPos >= pixelCount) output else null
	}

	private class Reader(private val data: ByteArray) {
		var pos = 0

		fun readByte(): Int {
			if (pos >= data.size) {
				throw IndexOutOfBoundsException("GIF truncated")
			}
			return data[pos++].toInt() and 0xFF
		}

		fun readU16(): Int {
			return readByte() or (readByte() shl 8)
		}

		fun readAscii(length: Int): String {
			if (pos + length > data.size) {
				throw IndexOutOfBoundsException("GIF truncated")
			}
			val text = String(data, pos, length, Charsets.US_ASCII)
			pos += length
			return text
		}

		fun skip(count: Int) {
			pos = (pos + count).coerceAtMost(data.size)
		}

		fun readColorTable(size: Int): IntArray {
			val table = IntArray(size)
			for (i in 0 until size) {
				val r = readByte()
				val g = readByte()
				val b = readByte()
				table[i] = -0x1000000 or (r shl 16) or (g shl 8) or b
			}
			return table
		}

		fun readSubBlocks(): ByteArray {
			val chunks = ArrayList<ByteArray>()
			var total = 0
			while (true) {
				val size = readByte()
				if (size == 0) {
					break
				}
				if (pos + size > data.size) {
					throw IndexOutOfBoundsException("GIF truncated")
				}
				chunks.add(data.copyOfRange(pos, pos + size))
				pos += size
				total += size
			}
			val merged = ByteArray(total)
			var offset = 0
			for (chunk in chunks) {
				chunk.copyInto(merged, offset)
				offset += chunk.size
			}
			return merged
		}

		fun skipSubBlocks() {
			while (true) {
				val size = readByte()
				if (size == 0) {
					break
				}
				skip(size)
			}
		}

		fun isInterlaced(framePacked: Int): Boolean {
			return framePacked and 0x40 != 0
		}
	}
}
