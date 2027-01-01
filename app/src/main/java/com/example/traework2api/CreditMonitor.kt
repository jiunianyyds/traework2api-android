package com.example.traework2api

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 积分监测：网关服务运行中，每 [TICK_MS]（5 分钟）查一次**当前账号**的剩余积分；
 * 低于用户设定的阈值时，自动切到另一个国服账号 —— 优先挑**额度快到期的**
 * （过了期就是 0，留着不如先花掉），到期信息打平时才比余额多少。见 [pickTarget]。
 *
 * ## 为什么是 5 分钟而不是更短
 * [TraeUpstream.fetchUsage] 每次都是一次真实的上游往返（`/pay/ide_user_ent_usage`）。
 * 2 秒一次等于每小时 1800 次，既费电也容易触发上游的设备维度风控（该项目在
 * `X-Device-Id` 派生那段踩过 9074）；30 秒仍有每小时 120 次 / 每天 2880 次；
 * 5 分钟 = 每小时 12 次 / 每天 288 次，兼顾低余额换号与省电/风控，需要立即刷新时用户可手动点刷新。
 *
 * ## 锁边界（这个类最容易写错的地方）
 * `LocalFakeServer` 在**写出任何响应字节之前**同步调用 `Gateway.credProvider`，
 * 而 `credProvider` 整个包在 `Gateway.tokenLock` 里。所以：
 *
 *  - `Gateway.locked {}` 内**绝不发网络请求**。`fetchUsage` 最坏 200 秒
 *    （client readTimeout 180s + ug() 吞异常），`exchangeToken` 最坏 50 秒；
 *    持锁做这个 = 所有 `/v1/chat/completions` 零字节挂死。
 *  - 唯一允许进锁的网络是**token 到了续期窗口时的续期**：refresh 是轮换的，
 *    并发续期会互相作废，必须串行（窗口写死到期前 7 天，约 7 天触发一次/账号）。
 *
 * ## 不做的事
 *  - 不判断上游"额度耗尽"的业务码（真实码未实测，不猜）。
 *  - 不常驻轮询所有账号：其它账号的余额只在"当前账号低于阈值、需要挑人"时查一次。
 */
object CreditMonitor {

    private const val TAG = "CreditMonitor"

    private const val PREFS = "traework2api_prefs"
    private const val KEY_AUTO = "auto_switch_enabled"
    private const val KEY_THRESHOLD = "auto_switch_threshold"
    private const val KEY_EXPIRY_FIRST = "expiry_first_enabled"
    private const val KEY_EXPIRY_WINDOW_H = "expiry_window_hours"
    private const val KEY_EXPIRY_MIN = "expiry_min_amount"
    private const val KEY_EXPIRY_COOLDOWN_MIN = "expiry_switch_cooldown_min"
    private const val KEY_MANUAL_GUARD_MIN = "manual_switch_guard_min"
    private const val KEY_MANUAL_SWITCH_AT = "manual_switch_at_ms"

    /**
     * 余额快照的**磁盘**副本：`{"<uid>":{"v":1234,"t":1731...}}`。
     *
     * 存在的唯一理由：账号列表要给每个账号显示余额，而余额只来自上游。
     * 进程重启后内存表是空的，不落盘的话列表全是「积分未刷新」——那等于每次冷启动
     * 都得把 5 个国服账号挨个打一遍上游才知道显示什么。
     */
    private const val BALANCES_KEY = "balances_json"

    /** 落盘只保留最近这么多条（按读数时间倒序）：账号再多也不会把 prefs 撑大。 */
    private const val BALANCES_KEEP = 50

    /** 轮询间隔。5 分钟一次（旧版 30 秒 = 每天 2880 次上游请求，耗电且接近设备风控敏感量级）。 */
    const val TICK_MS = 5 * 60_000L

    /**
     * 扫描候选时的「token 此刻还能用吗」判据收在 [TraeAuthApi.tokenUsable]：
     * 只跳过**真的已过期/为空**的 token。别用续期窗口（7 天）当扫描判据 ——
     * 否则 7 天内到期但完全有效的账号会被当成"过期"跳过，自动换号/临期优先直接失效。
     * 续期窗口只属于 [TokenRenewal] / [TraeAuthApi.RENEW_AHEAD_SEC]。
     */

    /** 余额快照保鲜期：超过它就当"未知"，不参与换号决策（防一次超时导致误切）。 */
    private const val FRESH_MS = 2 * TICK_MS

    /** 扫描一轮后无论成败都静默这么久，避免"全部账号都没钱"时每 30 秒把全表打一遍。 */
    private const val SCAN_COOLDOWN_MS = 5 * 60_000L

    /** 被判低余额的账号，这段时间内不参与自动换号候选（与 failover 共用）。 */
    private const val DEMOTE_MS = 10 * 60_000L

    /**
     * 「有活跃对话」的判定窗口：最近这么久之内有过转发请求，就先不自动换号。
     *
     * 换号会让正在进行的对话换一个上游账号 —— 上下文与 prompt cache 全部作废，
     * 用户看到的是"忽然变慢、这一轮特别贵"。等一个请求间隙再切，代价只是晚几十秒。
     * 2 分钟覆盖了绝大多数单轮思考时长（我们实测流式响应多在 1~10 秒，长推理可到 1 分钟）。
     */
    private const val ACTIVE_SESSION_IDLE_MS = 2 * 60_000L

    private const val DEFAULT_THRESHOLD = 5L

    /** 临期优先的默认值（设置页可改，全部 clamp 后使用）。 */
    const val DEFAULT_EXPIRY_WINDOW_HOURS = 48L
    const val DEFAULT_EXPIRY_MIN_AMOUNT = 100L
    const val DEFAULT_EXPIRY_COOLDOWN_MIN = 15L
    const val DEFAULT_MANUAL_GUARD_MIN = 30L

    /** 后台扫一遍其它账号到期情况的间隔。只影响临期优先，不跟 30 秒 tick 挂钩。 */
    private const val EXPIRY_SCAN_INTERVAL_MS = 30 * 60_000L

