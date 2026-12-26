package com.example.traework2api

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Token 续期编排：**到期前 7 天自动续期**（[TraeAuthApi.RENEW_AHEAD_SEC]）+ 按需手动「一键续期」。
 *
 * 为什么单独抽出来：
 *  - 「什么时候该续」「失败了怎么退避」「哪些号已经救不回来（需重新登录）」原来散落在
 *    TraeAuthApi / CreditMonitor / BatchCheckin / MainActivity 里，阈值各写各的（3600 / 3 天 / 1 小时）。
 *  - 7 天窗口比原来的 1 小时宽得多：只要失败没有门控，网关每个请求、监控每 30 秒都会重复轮换
 *    refresh token —— 所以状态机（dead / 退避 / 刚续期成功冷却）必须在**唯一入口**里生效。
 *
 * 存储：每个账号一份状态 `trae_renew_<uid>`（与账号数据同在 traework2api_prefs）。
 * 重新登录 / 导入覆盖 / 删除账号时由 [TraeAuthStore] 在同一个 commit 里清掉，避免旧标残留。
 * 到期时间本身仍只认账号索引里的 `expiresAt`（续期成功由 saveRenewal 原子回写）。
 */
object TokenRenewal {

    private const val TAG = "TokenRenewal"
    private const val PREFS = "traework2api_prefs"
    private const val KEY_SUMMARY = "trae_renew_last_summary"
    private const val KEY_LAST_SWEEP = "trae_renew_last_sweep_ms"

    /** 全账号巡检节流：网关运行中最多每 30 分钟扫一轮（没到期的账号纯本地判断，不发请求）。 */
    const val SWEEP_INTERVAL_MS = 30 * 60_000L
    /** 真正发生一次续期请求后，与下一个账号之间的间隔（串行、错峰，别把上游打成一串）。 */
    internal const val RENEW_ACCOUNT_GAP_MS = 600L
    /** 成功续期后的最短再次间隔：防上游返回的到期时间仍落在 7 天窗口内导致每请求反复轮换。 */
    internal const val MIN_OK_GAP_MS = 6 * 3600_000L
    /** 上游没给可用到期时间时的冷却：按"到期未知"处理，12 小时后再试（最多 2 次/天）。 */
    internal const val UNKNOWN_EXPIRY_COOLDOWN_MS = 12 * 3600_000L
    /** 到期未知但刚续期成功：这段时间内信任刚拿到的新 token（别因为 expiresAt=0 就判死）。 */
    internal const val TRUST_FRESH_MS = 24 * 3600_000L
    /** 手动连点保护：刚失败 30 秒内再点不重复打上游（退避时间本身对主动点击不生效）。 */
    internal const val MANUAL_RETRY_FLOOR_MS = 30_000L

    /** 瞬时失败退避阶梯：30 分钟 → 2 小时 → 6 小时 → 24 小时封顶。 */
    private val BACKOFF_MS = longArrayOf(30 * 60_000L, 2 * 3600_000L, 6 * 3600_000L, 24 * 3600_000L)

    internal const val ST_OK = "ok"
    internal const val ST_FAILED = "failed"
    internal const val ST_DEAD = "dead"
    internal const val ST_NO_REFRESH = "no_refresh"

    /** 批量/单账号结果分类。 */
    const val K_RENEWED = "renewed"
    const val K_SKIPPED = "skipped"
    const val K_WAITING = "waiting"
    const val K_FAILED = "failed"
    const val K_DEAD = "dead"
    const val K_NO_REFRESH = "no_refresh"

    /**
     * 单账号续期状态（持久化）。
     * [nextRetryAt] 只在两种情况下非 0：瞬时失败退避中；或"到期未知"成功后的冷却。
     */
    data class RenewState(
        val status: String = "",
        val lastAttemptAt: Long = 0L,
        val lastOkAt: Long = 0L,
        val lastError: String = "",
        val nextRetryAt: Long = 0L,
        val failCount: Int = 0,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("st", status).put("at", lastAttemptAt).put("ok", lastOkAt)
            .put("err", lastError).put("rt", nextRetryAt).put("fc", failCount)

        companion object {
            fun fromJson(o: JSONObject) = RenewState(
                status = o.optString("st", ""),
                lastAttemptAt = o.optLong("at", 0L),
                lastOkAt = o.optLong("ok", 0L),
                lastError = o.optString("err", ""),
                nextRetryAt = o.optLong("rt", 0L),
                failCount = o.optInt("fc", 0),
            )
        }
    }

