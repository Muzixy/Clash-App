package com.muzixy.clash

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * A-U2 应用内更新：下载 GitHub Release 的 APK 资产到私有目录，
 * 边下载边计算 SHA-256（优先与 `${url}.sha256` sidecar 比对），
 * 完成后通过 FileProvider 拉起系统安装器。
 *
 * 状态通过 [notify] 回调 JSON 字符串：
 * { stage, downloaded, total, percent, error? }
 * stage ∈ idle | downloading | verifying | installing | success | error
 * MainActivity 负责把该 JSON 转成 `clash-apk-update` WebView 事件；
 * 前端同时可通过 consumeApkUpdateState() 轮询兜底。
 */
class ApkUpdateManager(
    private val context: Context,
    private val notify: (String) -> Unit,
) {
    /** 一次下载任务的可取消句柄：取消后旧线程不会再发布任何状态。 */
    private class Run {
        @Volatile var cancelled = false
        @Volatile var connection: HttpURLConnection? = null
        @Volatile var thread: Thread? = null
    }

    private class CancelledException : Exception()

    @Volatile private var current: Run? = null
    @Volatile private var lastState: JSONObject? = null
    @Volatile private var lastTarget: File? = null

    fun start(url: String) {
        val clean = url.trim()
        if (clean.isEmpty()) {
            publish(state("error", error = "更新下载地址为空"))
            return
        }
        if (!clean.startsWith("https://")) {
            publish(state("error", error = "仅支持 https 下载地址"))
            return
        }
        if (current != null) {
            publish(currentState())
            return
        }
        val run = Run()
        current = run
        publish(state("downloading", downloaded = 0, total = null, percent = 0))
        val thread = Thread({ download(clean, run) }, "clash-apk-update")
        run.thread = thread
        thread.start()
    }

    /** 用户取消下载：立即关掉连接并发布 idle；下载线程随后清理残留文件，不再广播旧状态。 */
    @Synchronized
    fun cancel() {
        val run = current ?: return
        run.cancelled = true
        current = null
        lastTarget?.delete()
        publishLocked(state("idle"))
        run.connection?.disconnect()
        run.thread?.interrupt()
    }

    /** 供前端轮询的最近一次状态快照（JSON 字符串，无状态时为空串）。 */
    fun stateJson(): String = lastState?.toString() ?: ""

    private fun download(url: String, run: Run) {
        var target: File? = null
        try {
            val dir = File(context.filesDir, "apk-update").apply { mkdirs() }
            val file = File(dir, "clash-update.apk")
            target = file
            lastTarget = file
            if (!file.delete() && file.exists()) throw IOException("无法清理旧的更新包")

            val connection = URL(url).openConnection() as HttpURLConnection
            run.connection = connection
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.instanceFollowRedirects = true
            try {
                connection.connect()
                ensureActive(run)
                if (connection.responseCode !in 200..299) {
                    throw IOException("下载失败：HTTP ${connection.responseCode}")
                }
                val total = connection.contentLengthLong
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                var lastPercent = -1
                connection.inputStream.use { input ->
                    FileOutputStream(file).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            ensureActive(run)
                            output.write(buffer, 0, count)
                            digest.update(buffer, 0, count)
                            downloaded += count
                            val percent = if (total > 0) ((downloaded * 100) / total).toInt() else -1
                            if (percent >= 0 && percent != lastPercent) {
                                lastPercent = percent
                                publishRun(run, state("downloading", downloaded, total, percent))
                            }
                        }
                    }
                }
                ensureActive(run)
                val localSha = digest.digest().joinToString("") { "%02x".format(it) }
                publishRun(run, state("verifying", downloaded, total, 100))
                val sidecar = fetchSidecarSha256(url)
                ensureActive(run)
                if (sidecar != null && !sidecar.equals(localSha, ignoreCase = true)) {
                    file.delete()
                    throw IOException("SHA-256 校验失败，已删除下载的更新包")
                }
                publishRun(run, state("installing", downloaded, total, 100))
                ensureActive(run)
                install(file)
                publishRun(run, state("success", downloaded, total, 100))
            } finally {
                connection.disconnect()
            }
        } catch (error: Exception) {
            target?.delete()
            if (error !is CancelledException && !run.cancelled) {
                publishRun(run, state("error", error = error.message ?: "更新下载失败"))
            }
        } finally {
            run.connection = null
            if (current === run) current = null
        }
    }

    private fun ensureActive(run: Run) {
        if (run.cancelled) throw CancelledException()
    }

    /** GitHub Release 通常随包提供 `${asset}.sha256` sidecar；缺失时跳过校验（安装器仍会校验签名）。 */
    private fun fetchSidecarSha256(url: String): String? {
        return try {
            val connection = URL("$url.sha256").openConnection() as HttpURLConnection
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            try {
                if (connection.responseCode !in 200..299) return null
                val text = connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                // 常见格式："<hex>  <filename>" 或纯 hex
                val hex = text.trim().split(Regex("\\s+")).firstOrNull { it.matches(Regex("[0-9a-fA-F]{64}")) }
                hex
            } finally {
                connection.disconnect()
            }
        } catch (error: Exception) {
            null
        }
    }

    private fun install(apk: File) {
        if (!apk.exists() || apk.length() == 0L) throw IOException("更新包不存在或为空")
        val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    private fun state(stage: String, downloaded: Long = 0, total: Long? = null, percent: Int = -1, error: String? = null): JSONObject {
        val json = JSONObject()
        json.put("stage", stage)
        json.put("downloaded", downloaded)
        if (total != null && total > 0) json.put("total", total)
        json.put("percent", percent)
        if (!error.isNullOrEmpty()) json.put("error", error)
        return json
    }

    private fun currentState(): JSONObject =
        lastState ?: state("idle")

    @Synchronized
    private fun publish(value: JSONObject) = publishLocked(value)

    /** 下载线程发布状态：与 [cancel] 共用同一把锁，取消之后旧线程的状态一律丢弃。 */
    @Synchronized
    private fun publishRun(run: Run, value: JSONObject) {
        if (run.cancelled) return
        publishLocked(value)
    }

    private fun publishLocked(value: JSONObject) {
        lastState = value
        notify(value.toString())
    }
}
