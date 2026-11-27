package com.example.traework2api

import android.content.Context
import android.os.Build
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 版本检查（方案 C：只检查 + 跳转，**不下载、不安装**）。
 *
 * 为什么不做应用内安装：
 *  - 那要 `REQUEST_INSTALL_PACKAGES` + FileProvider + 固定的 release 签名；
 *    本项目 release 走 debug 签名，换台机器打包就会 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，
 *    升级只能卸载重装 —— 代价远大于"多一次手动安装"。
 *  - APK 挂在 GitHub Release 资产里，用户点过去自己下即可。
 *
 * 网络失败一律返回 null，由调用方决定是静默（自动检查）还是提示（手动检查）。
 * `check()` 是**同步**的，必须在子线程调用。
 */
object UpdateChecker {
    private const val PREFS = "traework2api_prefs"
    private const val KEY_SKIPPED = "update_skipped_versions"

    /** GitHub 最新 release 的 API；未认证额度 60 次/小时/IP，本 App 每天最多 1 次，够用。 */
    private const val API_LATEST =
        "https://api.github.com/repos/jiunianyyds/traework2api-android/releases/latest"

    /** 兜底跳转页：API 里拿不到 html_url 时用它。 */
    const val RELEASES_PAGE = "https://github.com/jiunianyyds/traework2api-android/releases"

    /** QQ 群号（群文件里放 APK）。 */
    const val QQ_GROUP = "1129963841"

    data class Info(val tag: String, val notes: String, val pageUrl: String)

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    /** 本地 versionName，读不到返回 "-"。 */
    fun localVersionName(ctx: Context): String = runCatching {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
    }.getOrNull() ?: "-"

    /**
     * 本地 versionCode。
     *
     * ⚠️ `longVersionCode` 是 API 28+，minSdk 24 必须分支。
     * ⚠️ 不要试图用 `BuildConfig.VERSION_CODE`：AGP 8 默认关闭 buildConfig，本项目没开。
     */
    fun localVersionCode(ctx: Context): Long = runCatching {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode
        else @Suppress("DEPRECATION") pi.versionCode.toLong()
    }.getOrDefault(0L)

    /** `"v0.4.43"` / `"0.4.43"` → `[0, 4, 43]`；非数字段直接丢弃，最多 4 段。 */
    fun parseVersion(raw: String): List<Int> =
        raw.trim().removePrefix("v").removePrefix("V")
            .split('.', '-', ' ')
            .mapNotNull { it.toIntOrNull() }
            .take(4)

    /**
     * 逐段比较，缺段按 0 补。返回 > 0 表示 [a] 更新。
     *
     * 为什么不用字符串比：`"0.4.100" < "0.4.42"` 在字典序里成立，会把新版本判成旧的。
     */
    fun compareVersion(a: String, b: String): Int {
        val x = parseVersion(a)
        val y = parseVersion(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = (x.getOrNull(i) ?: 0) - (y.getOrNull(i) ?: 0)
            if (d != 0) return d
        }
        return 0
    }

    /** 请求最新 release；断网 / 超时 / 非 2xx / 解析失败一律 null。**同步，放子线程**。 */
    fun check(): Info? = runCatching<Info?> {
        val req = Request.Builder()
            .url(API_LATEST)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "TraeWork2API-Android")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            val body = resp.body?.string() ?: return@runCatching null
            val o = JSONObject(body)
            val tag = o.optString("tag_name", "").trim()
            if (tag.isEmpty()) return@runCatching null
            Info(
                tag = tag,
                notes = o.optString("body", "").trim(),
                pageUrl = o.optString("html_url", "").ifBlank { RELEASES_PAGE },
            )
        }
    }.getOrNull()

    /** 该版本是否已被「不再提示（仅跳过此版本）」标记过。 */
    fun isSkipped(ctx: Context, tag: String): Boolean =
        skippedSet(ctx).contains(normalize(tag))

    /** 只跳过**这一个版本**；出现更高版本时 `isSkipped` 自然为 false。 */
    fun markSkipped(ctx: Context, tag: String) {
        val set = skippedSet(ctx).toMutableSet()
        set.add(normalize(tag))
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putStringSet(KEY_SKIPPED, set).apply()
    }

    /** 归一化成 `0.4.43` 这种形式存盘，避免 `v0.4.43` / `0.4.43` 被当成两个版本。 */
    private fun normalize(tag: String) = parseVersion(tag).joinToString(".")

    private fun skippedSet(ctx: Context): Set<String> =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_SKIPPED, emptySet())?.toSet() ?: emptySet()

    /** 启动期自检：比较逻辑写反会让"有新版却永远不提示"，比崩溃更难发现。 */
    fun selfCheck() {
        check(compareVersion("0.4.100", "0.4.42") > 0) {
            "自检失败：版本比较 0.4.100 应大于 0.4.42"
        }
        check(compareVersion("0.4.42", "0.4.42") == 0) {
            "自检失败：同版本应相等"
        }
        check(compareVersion("v0.4.43", "0.4.42") > 0) {
            "自检失败：v 前缀应被忽略"
        }
    }
}
