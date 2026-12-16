package com.example.traework2api

import android.app.ActivityManager
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast

/**
 * 屏幕底部排队弹窗（悬浮窗，App 外显示）：一行「上游排队中，前面还有 N 个」，
 * 每次出现 2 秒后自动消失；App 内（TraeWork 在前台）不弹。
 *
 * 全局节奏：同一时刻只保留一条弹窗，所有排队请求在 [entries] 里合并成一条显示（多个请求时
 * 显示数量 + 最前名次）；只要有请求在排队，从第一条开始每 20 秒弹一次最新的合并名次。
 *
 * 用 [WindowManager] 的 TYPE_APPLICATION_OVERLAY 窗口（与 [FloatingTag] 同一套悬浮窗权限）
 * 而不是 Toast：部分 ROM 会吞后台 Toast，且重复调用 Toast 会排队堆叠而不是复用同一条。
 * 未授予悬浮窗权限时退化为普通 Toast。
 */
object QueuePopup {
    private const val TAG = "QueuePopup"

    /** 全局刷新节奏：每 20 秒弹一次最新合并名次（从首次入队立刻弹的第一条开始算）。 */
    internal const val SHOW_INTERVAL_MS = 20_000L

    /** 每次弹出停留 2 秒后自动消失。 */
    internal const val AUTO_HIDE_MS = 2_000L

    /** 弹窗离屏幕底边的距离（dp）：避开手势导航条。 */
    private const val BOTTOM_OFFSET_DP = 110

    private val main = Handler(Looper.getMainLooper())
    /** 正在排队的请求：key = 某次请求的令牌，value = 前面还排着多少个。只在主线程读写。 */
    private val entries = HashMap<Any, Int>()
    /** 是否已经弹过第一条（队列清空后重置，下次入队重新"首次立刻"）。 */
    private var hasShown = false
    private var lastShownAt = 0L
    private var tickScheduled = false
    private var appCtx: Context? = null

    private var wm: WindowManager? = null
    private var view: TextView? = null

    private val hideTask = Runnable { hideNow() }
    private val tickTask = object : Runnable {
        override fun run() {
            tickScheduled = false
            if (entries.isEmpty()) return
            val now = SystemClock.uptimeMillis()
            if (!hasShown || now - lastShownAt >= SHOW_INTERVAL_MS) showNow(now)
            ensureTick(now)
        }
    }

    /** 某个请求被上游排进队列 / 名次变化（后台线程可调）。 */
    fun update(ctx: Context, key: Any, ahead: Int) {
        val app = ctx.applicationContext
        onMain {
            appCtx = app
            entries[key] = ahead
            val now = SystemClock.uptimeMillis()
            if (!hasShown || now - lastShownAt >= SHOW_INTERVAL_MS) showNow(now)
            // 弹窗正在显示时名次变了：文字跟着刷新（还是同一条弹窗，不新开）
            view?.text = mergedText(entries.size, entries.values.min())
            ensureTick(now)
        }
    }

    /** 某个请求结束（正常出正文 / 出错 / 断开）或离开队列：从合并列表里移除。 */
    fun remove(key: Any) {
        onMain {
            entries.remove(key)
            if (entries.isEmpty()) {
                hasShown = false
                main.removeCallbacks(tickTask)
                tickScheduled = false
                hideNow()
            } else {
                // 多个请求中有一个先离开队列时，弹窗里的「N 个请求」也要立刻跟着减。
                view?.text = mergedText(entries.size, entries.values.min())
            }
        }
    }

    /** 网关停止时全部清空并收起弹窗。 */
    fun hide() {
        onMain {
            entries.clear()
            hasShown = false
            main.removeCallbacks(tickTask)
            tickScheduled = false
            hideNow()
        }
    }

    /** 合并文案：单个请求只报名次；多个请求合并成一条，显示数量 + 最前名次。 */
    internal fun mergedText(count: Int, minAhead: Int): String =
        if (count <= 1) "上游排队中，前面还有 $minAhead 个"
        else "上游排队中，$count 个请求，最前还有 $minAhead 个"

