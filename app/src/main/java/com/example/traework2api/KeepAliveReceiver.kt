package com.example.traework2api

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log

/**
 * 进程外唤醒闹钟 —— 服务被厂商清理后能**自己回来**的那一层。
 *
 * ## 为什么要有独立 receiver
 *
 * AlarmManager 的闹钟由 system_server 持有，不会随 App 进程死亡而消失（原生/模拟器实测
 * `kill -9` 后闹钟仍在，且 `START_STICKY` 会让系统重建服务）。但厂商清理（如 ColorOS 的
 * `FastClear`）可能同时取消闹钟、并让服务不再被重建，此时进程死了就再没有东西把它叫回来。
 * 把闹钟的接收方做成独立的 [KeepAliveReceiver]（而不是 [GatewayService] 自己），
 * 系统到点仍会拉起 App 进程投递这条广播，由它来重新启动前台服务。
 *
 * 真机实测日志（2026-12-14，一加 PLR110 / Android 17）：
 *
 * ```
 * am_kill : [0,17691,com.example.traework2api,200,200,o-kill(4013) … FastClear[4013]]
 * am_proc_died: [0,17691,com.example.traework2api,200,4]
 * ```
 *
 * ## 与看门狗的关系
 *
 * **并联，不是替代**。两者周期都是 15 分钟、独立计时（request code 不同），互不覆盖。
 *
 * ## 只在"用户希望它跑"时才拉起
 *
 * 每次触发先查 [GatewayService.shouldRun]：用户手动停止过就什么都不做，
 * 否则会出现"我都关了它怎么又自己开了"。
 *
 * ## 后台启动被拦时
 *
 * Android 12+ 从后台启动前台服务受限制（没有豁免时抛 `ForegroundServiceStartNotAllowedException`）。
 * 被拦时只记日志（含异常类名与 message），下一轮 15 分钟后再试 —— 不做短间隔重试：
 * 被拦说明当时没有豁免，几秒后重试同样会被拦，只会变成耗电的唤醒风暴（MuMu 实测连续被拒）。
 */
class KeepAliveReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "KeepAliveReceiver"

        /** 闹钟 request code。与 [GatewayService] 内的看门狗用不同的号，两者互不覆盖。 */
        private const val REQUEST = 8802

        /**
         * 唤醒周期：15 分钟。
         *
         * 不排更短的原因：Android 对 `setExactAndAllowWhileIdle` 有频率限制
         * （Doze 下约每 9 分钟才允许一次），排得更密只会被系统丢弃或推迟。
         */
        private const val INTERVAL_MS = 15 * 60_000L

        const val ACTION_TICK = "com.example.traework2api.KEEPALIVE_TICK"

        /**
         * 挂上（或续挂）唤醒闹钟。**幂等** —— 用 `FLAG_UPDATE_CURRENT` 覆盖同一个 PendingIntent。
         *
         * 可从任意上下文调用（Activity / Service / Receiver），因为它不依赖服务的存活。
         */
        fun schedule(ctx: Context) {
            runCatching {
                val app = ctx.applicationContext
                val am = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val pi = pendingIntent(app)
                val at = SystemClock.elapsedRealtime() + INTERVAL_MS
                // 精确闹钟在 Android 12+ 需用户授权（SCHEDULE_EXACT_ALARM / USE_EXACT_ALARM）。
                // 没授权时退到 setAndAllowWhileIdle —— Doze 下可能被推迟，但**仍能穿透 Doze**，
                // 比 set() 强得多。
                val canExact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
                if (canExact) {
                    runCatching {
                        am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
                    }.onFailure {
                        Log.w(TAG, "精确闹钟失败，退化 setAndAllowWhileIdle: ${it.message}")
                        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
                    }
                } else {
                    Log.w(TAG, "精确闹钟未授权，退化为 setAndAllowWhileIdle（Doze 下可能延迟）")
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
                }
            }.onFailure { Log.w(TAG, "挂唤醒闹钟失败: ${it.javaClass.simpleName}: ${it.message}") }
        }

        /** 用户主动停止时撤掉，避免 15 分钟后被莫名拉起来。 */
        fun cancel(ctx: Context) {
            runCatching {
                val app = ctx.applicationContext
                val am = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                am.cancel(pendingIntent(app))
            }.onFailure { Log.w(TAG, "取消唤醒闹钟失败", it) }
        }

        /**
         * 自检：把两条"必须成立"的约定钉住。
         *
         * 不测真实的 AlarmManager（要真机、且会污染用户的闹钟表），
         * 只钉**代码层面**容易改错的点：
         *
         *  1. 闹钟 request code 不能与 [GatewayService] 的看门狗撞号 ——
         *     撞了会互相覆盖，表现为"只有一个兜底生效"，极难排查。
         *  2. 周期必须是 15 分钟级（不能排得比 Doze 允许的更密，那会被系统丢弃）。
         */
        fun selfCheck() {
            check(REQUEST != 8789) {
                "自检失败：唤醒闹钟的 request code 不能与 GatewayService 的看门狗(8789)撞号"
            }
            check(INTERVAL_MS >= 9 * 60_000L) {
                "自检失败：唤醒周期不能短于 9 分钟（Doze 下 setExactAndAllowWhileIdle 的允许间隔）"
            }
            check(ACTION_TICK == "com.example.traework2api.KEEPALIVE_TICK") {
                "自检失败：ACTION 必须与 AndroidManifest 里 receiver 的 intent-filter 一致"
            }
        }

        private fun pendingIntent(app: Context): PendingIntent {
            val i = Intent(app, KeepAliveReceiver::class.java).setAction(ACTION_TICK)
            return PendingIntent.getBroadcast(
                app, REQUEST, i,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_TICK) return
        val app = context.applicationContext

        // 用户手动停止过 → 不再续命，也不重排闹钟。
        if (!GatewayService.shouldRun(app)) {
            Log.i(TAG, "唤醒闹钟触发，但用户已停止服务 → 不拉起")
            return
        }

        if (GatewayService.running || Gateway.isRunning) {
            // 还活着：只续挂下一轮（服务自己也会续，这里做双保险）。
            Log.i(TAG, "唤醒闹钟触发，网关运行中 → 续挂")
            schedule(app)
            return
        }

        Log.i(TAG, "唤醒闹钟触发，网关不在运行 → 拉起")
        // 带 ACTION_KEEPALIVE：onStartCommand 对带 action 的闹钟唤醒会先校验 shouldRun，
        // 防止"用户刚点停止、在途闹钟又把服务拉回来"。
        val restart = Intent(app, GatewayService::class.java).setAction(GatewayService.ACTION_KEEPALIVE)
        val err = runCatching {
            if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(restart)
            else app.startService(restart)
        }.exceptionOrNull()
        if (err != null) {
            // Android 12+ 的后台前台服务启动限制（如 ForegroundServiceStartNotAllowedException）。
            // 被拦说明当时没有可用豁免，短间隔重试也会被拒（实测连续 5 次全被拒、成 5 秒死循环），
            // 所以只记原因，下一轮 15 分钟后再试。schedule() 自带 canExact 判断与降级，不会断链。
            Log.w(TAG, "拉起被拦，下一轮再试：${err.javaClass.simpleName}: ${err.message}")
        }
        // 无论成功失败都续挂下一轮，保证闹钟链不断。
        schedule(app)
    }
}
