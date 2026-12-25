package com.minibrowser.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * 书签 favicon 加载器：内存 LruCache + 磁盘缓存（cacheDir/favicons）。
 * 拉取站点根目录 /favicon.ico，失败则保留列表里的默认图标（不显示错误）。
 */
object FaviconLoader {

    private val executor = Executors.newFixedThreadPool(3)
    private val memory = LruCache<String, Bitmap>(128)
    private val failed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun keyOf(host: String): String {
        val md = MessageDigest.getInstance("MD5").digest(host.toByteArray())
        return md.joinToString("") { "%02x".format(it) }
    }

    private fun diskFile(context: Context, host: String): File =
        File(context.applicationContext.cacheDir, "favicons").apply { mkdirs() }
            .let { File(it, keyOf(host) + ".png") }

    /** 异步加载并绑定到 ImageView（tag 用于防止复用错位）。onResult 回到主线程。 */
    fun load(context: Context, url: String, imageView: ImageView, onResult: (Boolean) -> Unit = {}) {
        val host = runCatching { Uri.parse(url).host }.getOrNull()?.lowercase() ?: ""
        val scheme = runCatching { Uri.parse(url).scheme }.getOrNull()?.lowercase() ?: "https"
        imageView.tag = url
        imageView.visibility = ImageView.GONE
        if (host.isEmpty() || (scheme != "http" && scheme != "https")) {
            onResult(false)
            return
        }
        val cacheKey = "$scheme://$host"
        memory.get(cacheKey)?.let {
            imageView.setImageBitmap(it)
            imageView.visibility = ImageView.VISIBLE
            onResult(true)
            return
        }
        val app = context.applicationContext
        executor.execute {
            if (failed.contains(cacheKey)) return@execute
            val cached = diskFile(app, cacheKey)
            var bmp: Bitmap? = null
            if (cached.exists() && cached.length() > 0) {
                bmp = runCatching { BitmapFactory.decodeFile(cached.absolutePath) }.getOrNull()
            }
            if (bmp == null) {
                bmp = fetch("$scheme://$host/favicon.ico")
                if (bmp != null) {
                    runCatching {
                        cached.outputStream().use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 90, out) }
                    }
                } else {
                    failed.add(cacheKey)
                }
            }
            val result = bmp
            imageView.post {
                if (imageView.tag != url) return@post
                if (result != null) {
                    memory.put(cacheKey, result)
                    imageView.setImageBitmap(result)
                    imageView.visibility = ImageView.VISIBLE
                    onResult(true)
                } else {
                    onResult(false)
                }
            }
        }
    }

    private fun fetch(url: String): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 4000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            if (conn.responseCode !in 200..299) return null
            val bytes = conn.inputStream.use { ins ->
                val buf = ByteArray(4096)
                val out = java.io.ByteArrayOutputStream()
                var total = 0
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > 256 * 1024) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
