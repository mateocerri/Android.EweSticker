package com.fredhappyface.ewesticker.utilities

import android.content.Context
import com.elvishew.xlog.XLog
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Adds a sticker from a web link into the "web" pack, with no API key.
 *
 * Accepts a direct media link (gif, webp, png, jpg, mp4, webm) or a page link
 * such as a Giphy or Tenor "view" page: for pages, the og:image / og:video
 * meta tags are read and the media they point to is downloaded.
 */
object UrlStickerImporter {
	private const val MAX_BYTES = 25L * 1024 * 1024
	private const val USER_AGENT = "StickerBoard/1.0 (Android)"

	sealed class Result {
		data class Ok(val file: File) : Result()
		data class Failed(val reason: String) : Result()
	}

	/** Downloads [rawUrl] into the web pack. Blocking: call from Dispatchers.IO. */
	suspend fun import(context: Context, rawUrl: String): Result {
		val url = rawUrl.trim()
		if (!(url.startsWith("https://") || url.startsWith("http://"))) {
			return Result.Failed("Not an http(s) link")
		}
		return try {
			val first = fetch(url) ?: return Result.Failed("Could not download")
			var bytes = first.bytes
			var ext = sniffExtension(bytes)
			if (ext == null && first.contentType.startsWith("text/html")) {
				// Page link: follow the page's media meta tag once.
				val mediaUrl = mediaFromPage(String(bytes, Charsets.UTF_8), url)
					?: return Result.Failed("No sticker media found on that page")
				val media = fetch(mediaUrl) ?: return Result.Failed("Could not download the page media")
				bytes = media.bytes
				ext = sniffExtension(bytes)
			}
			if (ext == null) {
				return Result.Failed("Unsupported file type")
			}
			val file = StickerLibrary.lock.withLock { save(context, url, bytes, ext) }
			Result.Ok(file)
		} catch (e: Exception) {
			XLog.w("URL import failed for $url", e)
			Result.Failed(e.message ?: "Download error")
		}
	}

	private class Fetched(val bytes: ByteArray, val contentType: String)

	private fun fetch(target: String): Fetched? {
		val conn = (URL(target).openConnection() as HttpURLConnection).apply {
			connectTimeout = 15_000
			readTimeout = 30_000
			instanceFollowRedirects = true
			setRequestProperty("User-Agent", USER_AGENT)
		}
		try {
			if (conn.responseCode !in 200..299) return null
			val type = conn.contentType.orEmpty().lowercase()
			val length = conn.contentLengthLong
			if (length > MAX_BYTES) return null
			val out = java.io.ByteArrayOutputStream()
			conn.inputStream.use { input ->
				val buf = ByteArray(64 * 1024)
				while (true) {
					val n = input.read(buf)
					if (n < 0) break
					out.write(buf, 0, n)
					if (out.size() > MAX_BYTES) return null
				}
			}
			return Fetched(out.toByteArray(), type)
		} finally {
			conn.disconnect()
		}
	}

	/** Reads og:image / og:video (and twitter:image) from a page. Returns an absolute URL. */
	internal fun mediaFromPage(html: String, pageUrl: String): String? {
		val tags = listOf("og:video:url", "og:video", "og:image", "twitter:image")
		for (tag in tags) {
			val patterns = listOf(
				Regex("""<meta[^>]+(?:property|name)=["']$tag["'][^>]*content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
				Regex("""<meta[^>]+content=["']([^"']+)["'][^>]*(?:property|name)=["']$tag["']""", RegexOption.IGNORE_CASE),
			)
			for (p in patterns) {
				val m = p.find(html) ?: continue
				val raw = m.groupValues[1].replace("&amp;", "&")
				return URL(URL(pageUrl), raw).toString()
			}
		}
		return null
	}

	/** Magic-byte check. Returns the file extension, or null when not a supported sticker type. */
	internal fun sniffExtension(b: ByteArray): String? {
		fun at(off: Int, vararg sig: Int): Boolean =
			b.size >= off + sig.size && sig.withIndex().all { (i, v) -> (b[off + i].toInt() and 0xFF) == v }
		return when {
			at(0, 0x47, 0x49, 0x46, 0x38) -> "gif"
			at(0, 0x52, 0x49, 0x46, 0x46) && at(8, 0x57, 0x45, 0x42, 0x50) -> "webp"
			at(0, 0x89, 0x50, 0x4E, 0x47) -> "png"
			at(0, 0xFF, 0xD8, 0xFF) -> "jpg"
			at(0, 0x1A, 0x45, 0xDF, 0xA3) -> "webm"
			at(4, 0x66, 0x74, 0x79, 0x70) -> "mp4"
			else -> null
		}
	}

	private fun save(context: Context, url: String, bytes: ByteArray, ext: String): File {
		val hash = MessageDigest.getInstance("SHA-1").digest(url.toByteArray())
			.take(6).joinToString("") { "%02x".format(it) }
		val base = URL(url).path.substringAfterLast('/').substringBeforeLast('.')
			.replace(Regex("[^A-Za-z0-9_-]"), "_").take(40).ifBlank { "web" }
		val dir = File(StickerLibrary.liveDir(context), StickerLibrary.WEB_PACK)
		dir.mkdirs()
		val file = File(dir, "${base}_$hash.$ext")
		file.writeBytes(bytes)
		StickerLibrary.touchStamp(context)
		return file
	}
}
