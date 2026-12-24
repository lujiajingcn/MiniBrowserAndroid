package com.minibrowser.manager

import android.util.Base64
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 书签同步用的最小 WebDAV 客户端。
 *
 * Android 的 HttpURLConnection 只允许标准方法（GET/PUT/DELETE 等），不支持 PROPFIND/MKCOL；
 * 书签同步只需要读写固定文件 bookmarks.json，不需要列目录，所以刚好够用。
 * 远端目录由桌面端或用户在云端预先创建（坚果云等也可在网页端建目录）。
 */
class WebdavClient(
    baseUrl: String,
    username: String,
    password: String,
    private val timeoutMs: Int = 20000
) {
    data class Resp(
        val ok: Boolean,
        val exists: Boolean = false,
        val body: String = "",
        val etag: String = "",
        val status: Int = 0,
        val conflict: Boolean = false,
        val error: String = ""
    )

    private val base = baseUrl.trim().trimEnd('/')
    private val auth: String = "Basic " + Base64.encodeToString(
        (username + ":" + password).toByteArray(Charsets.UTF_8), Base64.NO_WRAP
    )

    private fun open(method: String, path: String): HttpURLConnection {
        val conn = URL(base + "/" + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("Authorization", auth)
        conn.setRequestProperty("Accept", "*/*")
        return conn
    }

    private fun authError(status: Int): String = when (status) {
        401 -> "WebDAV 认证失败（HTTP 401），请检查用户名和应用密码"
        403 -> "WebDAV 拒绝访问（HTTP 403），请检查目录权限"
        else -> "WebDAV 请求失败：HTTP " + status
    }

    private fun netError(e: Exception): String = "网络请求失败：" + (e.message ?: e.javaClass.simpleName)

    /** 读取文件；404 视为远端还没有书签文件（exists=false, ok=true）。 */
    fun get(path: String): Resp {
        var conn: HttpURLConnection? = null
        return try {
            conn = open("GET", path)
            val code = conn.responseCode
            when {
                code == 200 -> {
                    val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    Resp(ok = true, exists = true, body = text, etag = conn.getHeaderField("ETag") ?: "", status = code)
                }
                code == 404 -> Resp(ok = true, exists = false, status = code)
                code == 401 || code == 403 -> Resp(ok = false, status = code, error = authError(code))
                else -> Resp(ok = false, status = code, error = "读取失败：HTTP " + code)
            }
        } catch (e: Exception) {
            Resp(ok = false, error = netError(e))
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** 上传文件；带 If-Match 时若远端已被其他设备修改返回 conflict=true，由调用方重新拉取合并。 */
    fun put(path: String, body: String, ifMatch: String = ""): Resp {
        var conn: HttpURLConnection? = null
        return try {
            conn = open("PUT", path)
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (ifMatch.isNotEmpty()) conn.setRequestProperty("If-Match", ifMatch)
            val bytes = body.toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            when {
                code == 200 || code == 201 || code == 204 ->
                    Resp(ok = true, status = code, etag = conn.getHeaderField("ETag") ?: "")
                code == 412 -> Resp(ok = false, status = code, conflict = true, error = "远端文件已被其他设备修改")
                code == 401 || code == 403 -> Resp(ok = false, status = code, error = authError(code))
                code == 409 -> Resp(ok = false, status = code, error = "远端目录不存在，请先在云端创建同步目录")
                code == 507 -> Resp(ok = false, status = code, error = "云端空间不足或超出配额（HTTP 507）")
                else -> Resp(ok = false, status = code, error = "上传失败：HTTP " + code)
            }
        } catch (e: IOException) {
            Resp(ok = false, error = netError(e))
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    fun delete(path: String): Resp {
        var conn: HttpURLConnection? = null
        return try {
            conn = open("DELETE", path)
            val code = conn.responseCode
            when {
                code == 200 || code == 204 || code == 404 -> Resp(ok = true, status = code)
                code == 401 || code == 403 -> Resp(ok = false, status = code, error = authError(code))
                else -> Resp(ok = false, status = code, error = "删除远端文件失败：HTTP " + code)
            }
        } catch (e: Exception) {
            Resp(ok = false, error = netError(e))
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