    internal fun selfCheck() {
        check(SHOW_INTERVAL_MS == 20_000L) { "自检失败：排队弹窗刷新间隔应为 20 秒" }
        check(AUTO_HIDE_MS == 2_000L) { "自检失败：排队弹窗每次应只显示 2 秒" }
        check(mergedText(1, 1830) == "上游排队中，前面还有 1830 个") { "自检失败：单请求排队文案不对" }
        check(mergedText(2, 1830) == "上游排队中，2 个请求，最前还有 1830 个") {
            "自检失败：多请求合并文案不对"
        }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private fun ensureTick(now: Long) {
        if (entries.isEmpty() || tickScheduled) return
        val delay = (lastShownAt + SHOW_INTERVAL_MS - now).coerceAtLeast(0L)
        main.removeCallbacks(tickTask)
        main.postDelayed(tickTask, delay)
        tickScheduled = true
    }

    private fun showNow(now: Long) {
        hasShown = true
        lastShownAt = now
        val app = appCtx ?: return
        // 用户要求"在 App 外显示"：TraeWork 自己在前台时跳过本次（节拍照常走，切出去后下个节拍再弹）。
        if (isOwnAppForeground(app)) {
            android.util.Log.i(TAG, "排队中，但 TraeWork 在前台，跳过本次弹窗")
            return
        }
        val text = mergedText(entries.size, entries.values.min())
        android.util.Log.i(TAG, "弹出排队弹窗：$text")
        showPopup(app, text)
    }

    private fun showPopup(app: Context, text: String) {
        val existing = view
        if (existing != null) {
            existing.text = text
            main.removeCallbacks(hideTask)
            main.postDelayed(hideTask, AUTO_HIDE_MS)
            return
        }
        if (!canDrawOverlays(app)) {
            Toast.makeText(app, text, Toast.LENGTH_SHORT).show()
            return
        }
        val manager = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (manager == null) {
            Toast.makeText(app, text, Toast.LENGTH_SHORT).show()
            return
        }
        val d = app.resources.displayMetrics.density
        val v = TextView(app).apply {
            setText(text)
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            // 多请求合并时文案更长：限制最大宽度并允许折成两行，避免横向超出屏幕被裁掉
            maxWidth = (app.resources.displayMetrics.widthPixels - (40 * d).toInt())
                .coerceAtLeast((200 * d).toInt())
            maxLines = 2
            setPadding((22 * d).toInt(), (12 * d).toInt(), (22 * d).toInt(), (12 * d).toInt())
            setTextColor(if (AppStyle.isNight) 0xF2FFFFFF.toInt() else 0xE61C2026.toInt())
            background = pillBackground((26 * d).toInt())
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (BOTTOM_OFFSET_DP * d).toInt()
        }
        runCatching { manager.addView(v, lp) }.onFailure {
            android.util.Log.w(TAG, "addView 失败: ${it.javaClass.simpleName}: ${it.message}")
            Toast.makeText(app, text, Toast.LENGTH_SHORT).show()
            return
        }
        wm = manager
        view = v
        main.removeCallbacks(hideTask)
        main.postDelayed(hideTask, AUTO_HIDE_MS)
    }

    private fun hideNow() {
        main.removeCallbacks(hideTask)
        val v = view
        runCatching { v?.let { wm?.removeView(it) } }
        view = null
        wm = null
    }

    private fun isOwnAppForeground(app: Context): Boolean {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        // ⚠️ 不能用 importance <= IMPORTANCE_VISIBLE：前台服务进程的 importance 是
        // IMPORTANCE_FOREGROUND_SERVICE(125)，也小于 VISIBLE(200)，会误判成"App 在前台"
        // 导致切到桌面后永远不弹。这里只认界面真的在前台/可见（100 或 200）。
        return info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
            info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
    }

    private fun pillBackground(radiusPx: Int): LayerDrawable {
        val night = AppStyle.isNight
        val bg = GradientDrawable().apply {
            setColor(if (night) 0xF21C2026.toInt() else 0xF5FFFFFF.toInt())
            cornerRadius = radiusPx.toFloat()
        }
        val stroke = GradientDrawable().apply {
            setColor(0x00000000)
            cornerRadius = radiusPx.toFloat()
            setStroke(1, if (night) 0x33FFFFFF else 0x1F000000)
        }
        return LayerDrawable(arrayOf(bg, stroke))
    }

    private fun canDrawOverlays(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) android.provider.Settings.canDrawOverlays(ctx) else true
}