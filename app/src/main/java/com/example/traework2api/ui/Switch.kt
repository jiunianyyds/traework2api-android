package com.example.traework2api.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/**
 * 开关：Material 3 形态的短胶囊轨道 + 圆滑块，零外部依赖、纯自绘。
 *
 * 不用官方 `MaterialSwitch`：它连带 AndroidX 整套传递依赖，Debug APK 从 1.7 MB 涨到 7.4 MB。
 * 形态：46×26dp 轨道，关闭 16dp 滑块 / 开启 20dp 滑块，开启态为主色实底 + 白色圆钮（不带对勾）。
 * 点击切换 180ms 滑动，按下时滑块横向轻微拉长；颜色走 App 语义色。
 */
class Switch(
    context: Context,
    initialState: Boolean,
    private val onChange: (Boolean) -> Unit,
) : View(context) {

    private var checked = initialState
    private var progress = if (checked) 1f else 0f
    private var press = 0f
    private var animator: ValueAnimator? = null
    private var pressAnimator: ValueAnimator? = null

    /** 一次切换滑动真正播放完毕时回调（系统关闭动画时立即回调；被再次点击取消则不回调）。 */
    var onAnimationSettled: (() -> Unit)? = null

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackRect = RectF()
    private val thumbRect = RectF()

    init {
        isClickable = true
        isFocusable = true
        updateContentDescription()
        Motion.installPressFeedback(this)
        setOnClickListener {
            checked = !checked
            updateContentDescription()
            animateTo(checked)
            onChange(checked)
        }
    }

    private fun updateContentDescription() {
        contentDescription = if (checked) "已开启，点击关闭" else "已关闭，点击开启"
    }

    private fun animateTo(on: Boolean) {
        animator?.cancel()
        val target = if (on) 1f else 0f
        if (!Motion.animationsEnabled(context)) {
            progress = target
            invalidate()
            onAnimationSettled?.invoke()
            return
        }
        val next = ValueAnimator.ofFloat(progress, target).apply {
            duration = 180L
            interpolator = Motion.ease()
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
        }
        next.addListener(object : AnimatorListenerAdapter() {
            private var canceled = false
            override fun onAnimationCancel(animation: Animator) { canceled = true }
            override fun onAnimationEnd(animation: Animator) {
                if (animation === animator) animator = null
                if (!canceled) onAnimationSettled?.invoke()
            }
        })
        animator = next
        next.start()
    }

    override fun setPressed(pressed: Boolean) {
        super.setPressed(pressed)
        pressAnimator?.cancel()
        if (!Motion.animationsEnabled(context)) {
            press = 0f
            invalidate()
            return
        }
        pressAnimator = ValueAnimator.ofFloat(press, if (pressed) 1f else 0f).apply {
            duration = if (pressed) 70L else 120L
            interpolator = Motion.ease()
            addUpdateListener {
                press = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // 触摸目标 48dp，轨道 46×26dp 居中画在里面。
        setMeasuredDimension(
            resolveSize(dp(48f).toInt(), widthMeasureSpec),
            resolveSize(dp(48f).toInt(), heightMeasureSpec),
        )
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        pressAnimator?.cancel()
        pressAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val p = progress.coerceIn(0f, 1f)
        val pressAmount = press.coerceIn(0f, 1f)
        val trackW = dp(46f)
        val trackH = dp(26f)
        val left = (width - trackW) / 2f
        val top = (height - trackH) / 2f
        val right = left + trackW
        val radius = trackH / 2f
        trackRect.set(left, top, right, top + trackH)

        // 关闭：透明底 + 灰色描边；开启：主色实底。
        fillPaint.color = lerpColor(Color.TRANSPARENT, Tokens.color("primary"), p)
        canvas.drawRoundRect(trackRect, radius, radius, fillPaint)

        val outlineAlpha = ((1f - p) * 255f).toInt()
        if (outlineAlpha > 0) {
            strokePaint.strokeWidth = dp(1.5f)
            strokePaint.color = withAlpha(Tokens.color("outline"), outlineAlpha)
            canvas.drawRoundRect(trackRect, radius, radius, strokePaint)
        }

        // 滑块：关闭 16dp、开启 20dp，从左侧滑到右侧；按下时横向拉长 4dp。
        val offR = dp(8f)
        val onR = dp(10f)
        val thumbR = thumbRadiusAt(p, offR, onR)
        val halfW = thumbHalfWidthAt(thumbR, dp(2f) * pressAmount)
        val startCx = left + dp(3f) + offR
        val endCx = right - dp(3f) - onR
        val cx = startCx + (endCx - startCx) * p
        val cy = top + trackH / 2f
        thumbPaint.color = lerpColor(Tokens.color("outline"), Tokens.color("on_primary"), p)
        thumbRect.set(cx - halfW, cy - thumbR, cx + halfW, cy + thumbR)
        canvas.drawRoundRect(thumbRect, thumbR, thumbR, thumbPaint)
    }

    private fun dp(value: Float): Float = Tokens.dimen(context, value).toFloat()

    companion object {
        /** 滑块半径：关闭态 [offR] → 开启态 [onR]（Material 3 规定开启时滑块更大）。 */
        internal fun thumbRadiusAt(p: Float, offR: Float, onR: Float): Float = offR + (onR - offR) * p

        /** 按下时的横向额外半径；松手回 0 恢复正圆。 */
        internal fun thumbHalfWidthAt(thumbR: Float, stretch: Float): Float = thumbR + stretch

        internal fun lerpColor(from: Int, to: Int, t: Float): Int = Color.argb(
            (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * t).toInt(),
            (Color.red(from) + (Color.red(to) - Color.red(from)) * t).toInt(),
            (Color.green(from) + (Color.green(to) - Color.green(from)) * t).toInt(),
            (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).toInt(),
        )

        private fun withAlpha(color: Int, alpha: Int): Int =
            Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

        /** 启动自检：插值两端必须落在终值上，否则开关会画成"半开"或大小异常。 */
        fun selfCheck() {
            check(thumbRadiusAt(0f, 8f, 10f) == 8f && thumbRadiusAt(1f, 8f, 10f) == 10f) {
                "滑块半径插值两端不等于终值"
            }
            check(thumbHalfWidthAt(10f, 0f) == 10f && thumbHalfWidthAt(10f, 2f) == 12f) {
                "按下拉伸宽度计算不正确"
            }
            val a = Color.argb(0, 10, 20, 30)
            val b = Color.argb(255, 200, 100, 50)
            check(lerpColor(a, b, 0f) == a && lerpColor(a, b, 1f) == b) {
                "颜色插值两端不等于终值"
            }
        }
    }
}