    /** 一次批量里单个账号的结果。 */
    data class Item(val uid: String, val nickname: String, val kind: String, val message: String = "")

    /** 一轮续期（手动或自动巡检）的汇总；持久化给卡片显示"上次结果"。 */
    data class Summary(val atMs: Long, val manual: Boolean, val items: List<Item>) {
        val renewed: Int get() = items.count { it.kind == K_RENEWED }
        val skipped: Int get() = items.count { it.kind == K_SKIPPED }
        val failed: Int get() = items.count { it.kind == K_FAILED || it.kind == K_WAITING }
        val dead: Int get() = items.count { it.kind == K_DEAD || it.kind == K_NO_REFRESH }
        val allValid: Boolean get() = items.isNotEmpty() && items.all { it.kind == K_SKIPPED }
        /** 是否有需要用户知道的变化（决定自动巡检后要不要重绘界面）。 */
        val changed: Boolean get() = items.any { it.kind != K_SKIPPED }
    }

    /**
     * 界面展示状态（由 [uiStatus] 纯函数派生，列表 / 当前账号卡 / 详情页共用同一份，避免各算各的）。
     *
     * @param label 详情页 KV 的完整文案
     * @param tone "success" / "warning" / "error" / null
     * @param short 列表行副标题后缀；null = 正常不追加，保持行简洁
     * @param chip 当前账号卡 chip 文案（正常 = 「在线」）
     * @param chipTone "ok" / "warn" / "bad"
     * @param attention 是否需要提醒用户（列表排序不变，只影响提示）
     * @param dead 是否"需重新登录"（refresh 失效 / 无 refreshToken 且已过期）
     */
    data class UiStatus(
        val label: String,
        val tone: String?,
        val short: String?,
        val chip: String,
        val chipTone: String,
        val attention: Boolean,
        val dead: Boolean,
    )

    /** 单账号续期的决策（纯函数 [decide] 的输出）。 */
    internal sealed class Plan {
        data class Use(val token: String) : Plan()
        data class Skip(val token: String?, val kind: String, val message: String) : Plan()
        data class Renew(val refreshToken: String) : Plan()
    }

    /** 内部结果：item 给汇总/UI，token 给网关请求用（本次换到的或仍有效的旧 token）。 */
    private data class Outcome(val item: Item, val token: String?, val networked: Boolean = false)

    /** 全进程同一时刻只允许一轮批量续期（手动/自动共用）；单账号续期经 Gateway.locked 串行。 */
    val busy = AtomicBoolean(false)

    // ------------------------------------------------------------------
    // 状态读写
    // ------------------------------------------------------------------

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun stateOf(ctx: Context, uid: String): RenewState {
        val raw = prefs(ctx).getString(TraeAuthStore.renewKey(uid), null) ?: return RenewState()
        return runCatching { RenewState.fromJson(JSONObject(raw)) }.getOrDefault(RenewState())
    }

    private fun saveState(ctx: Context, uid: String, st: RenewState) {
        prefs(ctx).edit().putString(TraeAuthStore.renewKey(uid), st.toJson().toString()).commit()
    }

    /** 已确认 refresh 失效 / 无法续期：需要用户重新登录。 */
    fun isDead(ctx: Context, uid: String): Boolean = stateOf(ctx, uid).status == ST_DEAD

    /**
     * 自动换号 / 选号 / 扫描时是否应排除该账号：
     *  - 已标 DEAD（登录已失效；即使旧 token 还没到期，也不该把流量切过去等它死）
     *  - 无 refreshToken 且 token 已过期（同样救不回来）
     */
    fun isBlocked(ctx: Context, meta: TraeAuthStore.AccountMeta): Boolean {
        val st = stateOf(ctx, meta.uid)
        return st.status == ST_DEAD ||
            (st.status == ST_NO_REFRESH && TraeAuthApi.expiredWithin(meta.expiresAt, 0L))
    }

    // ------------------------------------------------------------------
    // 纯决策（自检直接调）
    // ------------------------------------------------------------------

    internal fun backoffMs(failCount: Int): Long =
        BACKOFF_MS[(failCount - 1).coerceIn(0, BACKOFF_MS.lastIndex)]

