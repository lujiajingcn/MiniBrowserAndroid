package com.minibrowser.manager

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 书签 WebDAV 多设备同步（与桌面端 webdav-sync.js 共用远端 <base>/bookmarks.json）。
 *
 * 配置存 SharedPreferences("mb_webdav_sync")：
 *  - url / user / pass_enc（Android Keystore AES-GCM 加密后的应用密码，不落明文）
 *  - enabled / last_at / last_ok / last_message
 * 上次同步成功的书签树快照（三路合并的 base）存 filesDir/webdav-sync-base.json。
 *
 * 同步范围：只同步书签（与桌面端同口径的三路合并，删除/重命名/移动可双向传播）。
 * 触发：应用启动后延迟一次、本地书签变更后去抖 1.5 秒、设置页「立即同步」。
 */
class WebdavSyncManager private constructor(app: Application) {

    data class SyncResult(val ok: Boolean, val message: String)

    private val ctx: Context = app.applicationContext
    private val prefs = ctx.getSharedPreferences("mb_webdav_sync", Context.MODE_PRIVATE)
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pending: ScheduledFuture<*>? = null
    @Volatile private var running = false

    val url: String get() = prefs.getString("url", "") ?: ""
    val username: String get() = prefs.getString("user", "") ?: ""
    val hasPassword: Boolean get() = !(prefs.getString("pass_enc", "") ?: "").isEmpty()
    val enabled: Boolean get() = prefs.getBoolean("enabled", false)
    val lastAt: Long get() = prefs.getLong("last_at", 0L)
    val lastMessage: String get() = prefs.getString("last_message", "") ?: ""
    val lastOk: Boolean get() = prefs.getBoolean("last_ok", true)
    val syncing: Boolean get() = running