    /** 候选至少比当前早这么多才切：只防上游 end_time 抖动，不做 12 小时滞回。 */
    private const val EXPIRY_EPSILON_MS = 15 * 60_000L

    /** 主动切号只认 2 小时内的读数。扫描失败 / 数据过期就不切。 */
    private const val EXPIRY_FRESH_MS = 2 * 60 * 60_000L

    /** 一次余额读数。只存**成功**读到的值，失败（null）不写，见 [balanceOf]。 */
    private data class Reading(
        val value: Long,
        val atMs: Long,
        val expiresAt: Long = 0L,
        val expiring: Long = 0L,
        /** 最早到期那一笔自己的剩余（「其中 X 积分」里的 X）。 */
        val soonest: Long = 0L,
    )

    /**
     * 到期概况，给 UI 用。
     *
     * @param atMs 最早到期 epoch ms（0 = 上游没给）
     * @param amount 最早到期那一笔的剩余额度
     * @param expiring 7 天内会作废的额度合计
     */
    data class Expiry(val atMs: Long, val amount: Long, val expiring: Long)

    /** 换号原因：决定 UI 文案，也决定要不要把旧账号打入冷却。 */
    enum class SwitchReason(val label: String) {
        LOW_BALANCE("余额低于阈值"),
        EXPIRY_SOON("积分临期"),
    }

    /** 一次自动换号的记录，供 UI 显示"已从 X 切到 Y"。 */
    data class Switch(
        val fromUid: String,
        val fromNick: String,
        val fromBalance: Long,
        val toUid: String,
        val toNick: String,
        val toBalance: Long,
        val atMs: Long,
        val reason: SwitchReason = SwitchReason.LOW_BALANCE,
    )

    /** 一次 tick 的结果，回调给 UI。 */
    data class Snapshot(
        val activeUid: String?,
        val balance: Long?,
        val atMs: Long,
        val switch: Switch?,
    )

    private val main = Handler(Looper.getMainLooper())
    private val readings = ConcurrentHashMap<String, Reading>()
    private val demotedUntil = ConcurrentHashMap<String, Long>()
    /** 账号×模型粒度的 4011 冷却：同一账号 A 的模型 M 被拒，不影响该账号的其它模型。 */
    private val modelCooldowns = ConcurrentHashMap<String, Long>()
    private const val MODEL_COOLDOWN_MS = 15 * 60_000L
    private const val MAX_MODEL_COOLDOWN_ENTRIES = 256

    /** 同设备/同网络多账号连续被 4011/403 拒绝的熔断窗口：2 分钟内 >=2 个不同 uid → 暂停 5 分钟。 */
    private val deniedUids = ConcurrentHashMap<String, Long>()
    @Volatile private var ipRiskOpenUntil = 0L
    internal const val IP_RISK_WINDOW_MS = 2 * 60_000L
    internal const val IP_RISK_FUSE_MS = 5 * 60_000L
    internal const val IP_RISK_DISTINCT_UIDS = 2

    /** 磁盘快照只装一次（[prime] 幂等靠它）。 */
    @Volatile private var primed = false

    @Volatile private var latest: Snapshot? = null
    @Volatile private var lastSwitch: Switch? = null
    @Volatile private var lastScanAt = 0L
    @Volatile private var lastExpiryScanAt = 0L
    @Volatile private var lastExpirySwitchAt = 0L
    @Volatile private var running = false
    @Volatile private var appCtx: Context? = null
    @Volatile private var worker: Thread? = null

    private val inFlight = AtomicBoolean(false)

    /** UI 监听：**主线程**回调。Activity 销毁时必须置 null（见 MainActivity.onDestroy）。 */
    @Volatile var listener: ((Snapshot) -> Unit)? = null