    /**
     * 是否该续期。顺序即优先级：
     *  1. 不在窗口内 → 直接用（绝大多数请求走这里）
     *  2. 已标 DEAD → 不再请求上游，只返回仍实际有效的旧 token
     *  3. 没有 refreshToken → 记为无法自动续期
     *  4. 刚续期成功（6 小时内）→ 不再换（防上游没推进到期时间造成反复轮换）
     *  5. 退避/冷却中 → 自动路径跳过；手动点击忽略退避（但 30 秒内不重复打）
     *  6. 其余 → 真正调 ExchangeToken
     */
    internal fun decide(
        accessToken: String,
        refreshToken: String,
        expiresAt: Long,
        state: RenewState,
        nowSec: Long,
        nowMs: Long,
        windowSec: Long = TraeAuthApi.RENEW_AHEAD_SEC,
        manual: Boolean = false,
    ): Plan {
        val usable = usableToken(accessToken, expiresAt, state.lastOkAt, nowMs)
        // 纯时间判断（用传入的 nowSec，不读系统时钟）：自检可以钉边界；语义与 expiredWithin 一致
        val due = expiresAt <= 0L || nowSec + windowSec >= expiresAt
        if (accessToken.isNotBlank() && !due) return Plan.Use(accessToken)
        if (state.status == ST_DEAD) return Plan.Skip(usable, K_DEAD, "登录已失效，需重新登录")
        if (refreshToken.isBlank()) return Plan.Skip(usable, K_NO_REFRESH, "缺少 refreshToken，无法自动续期")
        if (state.lastOkAt > 0L && nowMs - state.lastOkAt in 0 until MIN_OK_GAP_MS) {
            return Plan.Skip(usable, K_SKIPPED, "刚续期过")
        }
        if (state.nextRetryAt > nowMs) {
            if (!manual) return Plan.Skip(usable, K_WAITING, "退避中，稍后自动重试")
            if (nowMs - state.lastAttemptAt < MANUAL_RETRY_FLOOR_MS) {
                return Plan.Skip(usable, K_WAITING, "刚刚失败，请稍后再试")
            }
        }
        return Plan.Renew(refreshToken)
    }

    /**
     * 此刻还能用的 token：真实未过期，或"到期时间未知但刚续期成功"（信任窗口内有上限）。
     * 已过期 / 空 / 未知且从未续期 → null。
     */
    internal fun usableToken(accessToken: String, expiresAt: Long, lastOkAtMs: Long, nowMs: Long): String? {
        if (accessToken.isBlank()) return null
        // 纯时间判断（用传入的 nowMs）：真实未过期（expiresAt > 当前秒）才算可用，与 expiredWithin(exp, 0) 等价
        val nowSec = nowMs / 1000
        if (expiresAt > 0L && expiresAt > nowSec) return accessToken
        if (expiresAt <= 0L && lastOkAtMs > 0L && nowMs - lastOkAtMs in 0 until TRUST_FRESH_MS) {
            return accessToken
        }
        return null
    }

    /** 详情页 / 列表 / 卡片共用的状态派生（纯函数，自检直接钉边界）。 */
    internal fun uiStatus(expiresAt: Long, state: RenewState, nowSec: Long): UiStatus {
        val nowMs = nowSec * 1000
        val unknown = expiresAt <= 0L
        val expired = !unknown && expiresAt <= nowSec
        val due = !unknown && nowSec + TraeAuthApi.RENEW_AHEAD_SEC >= expiresAt

        if (state.status == ST_DEAD) {
            return if (expired) {
                // chip/subtitle 要短：当前账号卡右侧 chip 太宽会把副标题和 UID 挤换行
                UiStatus("已过期 · 需重新登录", "error", "已过期", "重新登录", "bad", true, true)
            } else {
                UiStatus("续期失效 · 需重新登录", "error", "需重新登录", "重新登录", "bad", true, true)
            }
        }
        if (state.status == ST_NO_REFRESH) {
            return when {
                expired -> UiStatus("已过期 · 无法续期，需重新登录", "error", "已过期", "重新登录", "bad", true, true)
                due || unknown -> UiStatus("无法自动续期 · 到期后需重新登录", "warning", "无法自动续期", "无法续期", "warn", true, false)
                else -> UiStatus("有效", "success", null, "在线", "ok", false, false)
            }
        }
        if (state.status == ST_FAILED && (expired || due || unknown)) {
            return if (expired) {
                UiStatus("已过期 · 续期失败，稍后重试", "error", "已过期", "已过期", "bad", true, false)
            } else {
                UiStatus("续期失败 · 稍后自动重试", "warning", "Token 续期失败", "续期失败", "warn", true, false)
            }
        }
        if (unknown) {
            val fresh = state.lastOkAt > 0L && nowMs - state.lastOkAt in 0 until TRUST_FRESH_MS
            return if (fresh) {
                UiStatus("已续期 · 到期时间未知", null, null, "在线", "ok", false, false)
            } else {
                UiStatus("未知（无到期信息）", null, null, "在线", "ok", false, false)
            }
        }
        if (expired) {
            return UiStatus("已过期 · 待续期", "error", "已过期", "已过期", "bad", true, false)
        }
        if (due) {
            val remain = expiresAt - nowSec
            val days = remain / 86400
            val rl = if (days >= 1) "剩 $days 天" else "剩不足 1 天"
            return UiStatus("$rl · 到期前 7 天自动续期", "warning", "Token $rl", "Token 将到期", "warn", true, false)
        }
        return UiStatus("有效", "success", null, "在线", "ok", false, false)
    }