    fun statusText(): String {
        val at = lastAt
        if (at <= 0L) return "尚未同步"
        val t = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(at))
        val msg = lastMessage.ifEmpty { if (lastOk) "成功" else "失败" }
        return t + " · " + msg
    }

    /**
     * 保存配置。password 传 null 表示不改已存密码；enable 为 true 时要求地址/用户名/密码齐全。
     * 成功返回 null，失败返回错误文案。
     */
    @Synchronized
    fun setConfig(urlRaw: String, userRaw: String, password: String?, enable: Boolean): String? {
        val urlTrim = urlRaw.trim()
        if (urlTrim.isNotEmpty()) {
            val u = runCatching { java.net.URI(urlTrim) }.getOrNull()
            val scheme = u?.scheme?.lowercase(Locale.US)
            if (u == null || (scheme != "http" && scheme != "https") || u.host.isNullOrEmpty()) {
                return "WebDAV 地址必须以 http:// 或 https:// 开头，且包含主机名"
            }
        }
        val normUrl = urlTrim.trimEnd('/')
        val user = userRaw.trim().take(200)
        var enc = prefs.getString("pass_enc", "") ?: ""
        if (!password.isNullOrEmpty()) {
            val e = SecretStore.encrypt(password)
            if (e.isNullOrEmpty()) return "无法加密保存密码（系统密钥库不可用）"
            enc = e
        }
        if (enable && (normUrl.isEmpty() || user.isEmpty() || enc.isEmpty())) {
            return "请先填写 WebDAV 地址、用户名和应用密码，再开启同步"
        }
        val wasEnabled = enabled
        prefs.edit()
            .putString("url", normUrl)
            .putString("user", user)
            .putString("pass_enc", enc)
            .putBoolean("enabled", enable)
            .apply()
        if (enable && !wasEnabled) scheduleSync(500L)
        if (!enable) synchronized(this) { pending?.cancel(false); pending = null }
        return null
    }

    /** 本地书签发生变更：去抖后自动同步（同步写回本地时由 BookmarkManager 抑制通知，避免自触发循环）。 */
    fun onLocalBookmarksChanged() {
        if (!enabled) return
        scheduleSync(1500L)
    }

    /** 延迟执行一次同步（已有排队任务会被取消后重排）。 */
    fun scheduleSync(delayMs: Long) {
        if (!enabled) return
        synchronized(this) {
            pending?.cancel(false)
            pending = executor.schedule({ runSyncInternal(null) }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    /** 设置页「立即同步」：取消待执行的去抖任务并立刻同步，完成后在主线程回调。 */
    fun syncNow(callback: (SyncResult) -> Unit) {
        synchronized(this) { pending?.cancel(false); pending = null }
        executor.execute { runSyncInternal(callback) }
    }

    private fun runSyncInternal(cb: ((SyncResult) -> Unit)?) {
        if (cb == null && !enabled) return
        running = true
        val r: SyncResult = try {
            doSync()
        } catch (e: Exception) {
            SyncResult(false, "同步异常：" + (e.message ?: e.javaClass.simpleName))
        }
        running = false
        record(r)
        if (cb != null) mainHandler.post { cb.invoke(r) }
    }

    private fun record(r: SyncResult) {
        prefs.edit()
            .putLong("last_at", System.currentTimeMillis())
            .putBoolean("last_ok", r.ok)
            .putString("last_message", r.message)
            .apply()
    }

    private fun doSync(): SyncResult {
        if (!enabled) return SyncResult(false, "未开启同步")
        val u = url
        val usr = username
        if (u.isEmpty() || usr.isEmpty()) return SyncResult(false, "请先填写 WebDAV 地址和用户名")
        val enc = prefs.getString("pass_enc", "") ?: ""
        val pass = SecretStore.decrypt(enc)
            ?: return SyncResult(false, "无法解密已保存的应用密码，请在设置里重新填写")
        val client = WebdavClient(u, usr, pass)
        val bm = BookmarkManager.getInstance(ctx)
        var lastError = "远端文件并发冲突，稍后会自动重试"

        for (attempt in 0 until 3) {
            val got = client.get("bookmarks.json")
            if (!got.ok) return SyncResult(false, got.error.ifEmpty { "读取远端书签失败" })

            var remote: JSONObject? = null
            if (got.exists) {
                remote = runCatching { JSONObject(got.body) }.getOrNull()
                    ?: return SyncResult(false, "远端书签不是合法 JSON，已跳过（未覆盖）")
            }
            val local = synchronized(bm) { bm.exportRootJson() }
            val base = readBase()
            val merged = BookmarkMerge.merge(base, local, remote)

            if (merged == null) {
                if (got.exists) {
                    val del = client.delete("bookmarks.json")
                    if (!del.ok) return SyncResult(false, del.error.ifEmpty { "删除远端书签失败" })
                }
                writeBase(null)
                return SyncResult(true, "已同步")
            }

            if (!got.exists || !BookmarkMerge.sameTree(merged, remote)) {
                val put = client.put("bookmarks.json", merged.toString(), got.etag)
                if (put.conflict) {
                    lastError = "远端文件并发冲突，稍后会自动重试"
                    continue
                }
                if (!put.ok) return SyncResult(false, put.error.ifEmpty { "上传书签失败" })
            }

            var changed = false
            if (!BookmarkMerge.sameTree(merged, local)) {
                synchronized(bm) { bm.replaceFromSync(merged) }
                changed = true
            }
            writeBase(merged)
            return SyncResult(true, if (changed) "已同步，书签已更新" else "已是最新")
        }
        return SyncResult(false, lastError)
    }

    // ---------------- base 快照 ----------------

    private fun baseFile(): File = File(ctx.filesDir, "webdav-sync-base.json")

    private fun readBase(): JSONObject? = runCatching {
        val f = baseFile()
        if (!f.exists()) null else JSONObject(f.readText(Charsets.UTF_8))
    }.getOrNull()

    private fun writeBase(root: JSONObject?) {
        val f = baseFile()
        runCatching {
            if (root == null) {
                if (f.exists()) f.delete()
                return@runCatching
            }
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    // ---------------- 应用密码加密（Android Keystore AES-GCM） ----------------

    private object SecretStore {
        private const val ALIAS = "mb_webdav_sync_key"
        private const val TRANSFORM = "AES/GCM/NoPadding"

        private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

        private fun getOrCreateKey(): SecretKey {
            val ks = keyStore()
            (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            kg.init(
                KeyGenParameterSpec.Builder(
                    ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            return kg.generateKey()
        }

        fun encrypt(plain: String): String? = runCatching {
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            Base64.encodeToString(iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP)
        }.getOrNull()

        fun decrypt(enc: String): String? = runCatching {
            val parts = enc.split(":")
            if (parts.size != 2) return@runCatching null
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ct = Base64.decode(parts[1], Base64.NO_WRAP)
            val key = keyStore().getKey(ALIAS, null) as? SecretKey ?: return@runCatching null
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrNull()
    }

    companion object {
        @Volatile
        private var inst: WebdavSyncManager? = null

        fun getInstance(app: Application): WebdavSyncManager =
            inst ?: synchronized(this) {
                inst ?: WebdavSyncManager(app).also { inst = it }
            }

        /** 供 BookmarkManager 在未初始化时安全调用（应用启动时 MiniBrowserApp 已初始化）。 */
        fun peek(): WebdavSyncManager? = inst
    }
}