    // ------------------------------------------------------------------
    // 开关与阈值（prefs 持久化，跟着用户走）
    // ------------------------------------------------------------------

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 自动换号默认**开**：用户装这个 App 就是为了多账号轮着用。 */
    fun isAutoSwitchEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_AUTO, true)

    fun setAutoSwitchEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_AUTO, enabled).apply()
    }

    /** 当前账号余额 ≤ 这个值就换号。0 = 用完才换。 */
    fun threshold(ctx: Context): Long =
        prefs(ctx).getLong(KEY_THRESHOLD, DEFAULT_THRESHOLD).coerceAtLeast(0L)

    fun setThreshold(ctx: Context, value: Long) {
        prefs(ctx).edit().putLong(KEY_THRESHOLD, value.coerceAtLeast(0L)).apply()
    }

    /** 临期优先：开启后，别的账号有积分快到期时会主动切过去先花掉。默认关（主动切号会打断上游缓存）。 */
    fun isExpiryFirstEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_EXPIRY_FIRST, false)

    fun setExpiryFirstEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_EXPIRY_FIRST, enabled).apply()
    }

    /** 临期窗口（小时）：只在最早一笔到期前这么久内主动切。 */
    fun expiryWindowHours(ctx: Context): Long =
        prefs(ctx).getLong(KEY_EXPIRY_WINDOW_H, DEFAULT_EXPIRY_WINDOW_HOURS).coerceIn(24L, 168L)

    fun setExpiryWindowHours(ctx: Context, hours: Long) {
        prefs(ctx).edit().putLong(KEY_EXPIRY_WINDOW_H, hours.coerceIn(24L, 168L)).apply()
    }

    /** 最少临期额度：最早那一笔剩余低于这个数就不值得切；0 = 不限制。 */
    fun expiryMinAmount(ctx: Context): Long =
        prefs(ctx).getLong(KEY_EXPIRY_MIN, DEFAULT_EXPIRY_MIN_AMOUNT).coerceIn(0L, 100_000L)

    fun setExpiryMinAmount(ctx: Context, value: Long) {
        prefs(ctx).edit().putLong(KEY_EXPIRY_MIN, value.coerceIn(0L, 100_000L)).apply()
    }

    /** 两次「临期主动切」之间的最小间隔；低余额换号不受它限制。 */
    fun expiryCooldownMs(ctx: Context): Long =
        prefs(ctx).getLong(KEY_EXPIRY_COOLDOWN_MIN, DEFAULT_EXPIRY_COOLDOWN_MIN)
            .coerceIn(5L, 120L) * 60_000L

    fun setExpiryCooldownMin(ctx: Context, minutes: Long) {
        prefs(ctx).edit().putLong(KEY_EXPIRY_COOLDOWN_MIN, minutes.coerceIn(5L, 120L)).apply()
    }

    /** 用户手动选号后的保护期；只挡「临期主动切」，不挡余额不足必须切。 */
    fun manualGuardMs(ctx: Context): Long =
        prefs(ctx).getLong(KEY_MANUAL_GUARD_MIN, DEFAULT_MANUAL_GUARD_MIN)
            .coerceIn(0L, 1440L) * 60_000L

    fun setManualGuardMin(ctx: Context, minutes: Long) {
        prefs(ctx).edit().putLong(KEY_MANUAL_GUARD_MIN, minutes.coerceIn(0L, 1440L)).apply()
    }

    fun resetExpiryDefaults(ctx: Context) {
        prefs(ctx).edit()
            .putBoolean(KEY_EXPIRY_FIRST, false)
            .putLong(KEY_EXPIRY_WINDOW_H, DEFAULT_EXPIRY_WINDOW_HOURS)
            .putLong(KEY_EXPIRY_MIN, DEFAULT_EXPIRY_MIN_AMOUNT)
            .putLong(KEY_EXPIRY_COOLDOWN_MIN, DEFAULT_EXPIRY_COOLDOWN_MIN)
            .putLong(KEY_MANUAL_GUARD_MIN, DEFAULT_MANUAL_GUARD_MIN)
            .apply()
    }

    /** 用户手动切了号：保护期内不做临期主动切（免得跟用户抢方向盘）。 */
    fun noteManualSwitch(ctx: Context) {
        prefs(ctx).edit().putLong(KEY_MANUAL_SWITCH_AT, System.currentTimeMillis()).apply()
    }

    private fun manualSwitchAt(ctx: Context): Long =
        prefs(ctx).getLong(KEY_MANUAL_SWITCH_AT, 0L)

    // ------------------------------------------------------------------
    // 对外查询
    // ------------------------------------------------------------------

    fun currentSnapshot(): Snapshot? = latest

    fun lastSwitchOrNull(): Switch? = lastSwitch

    /** 指定账号最近一次**成功**读到的余额；超过保鲜期或从未读到返回 null。 */
    fun balanceOf(uid: String): Long? {
        val r = readings[uid] ?: return null
        return r.value.takeIf { System.currentTimeMillis() - r.atMs <= FRESH_MS }
    }

    /**
     * 最近一次读数，**不做保鲜期过滤** —— 账号列表要显示"上次查到多少"，哪怕它是昨天的。
     *
     * 与 [balanceOf] 分开是刻意的：自动换号的判据必须只认真实新鲜的余额，
     * 而列表展示可以用旧值（并配上"多久之前"的提示）。两者混用就是误切账号的经典写法。
     *
     * @return (余额, 读数时间毫秒) 或 null（从未读到）
     */
    fun lastKnown(uid: String): Pair<Long, Long>? = readings[uid]?.let { it.value to it.atMs }

    /**
     * 最近一次读到的到期概况。
     *
     * 返回 null = 从未读到过该账号的用量；`atMs` 为 0 = 读到了但上游没给可用时间。
     * 两者必须分开 —— 把"没读到"画成"没有要过期的"正好是丢额度的那种误判。
     */
    fun expiryOf(uid: String): Expiry? = readings[uid]?.let {
        Expiry(it.expiresAt, it.soonest, it.expiring)
    }

    /**
     * 把磁盘快照装进内存（幂等）。冷启动时网关没起也能显示上次余额。
     *
     * 解析失败直接把这个 key 清掉：宁可显示「积分未刷新」，也不要每次启动都撞同一份坏数据。
     */
    fun prime(ctx: Context) {
        if (primed) return
        val app = ctx.applicationContext
        val raw = runCatching { prefs(app).getString(BALANCES_KEY, null) }.getOrNull()
        if (!raw.isNullOrBlank()) {
            runCatching {
                val arr = org.json.JSONObject(raw)
                arr.keys().forEach { uid ->
                    val o = arr.optJSONObject(uid) ?: return@forEach
                    val v = o.optLong("v", Long.MIN_VALUE)
                    val t = o.optLong("t", 0L)
                    if (v != Long.MIN_VALUE && t > 0L) {
                        // 只补空缺：内存里已有更新读数时不要被旧盘值覆盖
                        // 老数据没有 x / e：到期未知按 0 处理，不能因此丢弃整条读数。
                        readings.putIfAbsent(
                            uid,
                            Reading(
                                v, t,
                                o.optLong("x", 0L),
                                o.optLong("e", 0L),
                                o.optLong("s", 0L),
                            )
                        )
                    }
                }
            }.onFailure {
                runCatching { prefs(app).edit().remove(BALANCES_KEY).apply() }
            }
        }
        primed = true
    }

    /** 落盘：只留最近 [BALANCES_KEEP] 条（按读数时间倒序）。`apply` 异步，不阻塞调用线程。 */
    private fun persistBalances(ctx: Context) {
        val app = ctx.applicationContext
        runCatching {
            val top = readings.entries
                .sortedByDescending { it.value.atMs }
                .take(BALANCES_KEEP)
            val obj = org.json.JSONObject()
            for (e in top) {
                obj.put(
                    e.key,
                    org.json.JSONObject()
                        .put("v", e.value.value)
                        .put("t", e.value.atMs)
                        // 到期未知（0）就不写：省字节，读回时缺省即 0，语义一致。
                        .apply {
                            if (e.value.expiresAt > 0L) {
                                put("x", e.value.expiresAt)
                                put("e", e.value.expiring)
                                put("s", e.value.soonest)
                            }
                        }
                )
            }
            prefs(app).edit().putString(BALANCES_KEY, obj.toString()).apply()
        }
    }

    /**
     * 外部写入一条读数并落盘（批量刷新用）。
     *
     * 与 tick 里的内存写法分开：tick 每 30 秒一次，跟着写盘太频繁；
     * 只有用户显式刷新（一次 5 个账号）才值得持久化。
     */
    fun storeReading(ctx: Context, uid: String, usage: TraeUpstream.Usage) {
        if (uid.isBlank()) return
        record(uid, usage)
        persistBalances(ctx)
    }

    /** 内存写一条读数。tick / 扫描 / 批量刷新共用这一个入口，别在各处重复构造 Reading。 */
    private fun record(uid: String, usage: TraeUpstream.Usage) {
        readings[uid] = Reading(
            value = usage.balance,
            atMs = System.currentTimeMillis(),
            expiresAt = usage.expiresAt,
            expiring = usage.expiringSoon,
            soonest = usage.soonestAmount,
        )
    }

    /**
     * 该账号是否在冷却期（被判低余额/刚被自动切走）。
     *
     * `Gateway.failoverProvider` 与 `failoverRollback` 都要看它 —— 否则会出现
     * "monitor 切走 A → 请求失败 → rollback 切回 A → 30 秒后 monitor 又切走" 的死循环。
     */
    fun isDemoted(uid: String): Boolean {
        val until = demotedUntil[uid] ?: return false
        if (System.currentTimeMillis() >= until) {
            demotedUntil.remove(uid)
            return false
        }
        return true
    }

    private fun demote(uid: String) {
        demotedUntil[uid] = System.currentTimeMillis() + DEMOTE_MS
    }

    /**
     * 外部主动让某账号冷却（当前只给「转发撞 429 限流」用）。
     *
     * 与内部 [demote] 区别：那个是 monitor 自己判低余额时调的，这个是转发路径上
     * 撞到上游限流后调的 —— 两者都是"这一小阵别再用它"，共用同一个到期表，
     * 所以 `isDemoted` 的判据仍然只有一处。
     */
    fun markCooldown(uid: String) {
        if (uid.isBlank()) return
        demote(uid)
    }

    private fun modelCooldownKey(uid: String, model: String) = "$uid\u0000$model"

    /**
     * 按账号×模型冷却（上游 4011 / 4011_denied）：封顶 [MODEL_COOLDOWN_MS]（15 分钟）。
     * 只影响“给该账号分配该模型”的选号，不冻结账号本身；换号/临时选号会自动优先别的账号。
     */
    fun markModelCooldown(
        uid: String, model: String,
        now: Long = System.currentTimeMillis(),
        durationMs: Long = MODEL_COOLDOWN_MS,
    ) {
        if (uid.isBlank() || model.isBlank()) return
        // ponytail: 表满时整体清空，最坏只丢一次冷却（15 分钟后自然过期），不引入 LRU 依赖。
        if (modelCooldowns.size >= MAX_MODEL_COOLDOWN_ENTRIES && !modelCooldowns.containsKey(modelCooldownKey(uid, model))) {
            modelCooldowns.clear()
        }
        modelCooldowns[modelCooldownKey(uid, model)] = now + durationMs.coerceIn(1_000L, MODEL_COOLDOWN_MS)
    }

    fun isModelCooled(uid: String, model: String, now: Long = System.currentTimeMillis()): Boolean {
        if (uid.isBlank() || model.isBlank()) return false
        val key = modelCooldownKey(uid, model)
        val until = modelCooldowns[key] ?: return false
        if (now >= until) {
            modelCooldowns.remove(key, until)
            return false
        }
        return true
    }

    fun clearModelCooldown(uid: String, model: String) {
        if (uid.isBlank() || model.isBlank()) return
        modelCooldowns.remove(modelCooldownKey(uid, model))
    }

    /**
     * 记录一次最终 4011/403 拒访。若 [IP_RISK_WINDOW_MS] 内出现 >= [IP_RISK_DISTINCT_UIDS] 个不同账号，
     * 认为同设备/同网络已触发上游风控，熔断 [IP_RISK_FUSE_MS]，避免继续拿其它账号撞墙扩大风控。
     */
    fun noteDeniedUid(uid: String, now: Long = System.currentTimeMillis()) {
        if (uid.isBlank()) return
        val cutoff = now - IP_RISK_WINDOW_MS
        for ((k, v) in deniedUids) if (v < cutoff) deniedUids.remove(k, v)
        deniedUids[uid] = now
        if (deniedUids.size >= IP_RISK_DISTINCT_UIDS) {
            ipRiskOpenUntil = maxOf(ipRiskOpenUntil, now + IP_RISK_FUSE_MS)
            deniedUids.clear()
            // 自检用合成时间戳运行时不刷误导性运行日志
            if (now >= System.currentTimeMillis() - 60_000L) {
                Log.w(TAG, "同设备/网络多账号连续被 4011/403 拒绝，暂停转发 5 分钟")
            }
        }
    }

    fun ipRiskRemainingMs(now: Long = System.currentTimeMillis()): Long =
        (ipRiskOpenUntil - now).coerceAtLeast(0L)

    fun isIpRiskOpen(now: Long = System.currentTimeMillis()): Boolean = ipRiskRemainingMs(now) > 0

    internal fun resetIpRiskStateForSelfCheck() {
        deniedUids.clear()
        ipRiskOpenUntil = 0L
    }

    // ------------------------------------------------------------------
    // 生命周期：由 Gateway.start / Gateway.stop 调（只在那两处，别的地方别起线程）
    // ------------------------------------------------------------------

    fun start(context: Context) {
        appCtx = context.applicationContext
        // 先把磁盘上的余额快照装进来：哪怕网关这次没起来，账号列表也显示上次的值。
        // 幂等，重复调无害。
        runCatching { prime(context) }
        if (running) return
        running = true
        worker = Thread({ loop() }, "credit-monitor").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "积分监测已启动（每 ${TICK_MS / 1000} 秒）")
    }

    /**
     * 停止。**不 join**：调用方是主线程（GatewayService.onDestroy / stopNow），
     * 而一次 tick 可能正卡在 200 秒的上游超时里，join 就是 ANR。
     * daemon 线程留在那里最多多跑完一轮，不影响进程退出。
     */
    fun stop() {
        running = false
        worker?.interrupt()
        worker = null
    }

    private fun loop() {
        while (running) {
            val startedAt = SystemClock.elapsedRealtime()
            try {
                if (inFlight.compareAndSet(false, true)) {
                    try {
                        tick()
                    } finally {
                        inFlight.set(false)
                    }
                }
            } catch (e: Throwable) {
                // 任何异常都必须吞在循环内：否则线程死掉而 Gateway.isRunning 仍是 true，
                // 用户看到的是"监控开着但永远不动"，没有任何提示。
                Log.w(TAG, "tick 异常: ${e.javaClass.simpleName}: ${e.message}")
            }
            // 500ms 粒度睡眠：stop() 的 interrupt 能及时生效，也不用 wait/notify
            while (running && SystemClock.elapsedRealtime() - startedAt < TICK_MS) {
                try {
                    Thread.sleep(500)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 一次 tick
    // ------------------------------------------------------------------

    private fun tick() {
        val ctx = appCtx ?: return
        if (!Gateway.isRunning) return
        // 批量签到全程持锁且串行跑好几十秒，这时候插进来只会互相等；跳过本轮即可
        if (BatchCheckin.busy.get()) return

        // ① 锁内只做本地读取（元数据 + KeyStore 解密），毫秒级
        val metas = Gateway.locked { TraeAuthStore.list(ctx) }
        val activeUid = Gateway.locked { TraeAuthStore.activeUid(ctx) }
        if (activeUid == null) {
            publish(Snapshot(null, null, System.currentTimeMillis(), null))
            return
        }
        val activeMeta = metas.firstOrNull { it.uid == activeUid }

        // ② 取当前账号 token（必要时在锁内续期），③ 锁外查余额
        val token = tokenFor(ctx, activeUid)
        // **不能**用 `TraeRegion.current` 兜底：此刻全局可能是别的账号的区，
        // 拿 A 的 token 打 B 区的 host 只会得到莫名其妙的错误。meta 缺失就跳过本次刷新。
        val usage = if (token.isNullOrBlank() || activeMeta == null) null else
            TraeUpstream.fetchUsageDetail(token, activeUid, activeMeta.region)
        if (usage != null) record(activeUid, usage)
        val now = System.currentTimeMillis()
        val threshold = threshold(ctx)
        val autoEnabled = isAutoSwitchEnabled(ctx)

        var switched: Switch? = null
        if (shouldSwitch(usage?.balance, threshold, autoEnabled) &&
            !isDemoted(activeUid) &&
            now - lastScanAt >= SCAN_COOLDOWN_MS
        ) {
            switched = trySwitchToRichest(ctx, metas, activeUid, activeMeta, usage!!.balance, threshold)
        } else if (autoEnabled && isExpiryFirstEnabled(ctx) &&
            usage != null && usage.expiresAt > 0L &&
            !isDemoted(activeUid) &&
            now - lastExpirySwitchAt >= expiryCooldownMs(ctx) &&
            now - manualSwitchAt(ctx) >= manualGuardMs(ctx)
        ) {
            switched = trySwitchExpiry(ctx, metas, activeUid, activeMeta, usage, threshold, now)
        }

        publish(Snapshot(activeUid, usage?.balance, now, switched))

        // ⑤ 全账号续期巡检（到期前 7 天自动续）：节流 30 分钟、签到/已有任务时自动跳过；
        // 未到期账号纯本地判断不发请求。放最后：先保证当前账号余额刷新与换号不被拖慢。
        runCatching { TokenRenewal.autoSweep(ctx) }
            .onFailure { Log.w(TAG, "自动续期巡检异常: ${it.javaClass.simpleName}: ${it.message}") }
    }

    /**
     * 换号判据。抽成纯函数是为了能在 [selfCheck] 里钉边界 ——
     * 这段逻辑判错的方向后果不对称：余额未知（null）被判成 0 会因一次网络抖动换号。
     */
    internal fun shouldSwitch(balance: Long?, threshold: Long, autoEnabled: Boolean): Boolean =
        autoEnabled && balance != null && balance <= threshold

    /**
     * 换号候选：一个账号的余额和最早一笔到期时间（0 = 上游没给）。
     * 单独抽出来是为了让 [pickTarget] 能当纯函数测，不用构造整个 Context。
     */
    internal data class Target(
        val uid: String,
        val balance: Long,
        val expiresAt: Long,
    )

    /** 临期主动切的候选：比 [Target] 多带"最早那一笔还剩多少"。 */
    internal data class ExpiryTarget(
        val uid: String,
        val balance: Long,
        val expiresAt: Long,
        val amount: Long,
    )

    /**
     * 临期主动切选谁：严格按最早截止优先（EDF）。
     *
     * 与 [pickTarget] 分开：低余额换号是"余额快没了不得不换"，这里是"趁到期前先花掉"，
     * 后者要额外满足窗口、最低额度、以及当前账号确实更晚到期。
     *
     * @param activeExpiresAt 当前账号最早到期时间；0（未知）时**不主动切**，无法证明它不比候选更早
     * @param windowMs 只在候选到期前这么久内动手
     * @param minAmount 最早一笔剩余的门槛，0 = 不限制（仍要求 > 0）
     */
    internal fun pickExpiryTarget(
        candidates: List<ExpiryTarget>,
        activeExpiresAt: Long,
        threshold: Long,
        minAmount: Long,
        now: Long,
        windowMs: Long,
    ): String? {
        if (activeExpiresAt <= 0L) return null
        return candidates
            .filter { it.balance > threshold }
            .filter { it.expiresAt > now && it.expiresAt - now <= windowMs }
            .filter { it.amount > 0L && it.amount >= minAmount }
            // 只要比当前早（留 15 分钟防时间抖动）；不做 12 小时滞回。
            .filter { it.expiresAt <= activeExpiresAt - EXPIRY_EPSILON_MS }
            .sortedWith(
                compareBy<ExpiryTarget> { it.expiresAt }
                    .thenByDescending { it.amount }
                    .thenByDescending { it.balance }
                    .thenBy { it.uid }
            )
            .firstOrNull()?.uid
    }

    /**
     * 选谁：**触发条件不在这里**（仍是余额 ≤ 阈值），这里只回答"换给哪个账号"。
     *
     * 排序（抄 dsh-connect-trae 的结论，那边踩过两次坑）：
     *  1. 有到期信息的排在未知前面 —— "不知道什么时候过期"不能当成"不会过期"；
     *  2. 到期最早的优先 —— 额度过了期就是 0，留着不如先花掉；
     *  3. 到期待平时才比余额（多的优先）；
     *  4. uid 兜底，保证同样的输入永远得到同样的顺序（不然两行之间会抖）。
     */
    internal fun pickTarget(candidates: List<Target>, threshold: Long): String? =
        candidates
            .filter { it.balance > threshold }
            .sortedWith(
                compareBy<Target> { if (it.expiresAt > 0L) it.expiresAt else Long.MAX_VALUE }
                    .thenByDescending { it.balance }
                    .thenBy { it.uid }
            )
            .firstOrNull()?.uid

    /**
     * 在其它国服账号里挑一个切过去。返回换号记录；没换成返回 null。
     * 网络全在锁外；落笔在锁内且**复核 active 没被用户改动过**。
     */
    private fun trySwitchToRichest(
        ctx: Context,
        metas: List<TraeAuthStore.AccountMeta>,
        fromUid: String,
        fromMeta: TraeAuthStore.AccountMeta?,
        fromBalance: Long,
        threshold: Long,
    ): Switch? {
        val candidates = metas.filter {
            it.uid != fromUid && it.region.isSupported && !isDemoted(it.uid) &&
                !TokenRenewal.isBlocked(ctx, it)
        }
        if (candidates.isEmpty()) {
            lastScanAt = System.currentTimeMillis()
            Log.i(TAG, "当前账号余 $fromBalance ≤ $threshold，但没有可切换的其它国服账号")
            return null
        }

        val scanned = ArrayList<Target>()
        val metaByUid = HashMap<String, TraeAuthStore.AccountMeta>()
        var skippedExpired = 0
        for (m in candidates) {
            val c = TraeAuthStore.loadByUid(ctx, m.uid) ?: continue
            // 只查 token 还剩效的候选，**不在这里续期**。
            // 续期必须在 tokenLock 里做网络请求（refresh 是轮换的，不能并发），扫 N 个过期账号
            // 就是 N 次持锁 —— 那段时间所有 /v1/chat/completions 都卡在 credProvider 上。
            // 切过去之后 credProvider 会自己续期，这里没必要抢着做。
            if (!TraeAuthApi.tokenUsable(c.accessToken, c.expiresAt)) {
                skippedExpired++
                continue
            }
            val u = TraeUpstream.fetchUsageDetail(c.accessToken, m.uid, m.region) ?: continue
            record(m.uid, u)
            scanned += Target(m.uid, u.balance, u.expiresAt)
            metaByUid[m.uid] = m
        }
        lastScanAt = System.currentTimeMillis()

        val bestUid = pickTarget(scanned, threshold)
        val target = bestUid?.let { metaByUid[it] }
        val bestBalance = bestUid?.let { uid -> scanned.first { it.uid == uid }.balance } ?: 0L
        if (target == null) {
            val note = if (skippedExpired > 0) "（其中 $skippedExpired 个 token 已过期，留给下次请求时自动续期）" else ""
            Log.i(TAG, "没有余额 > $threshold 的可切账号$note，保持当前账号（${SCAN_COOLDOWN_MS / 1000}s 内不再扫描）")
            return null
        }

        // 落笔：复核 active 还是我们决定时的那个 —— 扫描要几秒，这期间用户可能手动切过号
        //
        // 会话亲和（简化版）：**最近有请求在跑就先不切**。
        // 换号会让正在进行的对话换一个上游账号，上一轮的上下文与 prompt cache 全部作废，
        // 用户看到的是"忽然变慢 + 这一轮特别贵"。等请求间隙再切，代价只是晚几十秒。
        // （完整版是按 session_id 绑定账号，需要 per-request 指定出口，架构改动大，先不做。）
        return commitSwitch(
            ctx, fromUid, fromMeta, fromBalance, target, bestBalance, SwitchReason.LOW_BALANCE
        )
    }

    /** 最近有没有请求在跑（换号会打断对话与 prompt cache，需要等间隙）。 */
    private fun hasRecentRequest(now: Long): Boolean {
        val last = LocalFakeServer.lastRequestAt
        return last > 0L && now - last < ACTIVE_SESSION_IDLE_MS
    }

    /**
     * 落笔切号：复核 active 未被改动 → 写 active / 区域 → 生成 [Switch] 记录。
     *
     * 低余额换号会把旧账号打入冷却；临期主动切**不**降级旧账号 —— 它只是暂时让位，
     * 过一会儿还要按到期顺序回来继续花。
     */
    private fun commitSwitch(
        ctx: Context,
        fromUid: String,
        fromMeta: TraeAuthStore.AccountMeta?,
        fromBalance: Long,
        target: TraeAuthStore.AccountMeta,
        targetBalance: Long,
        reason: SwitchReason,
    ): Switch? {
        if (hasRecentRequest(System.currentTimeMillis())) {
            Log.i(TAG, "最近有请求在跑，暂不自动换号（避免打断对话与 prompt cache）")
            return null
        }
        val applied = Gateway.locked {
            if (TraeAuthStore.activeUid(ctx) != fromUid) {
                Log.i(TAG, "扫描期间当前账号已被改动，放弃本次自动换号")
                false
            } else {
                TraeAuthStore.setActive(ctx, target.uid)
                // 必须同步区域：否则下一个请求拿新账号的 token 打旧区域的 host
                TraeAuthStore.syncRegionToActiveAccount(ctx)
                true
            }
        }
        if (!applied) return null

        if (reason == SwitchReason.LOW_BALANCE) demote(fromUid)
        val record = Switch(
            fromUid = fromUid,
            fromNick = fromMeta?.nickname?.ifBlank { null } ?: fromUid,
            fromBalance = fromBalance,
            toUid = target.uid,
            toNick = target.nickname.ifBlank { target.uid },
            toBalance = targetBalance,
            atMs = System.currentTimeMillis(),
            reason = reason,
        )
        lastSwitch = record
        if (reason == SwitchReason.EXPIRY_SOON) lastExpirySwitchAt = record.atMs
        Log.i(TAG, "${reason.label}：自动从 ${record.fromNick} 切到 ${record.toNick}（余 $targetBalance）")
        return record
    }

    /**
     * 临期主动切：有别的账号的积分快到期时，先切过去把它花掉。
     *
     * 只在当前账号余额高于阈值时才会被调用（余额不足走 [trySwitchToRichest]）。
     * 到期数据每 [EXPIRY_SCAN_INTERVAL_MS] 扫一轮，扫描失败 / 读数超过
     * [EXPIRY_FRESH_MS] 的候选一律不参与，宁可这次不救也不按旧数据乱切。
     */
    private fun trySwitchExpiry(
        ctx: Context,
        metas: List<TraeAuthStore.AccountMeta>,
        fromUid: String,
        fromMeta: TraeAuthStore.AccountMeta?,
        activeUsage: TraeUpstream.Usage,
        threshold: Long,
        now: Long,
    ): Switch? {
        if (hasRecentRequest(now)) return null

        val dueScan = lastExpiryScanAt == 0L || now - lastExpiryScanAt >= EXPIRY_SCAN_INTERVAL_MS
        val targets = if (dueScan) {
            scanExpiryTargets(ctx, metas, fromUid)
        } else {
            cachedExpiryTargets(ctx, metas, fromUid, now)
        }
        if (targets.isEmpty()) return null

        val bestUid = pickExpiryTarget(
            candidates = targets,
            activeExpiresAt = activeUsage.expiresAt,
            threshold = threshold,
            minAmount = expiryMinAmount(ctx),
            now = now,
            windowMs = expiryWindowHours(ctx) * 3_600_000L,
        ) ?: return null
        val target = metas.firstOrNull { it.uid == bestUid } ?: return null
        val bestBalance = targets.first { it.uid == bestUid }.balance
        val bestExpiry = targets.first { it.uid == bestUid }.expiresAt
        Log.i(TAG, "发现临期账号 ${target.uid}：最早 ${(bestExpiry - now) / 60_000} 分钟后到期，余 $bestBalance")
        return commitSwitch(
            ctx, fromUid, fromMeta, activeUsage.balance, target, bestBalance, SwitchReason.EXPIRY_SOON
        )
    }

    /** 扫一轮其它可切换账号的用量，返回可用于临期决策的候选。 */
    private fun scanExpiryTargets(
        ctx: Context,
        metas: List<TraeAuthStore.AccountMeta>,
        fromUid: String,
    ): List<ExpiryTarget> {
        val targets = ArrayList<ExpiryTarget>()
        var skippedToken = 0
        for (m in metas) {
            if (m.uid == fromUid || !m.region.isSupported || isDemoted(m.uid)) continue
            if (TokenRenewal.isBlocked(ctx, m)) continue
            val c = TraeAuthStore.loadByUid(ctx, m.uid) ?: continue
            // 同低余额扫描：只查 token 还有效的，不在扫描里续期（续期要抢 tokenLock）。
            if (!TraeAuthApi.tokenUsable(c.accessToken, c.expiresAt)) {
                skippedToken++
                continue
            }
            val u = TraeUpstream.fetchUsageDetail(c.accessToken, m.uid, m.region) ?: continue
            record(m.uid, u)
            targets += ExpiryTarget(m.uid, u.balance, u.expiresAt, u.soonestAmount)
        }
        lastExpiryScanAt = System.currentTimeMillis()
        Log.i(TAG, "临期扫描完成：${targets.size} 个可用候选，跳过 $skippedToken 个过期 token")
        return targets
    }

    /** 未到扫描点时用内存读数；超过保鲜期或 token 不可用的候选直接不算。 */
    private fun cachedExpiryTargets(
        ctx: Context,
        metas: List<TraeAuthStore.AccountMeta>,
        fromUid: String,
        now: Long,
    ): List<ExpiryTarget> {
        val targets = ArrayList<ExpiryTarget>()
        for (m in metas) {
            if (m.uid == fromUid || !m.region.isSupported || isDemoted(m.uid)) continue
            if (TokenRenewal.isBlocked(ctx, m)) continue
            val c = TraeAuthStore.loadByUid(ctx, m.uid) ?: continue
            if (!TraeAuthApi.tokenUsable(c.accessToken, c.expiresAt)) continue
            val r = readings[m.uid] ?: continue
            if (now - r.atMs > EXPIRY_FRESH_MS) continue
            targets += ExpiryTarget(m.uid, r.value, r.expiresAt, r.soonest)
        }
        return targets
    }

    /**
     * 取指定账号的可用 access token；必要时续期。
     *
     * 续期实现已收进 [TraeAuthApi.validTokenForUid]（批量签到也要走同一条路）：
     * 锁内续期、不碰 active、不翻全局区域。这里只做"失败时退回旧 token 继续用"的兜底。
     */
    private fun tokenFor(ctx: Context, uid: String): String? = try {
        TraeAuthApi.validTokenForUid(ctx, uid, TraeAuthApi.RENEW_AHEAD_SEC)
    } catch (e: Exception) {
        Log.w(TAG, "取 token 异常 $uid: ${e.javaClass.simpleName}: ${e.message}")
        TraeAuthStore.loadByUid(ctx, uid)?.accessToken?.takeIf { it.isNotBlank() }
    }

    private fun publish(snapshot: Snapshot) {
        latest = snapshot
        listener?.let { l -> main.post { l(snapshot) } }
    }

    // ------------------------------------------------------------------
    // 自检
    // ------------------------------------------------------------------

    /**
     * 纯计算自检，App 启动时调用。
     *
     * 钉住的是"余额未知不换号"：`fetchUsage` 在任何失败路径都返回 null
     * （区域不支持 / 非 2xx / 字段缺失 / 异常），把它当 0 会让一次超时把好好的账号切走。
     */
    fun selfCheck() {
        check(TICK_MS == 5 * 60_000L) { "自检失败：积分轮询间隔应为 5 分钟（防高频上游请求）" }
        run {
            val uid = "model-cool-self-check"
            val t0 = 1_000_000L
            modelCooldowns.clear()
            markModelCooldown(uid, "m1", now = t0, durationMs = MODEL_COOLDOWN_MS)
            check(isModelCooled(uid, "m1", t0 + MODEL_COOLDOWN_MS - 1) &&
                !isModelCooled(uid, "m1", t0 + MODEL_COOLDOWN_MS) &&
                !isModelCooled(uid, "m2", t0 + 1) && !isModelCooled("other-$uid", "m1", t0 + 1)) {
                "自检失败：账号×模型冷却边界/模型隔离不对"
            }
            markModelCooldown(uid, "m1", now = t0, durationMs = 24 * 60 * 60_000L)
            check(!isModelCooled(uid, "m1", t0 + MODEL_COOLDOWN_MS + 1)) {
                "自检失败：账号×模型冷却必须封顶 15 分钟"
            }
            markModelCooldown(uid, "m2", now = t0)
            clearModelCooldown(uid, "m2")
            check(!isModelCooled(uid, "m2", t0 + 1)) { "自检失败：成功后应清除账号×模型冷却" }
            modelCooldowns.clear()
        }
        run {
            val t0 = 1_000L
            resetIpRiskStateForSelfCheck()
            noteDeniedUid("risk-a", t0)
            noteDeniedUid("risk-a", t0 + 1)
            check(!isIpRiskOpen(t0 + 2)) { "自检失败：同一账号重复 4011 不应触发同网络熔断" }
            noteDeniedUid("risk-b", t0 + 3)
            check(isIpRiskOpen(t0 + 3) && ipRiskRemainingMs(t0 + 3) == IP_RISK_FUSE_MS &&
                !isIpRiskOpen(t0 + 3 + IP_RISK_FUSE_MS)) {
                "自检失败：2 分钟内 2 个不同账号被拒应熔断 5 分钟并按时恢复"
            }
            resetIpRiskStateForSelfCheck()
            noteDeniedUid("risk-a", t0)
            noteDeniedUid("risk-b", t0 + IP_RISK_WINDOW_MS + 1)
            check(!isIpRiskOpen(t0 + IP_RISK_WINDOW_MS + 2)) {
                "自检失败：超过 2 分钟窗口的不同账号拒访不应触发熔断"
            }
            resetIpRiskStateForSelfCheck()
        }
        check(!shouldSwitch(null, 100, true)) { "自检失败：余额未知（null）不得触发换号" }
        check(shouldSwitch(100, 100, true)) { "自检失败：余额等于阈值应触发换号" }
        check(!shouldSwitch(101, 100, true)) { "自检失败：余额高于阈值不得触发换号" }
        check(shouldSwitch(0, 0, true)) { "自检失败：阈值 0 时余 0 应触发换号" }
        check(!shouldSwitch(1, 0, true)) { "自检失败：阈值 0 时余 1 不得触发换号" }
        check(!shouldSwitch(0, 0, false)) { "自检失败：总开关关闭时不得换号" }

        // 换号选人：到期优先，未知排后，余额只在到期打平时参与
        check(pickTarget(emptyList(), 10) == null) { "自检失败：无候选时不得选出账号" }
        check(pickTarget(listOf(Target("low", 5, 1L)), 5) == null) { "自检失败：余额不高于阈值不得入选" }
        check(
            pickTarget(
                listOf(Target("late", 300, 9_999_999L), Target("soon", 100, 1_000L)), 10
            ) == "soon"
        ) { "自检失败：余额少但到期早的应优先" }
        check(
            pickTarget(listOf(Target("unknown", 500, 0L), Target("soon", 50, 1_000L)), 10) == "soon"
        ) { "自检失败：到期未知不得压过有到期信息的账号" }
        check(
            pickTarget(listOf(Target("small", 50, 0L), Target("big", 500, 0L)), 10) == "big"
        ) { "自检失败：都未知时应比余额" }
        check(
            pickTarget(listOf(Target("b", 100, 1_000L), Target("a", 100, 1_000L)), 10) == "a"
        ) { "自检失败：全平时必须按 uid 定序，保证结果稳定" }

        // 临期主动切：严格 EDF、窗口、最低额度、当前必须更晚到期
        val t0 = 1_000_000L
        val h = 3_600_000L
        val win = 48 * h
        val active = t0 + 72 * h
        fun et(uid: String, bal: Long, hours: Long, amount: Long) =
            ExpiryTarget(uid, bal, t0 + hours * h, amount)
        check(pickExpiryTarget(listOf(et("a", 500, 2, 200)), 0L, 5, 100, t0, win) == null) {
            "自检失败：当前到期未知不得主动切"
        }
        check(pickExpiryTarget(listOf(et("a", 500, 2, 200)), active, 5, 100, t0, win) == "a") {
            "自检失败：窗口内、额度够、比当前早的应入选"
        }
        check(pickExpiryTarget(listOf(et("a", 500, 2, 50)), active, 5, 100, t0, win) == null) {
            "自检失败：最早一笔剩余低于门槛不得入选"
        }
        check(pickExpiryTarget(listOf(et("a", 4, 2, 200)), active, 5, 100, t0, win) == null) {
            "自检失败：余额不高于阈值不得入选"
        }
        check(pickExpiryTarget(listOf(et("a", 500, 50, 200)), active, 5, 100, t0, win) == null) {
            "自检失败：超出临期窗口不得入选"
        }
        check(pickExpiryTarget(listOf(et("late", 900, 4, 900), et("soon", 300, 2, 200)), active, 5, 100, t0, win) == "soon") {
            "自检失败：到期最早的优先，不按余额排"
        }
        check(pickExpiryTarget(listOf(et("sameB", 500, 2, 200), et("sameA", 500, 2, 200)), active, 5, 100, t0, win) == "sameA") {
            "自检失败：到期/额度全平时按 uid 定序"
        }
        check(pickExpiryTarget(listOf(et("same", 500, 2, 200)), t0 + 2 * h + 5 * 60_000L, 5, 100, t0, win) == null) {
            "自检失败：与当前到期相差不足 15 分钟不得切"
        }
    }
}
