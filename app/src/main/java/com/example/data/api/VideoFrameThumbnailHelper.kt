package com.example.data.api

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Collections
import java.util.LinkedHashMap

/**
 * Provides platform-aware image request headers (so signed CDNs don't reject Coil with HTTP 403)
 * and extracts cached video frame thumbnails via MediaMetadataRetriever as a reliable fallback
 * whenever a remote thumbnail URL is missing or fails to load.
 */
object VideoFrameThumbnailHelper {

    private const val MAX_DISK_CACHE_FILES = 60
    private const val DEFAULT_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"

    private val frameCacheMap: MutableMap<String, String> =
        Collections.synchronizedMap(object : LinkedHashMap<String, String>(40, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
                return size > 40
            }
        })

    fun getPlatformReferer(pageUrl: String?, mediaUrl: String? = null): String? {
        val combined = "${pageUrl.orEmpty()} ${mediaUrl.orEmpty()}".lowercase()
        return when {
            "tiktok" in combined || "douyin" in combined || "tikwm" in combined -> "https://www.tiktok.com/"
            "instagram" in combined || "cdninstagram" in combined || "instagr.am" in combined -> "https://www.instagram.com/"
            "facebook" in combined || "fbcdn" in combined || "fb.watch" in combined || "fb.com" in combined -> "https://www.facebook.com/"
            "pinterest" in combined || "pinimg" in combined || "pin.it" in combined -> "https://www.pinterest.com/"
            "twitter" in combined || "x.com" in combined || "twimg" in combined -> "https://x.com/"
            "reddit" in combined || "redd.it" in combined -> "https://www.reddit.com/"
            "bilibili" in combined || "hdslb" in combined -> "https://www.bilibili.com/"
            "vimeo" in combined || "vimeocdn" in combined -> "https://vimeo.com/"
            "youtube" in combined || "youtu.be" in combined || "ytimg" in combined -> "https://www.youtube.com/"
            else -> null
        }
    }

    fun getImageHeaders(pageUrl: String?, imageUrl: String?): Map<String, String> {
        val headers = mutableMapOf(
            "User-Agent" to DEFAULT_UA,
            "Accept" to "image/avif,image/webp,image/apng,image/*,*/*;q=0.8"
        )
        getPlatformReferer(pageUrl, imageUrl)?.let { headers["Referer"] = it }
        return headers
    }

    fun isLocalFilePath(thumbnail: String?): Boolean {
        if (thumbnail.isNullOrBlank()) return false
        return thumbnail.startsWith("/") || thumbnail.startsWith("file://")
    }

    fun toCoilModelData(thumbnail: String?): Any? {
        if (thumbnail.isNullOrBlank()) return null
        return when {
            thumbnail.startsWith("file://") -> File(thumbnail.removePrefix("file://"))
            thumbnail.startsWith("/") -> File(thumbnail)
            else -> thumbnail
        }
    }

    suspend fun extractAndCacheFrame(
        context: Context,
        streamUrl: String,
        pageUrl: String? = null
    ): String? = withContext(Dispatchers.IO) {
        val cleanUrl = streamUrl.trim()
        if (!cleanUrl.startsWith("http://", ignoreCase = true) &&
            !cleanUrl.startsWith("https://", ignoreCase = true)
        ) {
            return@withContext null
        }
        if (cleanUrl.startsWith("yt_loader:")) return@withContext null

        val key = sha256Hex(cleanUrl).take(28)
        frameCacheMap[key]?.let { cachedPath ->
            if (File(cachedPath).exists() && File(cachedPath).length() > 1024L) {
                return@withContext cachedPath
            } else {
                frameCacheMap.remove(key)
            }
        }

        val cacheDir = File(context.cacheDir, "video_thumbs").apply { mkdirs() }
        val outFile = File(cacheDir, "thumb_$key.jpg")
        if (outFile.exists() && outFile.length() > 1024L) {
            frameCacheMap[key] = outFile.absolutePath
            return@withContext outFile.absolutePath
        }

        val retriever = MediaMetadataRetriever()
        var bitmap: Bitmap? = null
        try {
            val headers = HashMap<String, String>()
            headers["User-Agent"] = DEFAULT_UA
            getPlatformReferer(pageUrl, cleanUrl)?.let { headers["Referer"] = it }

            retriever.setDataSource(cleanUrl, headers)

            bitmap = retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.frameAtTime

            val rawBitmap = bitmap ?: return@withContext null
            val targetMaxWidth = 720
            val scaledBitmap = if (rawBitmap.width > targetMaxWidth && rawBitmap.height > 0) {
                val targetHeight = (rawBitmap.height.toFloat() * targetMaxWidth / rawBitmap.width).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(rawBitmap, targetMaxWidth, targetHeight, true)
            } else {
                rawBitmap
            }

            FileOutputStream(outFile).use { fos ->
                scaledBitmap.compress(Bitmap.CompressFormat.JPEG, 85, fos)
                fos.flush()
            }

            if (scaledBitmap !== rawBitmap) {
                scaledBitmap.recycle()
            }

            if (outFile.exists() && outFile.length() > 1024L) {
                trimDiskCacheIfNeeded(cacheDir)
                frameCacheMap[key] = outFile.absolutePath
                return@withContext outFile.absolutePath
            } else {
                outFile.delete()
                return@withContext null
            }
        } catch (_: Exception) {
            if (outFile.exists()) outFile.delete()
            return@withContext null
        } finally {
            try { bitmap?.recycle() } catch (_: Exception) {}
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    private fun trimDiskCacheIfNeeded(cacheDir: File) {
        try {
            val files = cacheDir.listFiles() ?: return
            if (files.size > MAX_DISK_CACHE_FILES) {
                files.sortedBy { it.lastModified() }
                    .take(files.size - MAX_DISK_CACHE_FILES)
                    .forEach { it.delete() }
            }
        } catch (_: Exception) {}
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
