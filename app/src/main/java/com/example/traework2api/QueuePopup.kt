package com.example.traework2api

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast

/**
 * 屏幕底部的排队弹窗（悬浮窗）：自动消失的一行提示「上游排队中，前面还有 N 个」。
 *
 * 为什么不是 Toast：部分 ROM 会把后台 Toast 直接吞掉，也没有"同一时刻只留一条、重新计时"的
 * 控制；用 [WindowManager] 的 TYPE_APPLICATION_OVERLAY 窗口（与 [FloatingTag] 同一套悬浮窗
 * 权限）可以反复刷新同一块弹窗、4 秒后自动消失，不进入任何聊天记录。
 * 未授予悬浮窗权限时退化为普通 Toast（至少能在 App 内看到）。
 */
object QueuePopup {
    private const val TAG = "QueuePopup"

    /** 一条提示停留多久自动消失。相邻两次刷新间隔 15 秒，所以不会一直挂在屏幕上。 */
    private const val AUTO_HIDE_MS = 4_000L

    /** 弹窗离屏幕底边的距离（dp）：避开手势导航条和 App 底部页签栏。 */
    private const val BOTTOM_OFFSET_DP = 110

    private val main = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var view: TextView? = null
    private val hideTask = Runnable { hideNow() }

    /** 任何线程都可调用；多次调用会更新文字并从当前时刻重新倒计时 4 秒。 */
    fun show(ctx: Context, text: String) {
        val app = ctx.applicationContext
        if (Looper.myLooper() == Looper.getMainLooper()) showOnMain(app, text)
        else main.post { showOnMain(app, text) }
    }

    fun hide() {
        if (Looper.myLooper() == Looper.getMainLooper()) hideNow()
        else main.post { hideNow() }
    }

    private fun showOnMain(app: Context, text: String) {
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
            maxLines = 1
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