    fun uiStatus(ctx: Context, meta: TraeAuthStore.AccountMeta): UiStatus =
        uiStatus(meta.expiresAt, stateOf(ctx, meta.uid), System.currentTimeMillis() / 1000)

    // ------------------------------------------------------------------
    // 单账号 / 批量续期
    // ------------------------------------------------------------------

    /**
     * 真正的续期动作（**必须在 `Gateway.locked` 内**：refresh 轮换只能串行）。
     * 任何异常都在这里转成状态 + item，不再向外抛。
     */
    private fun renewOneLocked(ctx: Context, uid: String, manual: Boolean): Outcome {
        val session = TraeAuthStore.loadSessionByUid(ctx, uid)
        if (session !is TraeAuthStore.SessionResult.Success) {
            return Outcome(Item(uid, uid, K_SKIPPED, "账号不存在或凭据解不开"), null)
        }
        val cred = session.cred
        val name = cred.nickname.ifBlank { uid }
        val st = stateOf(ctx, uid)
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000
        return when (val p = decide(
            cred.accessToken, cred.refreshToken, cred.expiresAt, st, nowSec, nowMs,
            TraeAuthApi.RENEW_AHEAD_SEC, manual,
        )) {
            is Plan.Use -> Outcome(Item(uid, name, K_SKIPPED, "无需续期"), p.token)
            is Plan.Skip -> Outcome(Item(uid, name, p.kind, p.message), p.token)
            is Plan.Renew -> performRenewLocked(ctx, session, st, name, nowMs)
        }
    }

    private fun performRenewLocked(
        ctx: Context,
        session: TraeAuthStore.SessionResult.Success,
        st: RenewState,
        name: String,
        nowMs: Long,
    ): Outcome {
        val cred = session.cred
        val uid = cred.uid
        val nowSec = nowMs / 1000
        val ex = try {
            TraeAuthApi.exchangeToken(cred.refreshToken, cred.region)
        } catch (e: Exception) {
            if (e is TraeAuthApi.ExchangeException && e.kind == TraeAuthApi.ExchangeErrorKind.AUTH_DEAD) {
                saveState(ctx, uid, st.copy(
                    status = ST_DEAD, lastAttemptAt = nowMs, lastError = "登录已失效",
                    nextRetryAt = 0L, failCount = 0,
                ))
                Log.w(TAG, "账号 $uid 续期被拒（refresh 失效），已标注需重新登录")
                return Outcome(Item(uid, name, K_DEAD, "登录已失效，需重新登录"), null, networked = true)
            }
            val fails = (st.failCount + 1).coerceAtMost(99)
            val wait = backoffMs(fails)
            val msg = friendlyError(e)
            saveState(ctx, uid, st.copy(
                status = ST_FAILED, lastAttemptAt = nowMs, lastError = msg,
                nextRetryAt = nowMs + wait, failCount = fails,
            ))
            Log.w(TAG, "账号 $uid 续期失败（第 $fails 次，${wait / 60_000} 分钟后重试）: ${e.javaClass.simpleName}: ${e.message}")
            return Outcome(Item(uid, name, K_FAILED, msg), TraeAuthApi.fallbackTokenIfValid(cred.accessToken, cred.expiresAt), networked = true)
        }
        // 到期时间：上游没给/给了已过去的时间 → 存"未知(0)"并进冷却（12h），别沿用旧值造成每请求重复轮换
        val newExp = ex.expiresAt?.takeIf { it > nowSec + 60 } ?: 0L
        val expOk = newExp > 0L
        val renewed = cred.copy(
            accessToken = ex.accessToken,
            refreshToken = ex.refreshToken ?: cred.refreshToken,
            expiresAt = newExp,
        )
        return when (val r = TraeAuthStore.saveRenewal(ctx, renewed, session.accessCipher, session.refreshCipher)) {
            TraeAuthStore.StoreResult.Success -> {
                val newState = st.copy(
                    status = ST_OK, lastAttemptAt = nowMs, lastOkAt = nowMs,
                    lastError = if (expOk) "" else "上游未返回到期时间",
                    nextRetryAt = if (expOk) 0L else nowMs + UNKNOWN_EXPIRY_COOLDOWN_MS,
                    failCount = 0,
                )
                saveState(ctx, uid, newState)
                Log.i(TAG, "账号 $uid 续期成功 (新exp=$newExp, refresh轮换=${ex.refreshToken != null})")
                Outcome(
                    Item(uid, name, K_RENEWED, if (expOk) "续期成功" else "续期成功（到期时间未知）"),
                    ex.accessToken, networked = true,
                )
            }
            TraeAuthStore.StoreResult.CasConflict -> {
                Log.w(TAG, "账号 $uid 续期结果作废：凭据已被替换（重新登录/其它续期先完成）")
                // 不写状态：新登录已在同一 commit 里清过状态键，写了反而给新凭据留旧标
                Outcome(Item(uid, name, K_SKIPPED, "凭据已更新，跳过"), ex.accessToken, networked = true)
            }
            TraeAuthStore.StoreResult.NotFound ->
                Outcome(Item(uid, name, K_SKIPPED, "账号已删除"), null, networked = true)
            else -> {
                Log.w(TAG, "账号 $uid 续期写回失败：$r")
                Outcome(Item(uid, name, K_FAILED, "保存失败（存储异常）"), ex.accessToken, networked = true)
            }
        }
    }

    /** 网关 / 签到 / 监控走这里：调用方必须已持有 `Gateway.locked`。返回可用 token 或 null。 */
    internal fun ensureForSessionLocked(
        ctx: Context,
        session: TraeAuthStore.SessionResult.Success,
        windowSec: Long,
    ): String? {
        val cred = session.cred
        val st = stateOf(ctx, cred.uid)
        val nowMs = System.currentTimeMillis()
        val plan = decide(
            cred.accessToken, cred.refreshToken, cred.expiresAt, st, nowMs / 1000, nowMs,
            windowSec, manual = false,
        )
        return when (plan) {
            is Plan.Use -> plan.token
            is Plan.Skip -> plan.token
            is Plan.Renew -> {
                val out = performRenewLocked(ctx, session, st, cred.nickname.ifBlank { cred.uid }, nowMs)
                out.token ?: TraeAuthApi.fallbackTokenIfValid(cred.accessToken, cred.expiresAt)
            }
        }
    }

    /** 指定 uid 版本：调用方必须已持有 `Gateway.locked`。 */
    internal fun ensureForUidLocked(ctx: Context, uid: String, windowSec: Long): String? {
        val session = TraeAuthStore.loadSessionByUid(ctx, uid)
        if (session !is TraeAuthStore.SessionResult.Success) return null
        return ensureForSessionLocked(ctx, session, windowSec)
    }

    /** 账号详情页「立即续期」：自己进锁跑单个账号（由调用方占用 [busy]）。 */
    fun renewSingleHeld(ctx: Context, uid: String, manual: Boolean = true): Item =
        Gateway.locked { renewOneLocked(ctx, uid, manual).item }

    /**
     * 跑一轮全账号（**调用方已占用 [busy]**）。
     * 未到窗口的账号纯本地判断（跳过、不发请求）；真正发请求的账号之间串行间隔 [RENEW_ACCOUNT_GAP_MS]。
     */
    internal fun runBatchHeld(
        ctx: Context,
        manual: Boolean,
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
    ): Summary {
        val metas = Gateway.locked { TraeAuthStore.list(ctx) }
        val items = ArrayList<Item>(metas.size)
        var lastNetworked = false
        for ((idx, meta) in metas.withIndex()) {
            if (lastNetworked) {
                var stop = false
                try {
                    Thread.sleep(RENEW_ACCOUNT_GAP_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    stop = true
                }
                if (stop) break
            }
            val outcome: Outcome = try {
                if (!meta.region.canLogin) {
                    Outcome(Item(meta.uid, meta.nickname.ifBlank { meta.uid }, K_SKIPPED, "该区域不支持续期"), null)
                } else {
                    Gateway.locked { renewOneLocked(ctx, meta.uid, manual) }
                }
            } catch (e: Exception) {
                Log.w(TAG, "账号 ${meta.uid} 续期异常: ${e.javaClass.simpleName}: ${e.message}")
                val st = stateOf(ctx, meta.uid)
                val fails = (st.failCount + 1).coerceAtMost(99)
                val wait = backoffMs(fails)
                val msg = friendlyError(e)
                saveState(ctx, meta.uid, st.copy(
                    status = ST_FAILED, lastAttemptAt = System.currentTimeMillis(), lastError = msg,
                    nextRetryAt = System.currentTimeMillis() + wait, failCount = fails,
                ))
                Outcome(Item(meta.uid, meta.nickname.ifBlank { meta.uid }, K_FAILED, msg), null)
            }
            lastNetworked = outcome.networked
            items += outcome.item
            onProgress?.invoke(idx + 1, metas.size)
        }
        val summary = Summary(System.currentTimeMillis(), manual, items)
        saveSummary(ctx, summary)
        return summary
    }

    /** 手动一键续期（按需）：调用方在主线程 CAS 占用 [busy] 后在线程里调；结束时由调用方释放。 */
    fun runManualHeld(ctx: Context, onProgress: ((done: Int, total: Int) -> Unit)? = null): Summary {
        return try {
            runBatchHeld(ctx, manual = true, onProgress = onProgress)
        } finally {
            markSweepDone(ctx)
        }
    }

    /**
     * 自动巡检（进 App / 网关监控 tick 调用）：节流 [SWEEP_INTERVAL_MS]、签到中跳过、已有任务跳过。
     * 只续"到期前 7 天内 / 已过期 / 到期未知 / 到重试时间"的账号，其余纯本地跳过。
     */
    fun autoSweep(ctx: Context): Summary? {
        if (BatchCheckin.busy.get()) return null
        if (System.currentTimeMillis() - lastSweepAt(ctx) < SWEEP_INTERVAL_MS) return null
        if (!busy.compareAndSet(false, true)) return null
        try {
            // 拿到 busy 后再判一次：并发调用者可能刚跑完一轮
            if (System.currentTimeMillis() - lastSweepAt(ctx) < SWEEP_INTERVAL_MS) return null
            markSweepDone(ctx)
            val s = runBatchHeld(ctx, manual = false, onProgress = null)
            Log.i(TAG, "自动巡检完成：成功 ${s.renewed}，跳过 ${s.skipped}，失败 ${s.failed}，需重新登录 ${s.dead}")
            return s
        } catch (e: Exception) {
            Log.w(TAG, "自动巡检异常: ${e.javaClass.simpleName}: ${e.message}")
            return null
        } finally {
            busy.set(false)
        }
    }

    private fun lastSweepAt(ctx: Context): Long = prefs(ctx).getLong(KEY_LAST_SWEEP, 0L)

    private fun markSweepDone(ctx: Context) {
        prefs(ctx).edit().putLong(KEY_LAST_SWEEP, System.currentTimeMillis()).apply()
    }

    // ------------------------------------------------------------------
    // 上次结果（卡片"上次检查/一键续期"行）
    // ------------------------------------------------------------------

    private fun saveSummary(ctx: Context, s: Summary) {
        val arr = JSONArray()
        s.items.forEach {
            arr.put(JSONObject().put("u", it.uid).put("n", it.nickname).put("k", it.kind).put("m", it.message))
        }
        val obj = JSONObject().put("at", s.atMs).put("manual", s.manual).put("items", arr)
        prefs(ctx).edit().putString(KEY_SUMMARY, obj.toString()).apply()
    }

    fun lastSummary(ctx: Context): Summary? {
        val raw = prefs(ctx).getString(KEY_SUMMARY, null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            val arr = o.optJSONArray("items") ?: JSONArray()
            val items = (0 until arr.length()).mapNotNull { i ->
                val it = arr.optJSONObject(i) ?: return@mapNotNull null
                Item(
                    it.optString("u", ""), it.optString("n", ""),
                    it.optString("k", K_SKIPPED), it.optString("m", ""),
                )
            }
            Summary(o.optLong("at", 0L), o.optBoolean("manual", false), items)
        }.getOrNull()
    }

    /** 一键续期完成后的 toast 文案（纯函数；自检钉住口径，别出现"成功 0"这种别扭说法）。 */
    fun summaryText(s: Summary): String {
        if (s.items.isEmpty()) return "没有可检查的账号"
        if (s.allValid) return "全部账号 Token 有效，无需续期"
        val parts = ArrayList<String>(4)
        if (s.renewed > 0) parts += "成功 ${s.renewed}"
        if (s.skipped > 0) parts += "跳过 ${s.skipped}"
        if (s.failed > 0) parts += "失败 ${s.failed}"
        if (s.dead > 0) parts += "需重新登录 ${s.dead}"
        return "Token 续期完成：" + parts.joinToString("、")
    }

    /** 异常 → 给人看的短句（英文异常信息只进日志，不上界面）。 */
    internal fun friendlyError(e: Exception): String = when (e) {
        is SocketTimeoutException -> "请求超时"
        is TraeAuthApi.ExchangeException ->
            if (e.message?.contains("http 429") == true) "请求过于频繁" else "上游服务异常"
        is IOException -> "网络异常"
        else -> "续期异常"
    }

    // ------------------------------------------------------------------
    // 自检（纯计算，不碰 KeyStore / 网络 / Context）
    // ------------------------------------------------------------------

    fun selfCheck() {
        val nowSec = 1_800_000_000L
        val nowMs = nowSec * 1000L
        val day = 86400L
        check(TraeAuthApi.RENEW_AHEAD_SEC == 7L * day) { "自检失败：续期窗口必须写死 7 天" }
        check(!TraeAuthStore.isLegacyDeviceProofKey(TraeAuthStore.renewKey("1234567890123456"))) {
            "自检失败：续期状态键不得命中旧 DeviceProof 清理规则"
        }
        val empty = RenewState()

        // 1) 窗口边界：> 7 天不续；刚好 7 天 / 6 天 / 已过期 / 未知都要续
        check(decide("tok", "ref", nowSec + 7 * day + 60, empty, nowSec, nowMs) is Plan.Use) {
            "自检失败：7 天窗口外不得续期"
        }
        check(decide("tok", "ref", nowSec + 7 * day - 60, empty, nowSec, nowMs) is Plan.Renew) {
            "自检失败：7 天内必须进入续期"
        }
        check(decide("tok", "ref", nowSec + 7 * day, empty, nowSec, nowMs) is Plan.Renew) {
            "自检失败：刚好剩 7 天应算进入窗口"
        }
        check(decide("tok", "ref", nowSec - 1, empty, nowSec, nowMs) is Plan.Renew) {
            "自检失败：已过期且有 refreshToken 应尝试续期"
        }
        check(decide("tok", "ref", 0L, empty, nowSec, nowMs) is Plan.Renew) {
            "自检失败：到期未知应尝试续期"
        }

        // 2) DEAD：自动与手动都不再打上游；旧 token 真实有效时继续用
        val dead = RenewState(status = ST_DEAD)
        val deadExpired = decide("tok", "ref", nowSec - 10, dead, nowSec, nowMs)
        check(deadExpired is Plan.Skip && deadExpired.kind == K_DEAD && deadExpired.token == null) {
            "自检失败：已标死的过期账号必须跳过且不返回 token"
        }
        val deadValid = decide("tok", "ref", nowSec + 3 * day, dead, nowSec, nowMs, manual = true)
        check(deadValid is Plan.Skip && deadValid.kind == K_DEAD && deadValid.token == "tok") {
            "自检失败：已标死但 token 仍有效时应继续用旧 token（手动也不重打上游）"
        }

        // 3) 无 refreshToken
        val noRef = decide("tok", "", nowSec + day, empty, nowSec, nowMs)
        check(noRef is Plan.Skip && noRef.kind == K_NO_REFRESH && noRef.token == "tok") {
            "自检失败：无 refreshToken 且 token 未过期应保留旧 token 并标 no_refresh"
        }

        // 4) 刚续期成功 6 小时内不重复换（防到期时间没推进导致风暴）
        val justOk = RenewState(status = ST_OK, lastOkAt = nowMs - 60_000L)
        val recent = decide("tok", "ref", nowSec + day, justOk, nowSec, nowMs)
        check(recent is Plan.Skip && recent.kind == K_SKIPPED) { "自检失败：刚续期成功 6 小时内不得重复续期" }
        val recentUnknown = decide("tok", "ref", 0L, justOk, nowSec, nowMs)
        check(recentUnknown is Plan.Skip && recentUnknown.token == "tok") {
            "自检失败：到期未知但刚续期成功应信任新 token"
        }
        check(usableToken("tok", 0L, nowMs - 25 * 3600_000L, nowMs) == null) {
            "自检失败：到期未知且超过信任窗口的 token 不得返回"
        }

        // 5) 瞬时失败退避：自动等退避；手动忽略退避但 30 秒内不重复打
        val failed = RenewState(status = ST_FAILED, failCount = 1, lastAttemptAt = nowMs - 5_000L, nextRetryAt = nowMs + 25 * 60_000L)
        val autoWait = decide("tok", "ref", nowSec + 2 * day, failed, nowSec, nowMs)
        check(autoWait is Plan.Skip && autoWait.kind == K_WAITING && autoWait.token == "tok") {
            "自检失败：退避期内自动路径应跳过（并保留未过期旧 token）"
        }
        val manualFloor = decide("tok", "ref", nowSec + 2 * day, failed, nowSec, nowMs, manual = true)
        check(manualFloor is Plan.Skip && manualFloor.kind == K_WAITING) {
            "自检失败：手动点击在失败 30 秒内不应重复打上游"
        }
        val manualLater = decide(
            "tok", "ref", nowSec + 2 * day,
            failed.copy(lastAttemptAt = nowMs - 60_000L), nowSec, nowMs, manual = true,
        )
        check(manualLater is Plan.Renew) { "自检失败：手动点击应允许重试（超过 30 秒保护）" }

        // 6) 退避阶梯
        check(backoffMs(1) == 30 * 60_000L && backoffMs(2) == 2 * 3_600_000L &&
            backoffMs(3) == 6 * 3_600_000L && backoffMs(4) == 24 * 3_600_000L &&
            backoffMs(99) == 24 * 3_600_000L && backoffMs(0) == 30 * 60_000L) {
            "自检失败：退避阶梯应为 30m→2h→6h→24h 封顶"
        }

        // 7) UI 状态派生
        val far = uiStatus(nowSec + 10 * day, empty, nowSec)
        check(far.label == "有效" && far.tone == "success" && far.short == null && far.chip == "在线" && !far.attention) {
            "自检失败：远未到期应显示有效且不打扰列表"
        }
        val soon = uiStatus(nowSec + 3 * day, empty, nowSec)
        check(soon.attention && soon.tone == "warning" && soon.short != null && soon.chipTone == "warn") {
            "自检失败：7 天内到期应有提醒"
        }
        val expiredPending = uiStatus(nowSec - 10, empty, nowSec)
        check(expiredPending.attention && !expiredPending.dead && expiredPending.label.contains("待续期")) {
            "自检失败：刚过期应先标待续期，不能直接判需重新登录"
        }
        val deadExpiredUi = uiStatus(nowSec - 10, dead, nowSec)
        check(deadExpiredUi.dead && deadExpiredUi.chip == "重新登录" && deadExpiredUi.tone == "error") {
            "自检失败：DEAD 过期账号必须标需重新登录"
        }
        val deadValidUi = uiStatus(nowSec + 3 * day, dead, nowSec)
        check(deadValidUi.dead && deadValidUi.attention) { "自检失败：DEAD 未过期也应有提醒" }
        val failedUi = uiStatus(nowSec - 10, RenewState(status = ST_FAILED), nowSec)
        check(!failedUi.dead && failedUi.label.contains("续期失败")) {
            "自检失败：瞬时失败不能标成需重新登录"
        }
        val noRefUi = uiStatus(nowSec - 10, RenewState(status = ST_NO_REFRESH), nowSec)
        check(noRefUi.dead) { "自检失败：无 refreshToken 且过期应标需重新登录" }
        val unknownUi = uiStatus(0L, empty, nowSec)
        check(unknownUi.label.contains("未知") && !unknownUi.dead) { "自检失败：到期未知应如实写未知" }

        // 8) 汇总口径
        val sum = Summary(nowMs, true, listOf(
            Item("a", "A", K_RENEWED), Item("b", "B", K_SKIPPED), Item("c", "C", K_WAITING),
            Item("d", "D", K_DEAD), Item("e", "E", K_NO_REFRESH),
        ))
        check(sum.renewed == 1 && sum.skipped == 1 && sum.failed == 1 && sum.dead == 2 && sum.changed) {
            "自检失败：汇总计数口径不对"
        }
        check(Summary(nowMs, false, listOf(Item("a", "A", K_SKIPPED))).allValid) {
            "自检失败：全部跳过应视为无需续期"
        }

        // 9) 完成文案
        check(summaryText(Summary(nowMs, true, listOf(Item("a", "A", K_SKIPPED)))) == "全部账号 Token 有效，无需续期") {
            "自检失败：全部跳过时应说无需续期"
        }
        val mixedText = summaryText(Summary(nowMs, true, listOf(
            Item("a", "A", K_RENEWED), Item("b", "B", K_FAILED), Item("c", "C", K_DEAD),
        )))
        check(mixedText == "Token 续期完成：成功 1、失败 1、需重新登录 1") {
            "自检失败：完成文案不应出现 0 项或串项：$mixedText"
        }

        // 10) 异常文案不能漏出英文类名
        check(friendlyError(SocketTimeoutException("x")) == "请求超时") { "自检失败：超时文案" }
    }
}