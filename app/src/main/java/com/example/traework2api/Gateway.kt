package com.example.traework2api

import android.content.Context
import java.util.UUID

/**
 * 本地网关的**业务持有者**：跑不跑、凭证从哪来、失败怎么换号。
 *
 * 为什么单独抽出来、而不是留在 MainActivity 或 [GatewayService] 里：
 *  - Android 的保活机制（前台服务 / 通知 / 唤醒锁）属于 [GatewayService]，
 *    与"网关跑不跑"无关 —— 分开后两边各自只有一个理由变更。
 *  - ⚠️ 这里**一律只用 applicationContext**。旧代码把这些 provider 建在 MainActivity 里、
 *    捕获了 Activity；保活之后服务会比 Activity 活得更久，那就是长驻内存泄漏。
 */
object Gateway {
    private const val TAG = "Gateway"
    private const val PREFS = "traework2api_prefs"
    private const val KEY_TEMP_SELECT = "route_temp_select_enabled"
    private const val KEY_FAILOVER = "route_failover_enabled"
    /** 局域网访问开关：默认开 = 监听 0.0.0.0（同网段设备可用本地 Key 访问）；可手动关闭改为仅 127.0.0.1。 */
    private const val KEY_LAN_ACCESS = "route_lan_access_enabled"
    private const val ROUTE_SWITCH_DEFAULT = false
    private const val LAN_ACCESS_DEFAULT = true

    /**
     * 串行化「取凭证 + 续期」。refresh token 是**轮换**的：并发续期会让先换到的那个失效。
     * MainActivity 的"登录后主动续期"也必须走 [locked]，否则会和这里的 credProvider 撞车。
     */
    private val tokenLock = Any()

    @Volatile
    private var server: LocalFakeServer? = null

    val isRunning: Boolean get() = server?.isRunning == true

    /**
     * 最近一次启动失败的人话原因；null = 没有失败记录，或已成功启动。
     *
     * 为什么必须有它：端口被占时 `LocalFakeServer.start()` 会抛 `IOException`，而它以前
     * 一路冒到 `GatewayService.onStartCommand` → **未捕获 → 进程崩溃**。表现是"每次打开 App
     * 都闪退"，用户连"端口被占"这个可能性都猜不到。现在在这里兜住并把原因留给界面。
     */
    @Volatile
    var lastStartError: String? = null
        private set

    /** 供 MainActivity 的主动续期复用同一把锁（别再加第二把：轮换只允许一个续期在跑）。 */
    fun <T> locked(block: () -> T): T = synchronized(tokenLock) { block() }

    /** 生成本地 API Key（`sk-` + 32 位十六进制，长度固定，界面不会因轮换变形）。 */
    private fun newApiKey(): String = "sk-" + UUID.randomUUID().toString().replace("-", "")

    /** 本地 API Key（与上游 access_token 是两套）。首次访问生成并持久化。 */
    fun apiKey(ctx: Context): String {
        val prefs = ctx.getSharedPreferences("traework2api_prefs", Context.MODE_PRIVATE)
        prefs.getString("local_api_key", null)?.takeIf { it.isNotBlank() }?.let { return it }
        val key = newApiKey()
        // **首次生成必须用 commit()**，不能用 apply()：apply 是异步落盘，
        // 若进程在写盘前被杀（冷启动时很常见），下次会**重新生成一个 key** ——
        // 所有已经填好 key 的客户端全部 401，而现象是"昨天能用今天不能"，极难定位。
        // 一次同步 IO 换掉整类事故，值得。
        prefs.edit().putString("local_api_key", key).commit()
        return key
    }

    /**
     * 刷新本地 API Key：生成新 key → 同步落盘 → 立刻推给**正在运行**的网关。
     *
     * 为什么需要它：key 一旦泄露（截图、填进公开仓库的配置），以前唯一的补救是
     * 「清除应用数据」，那会把账号、模型缓存、调用记录一起清掉。轮换只换这一把 key。
     *
     * 不重启服务：重启会掐断正在转发的请求，而且端口重绑有 EADDRINUSE 风险；
     * [LocalFakeServer.updateApiKey] 是热更新，旧 key 对下一个请求即失效。
     * 与 [start]/[stop] 同为 `@Synchronized`：避免「start 刚拿旧 key 建好服务、还没挂到
     * [server]，刷新已写完盘」的竞态（窗口极短，但加个锁就能彻底没有）。
     *
     * @return 新 key（明文只返回给调用方展示，不写日志）；写盘失败返回 null 且不改运行中的网关。
     */
    @Synchronized
    fun rotateApiKey(ctx: Context): String? {
        val key = newApiKey()
        val prefs = ctx.getSharedPreferences("traework2api_prefs", Context.MODE_PRIVATE)
        // 落盘同样用 commit() 并检查结果：写盘失败时若只换内存，界面显示新 key、重启后又变回旧 key。
        if (!prefs.edit().putString("local_api_key", key).commit()) return null
        server?.updateApiKey(key)
        return key
    }

    /**
     * 幂等启动：已在跑就直接返回 true。
     * 重复 start 会去抢同一个端口 → `EADDRINUSE` 崩掉，所以这道闸必须留着。
     *
     * @return true = 端口已监听（或本来就在跑）；false = 启动失败，原因见 [lastStartError]。
     *   **绝不抛异常**：调用方是 `GatewayService.onStartCommand`，抛出去就是进程崩溃。
     */
    @Synchronized
    private fun routePrefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 请求前临时选号（不改 active）：默认关闭。 */
    fun isTempSelectEnabled(ctx: Context): Boolean =
        routePrefs(ctx).getBoolean(KEY_TEMP_SELECT, ROUTE_SWITCH_DEFAULT)

    fun setTempSelectEnabled(ctx: Context, enabled: Boolean) {
        routePrefs(ctx).edit().putBoolean(KEY_TEMP_SELECT, enabled).apply()
    }

    /** 失败后自动换号（切 active）：默认关闭。 */
    fun isFailoverEnabled(ctx: Context): Boolean =
        routePrefs(ctx).getBoolean(KEY_FAILOVER, ROUTE_SWITCH_DEFAULT)

    fun setFailoverEnabled(ctx: Context, enabled: Boolean) {
        routePrefs(ctx).edit().putBoolean(KEY_FAILOVER, enabled).apply()
    }

    /** 是否允许局域网/同网段设备访问本地网关（监听 0.0.0.0）。默认开，可手动关闭改为仅监听 127.0.0.1。 */
    fun isLanEnabled(ctx: Context): Boolean =
        routePrefs(ctx).getBoolean(KEY_LAN_ACCESS, LAN_ACCESS_DEFAULT)

    fun setLanEnabled(ctx: Context, enabled: Boolean) {
        routePrefs(ctx).edit().putBoolean(KEY_LAN_ACCESS, enabled).apply()
    }

    /** 自动选号候选：受支持区域（当前为国服）、未全局冷却、该模型未 4011 冷却、且不是"需重新登录"的死号。 */
    internal fun isChooserCandidate(ctx: Context, meta: TraeAuthStore.AccountMeta, model: String = ""): Boolean =
        meta.region.isSupported && !CreditMonitor.isDemoted(meta.uid) &&
            !CreditMonitor.isModelCooled(meta.uid, model) &&
            !TokenRenewal.isBlocked(ctx, meta)

    fun start(ctx: Context): Boolean {
        if (isRunning) return true
        val app = ctx.applicationContext
        // 装入磁盘模型缓存。**必须在这里也调一次**（幂等），不能只靠 MainActivity.onCreate：
        // 服务会被 START_STICKY / 看门狗在**没有 Activity 的新进程**里拉起来，
        // 那时 ModelsRepo.dynamic 为 null → /v1/models 返回空表 → 客户端"获取模型失败"。
        // 这正是 v0.4.8 修过的同一个症状的残余路径。
        ModelsRepo.init(app)
        // 无 Activity 的服务进程也要清一次 0.4.74 遗留 DeviceProof 残留（幂等；账号/token 不动）。
        TraeAuthStore.cleanupLegacyDeviceProof(app)
        val s = LocalFakeServer(apiKey(app), bindLan = isLanEnabled(app))
        s.usageRecorder = { model, uid, usage, ms, ok, err ->
            UsageStore.record(
                app, model, uid,
                usage?.optInt("prompt_tokens", 0) ?: 0,
                usage?.optInt("completion_tokens", 0) ?: 0,
                usage?.optInt("total_tokens", 0) ?: 0,
                ms, ok, err ?: "",
                // 成功但没有 usage = 上游没给 token 数。要单独标记：否则它会以 0 token 落盘，
                // 与"真的 0 token"混在一起，把均值/成本统计拉偏，用户也会以为请求没生效。
                usageMissing = ok && usage == null
            )
        }
        // 上游排队提示：走全局单条弹窗（App 外显示，首次立刻后每 20 秒一条最新合并名次、每次停 2 秒），
// 不写进回复正文。多个请求同时排队时合并成一条显示。
        s.onQueue = { model, ahead, key ->
            android.util.Log.i(TAG, "上游排队中（$model），前面还有 $ahead 个")
            QueuePopup.update(app, key, ahead)
        }
        s.onQueueEnd = { key -> QueuePopup.remove(key) }
        // 每次转发前取「当下有效」的凭证（必要时续期）。服务是长驻的、token 会过期，
        // 不能只在启动/登录/切账号时推一次快照（那样跑够 14 天后全是 401）。
        //
        // **一次快照贯穿**：uid / regionId / accessToken 全部来自同一个
        // [TraeAuthStore.loadActiveSession] 结果，中间不再二次 `load()` ——
        // 否则"续期用 A 的 token、取凭证拿到 B 的 region"会打到错误的 host。
        s.credProvider = {
            locked {
                val session = TraeAuthStore.loadActiveSession(app)
                if (session !is TraeAuthStore.SessionResult.Success) null
                else {
                    val token = TraeAuthApi.ensureValidToken(app, session, TraeAuthApi.RENEW_AHEAD_SEC)
                    if (token.isNullOrBlank()) null else session.cred.copy(accessToken = token)
                }
            }
        }
        // 故障转移：上游**还没吐正文**就失败（token 死了的 401 / 限流 429 / 5xx）时换另一个账号重试一次。
        // 换号会**真的切过去并持久化** —— 否则下一个请求还拿同一个死账号去撞墙。
        // 过滤 CreditMonitor 标了冷却的账号：它刚因低余额被切走，换回它只会让账号来回跳。
        s.failoverProvider = failover@{ failedUid, err, model ->
            if (!isFailoverEnabled(app)) return@failover null
            // 按错误类型决定处置：限流（429）要顺手把这个账号标冷却，
            // 否则换号只是把同一个尖峰挪到另一个账号上，下一轮又选回它。
            val action = LocalFakeServer.classifyUpstreamError(err)
            if (action == LocalFakeServer.Companion.UpstreamAction.COOLDOWN) {
                CreditMonitor.markCooldown(failedUid)
                android.util.Log.i(TAG, "转发失败($err) 属限流，账号 $failedUid 冷却 10 分钟")
            }
            val next = TraeAuthStore.pickFailoverCandidate(
                TraeAuthStore.list(app).filterNot {
                    CreditMonitor.isDemoted(it.uid) || CreditMonitor.isModelCooled(it.uid, model) ||
                        TokenRenewal.isBlocked(app, it)
                },
                failedUid,
            ) ?: return@failover null
            android.util.Log.i(TAG, "转发失败($err, $action)，自动换到账号 ${next.uid}(${next.regionId})")
            locked {
                TraeAuthStore.setActive(app, next.uid)
                // 必须同步区域：否则会拿新账号的 token 打旧区域的 host
                TraeAuthStore.syncRegionToActiveAccount(app)
                TraeAuthApi.restartWithValidToken(app, skewSec = TraeAuthApi.RENEW_AHEAD_SEC)
                    ?.let { t -> TraeAuthStore.load(app)?.let { c -> c.copy(accessToken = t) } }
            }
        }
        // 换号也没救活 → 切回用户原来选的账号（否则账号会在请求间来回跳）
        // 例外：原账号刚被判低余额（CreditMonitor 冷却中）。回滚它 = 下一轮 monitor 又把它切走，
        // 两个机制会每 30 秒对着掰一次。宁可停在当前号上，让错误如实报给客户端。
        s.failoverRollback = { originalUid ->
            if (CreditMonitor.isDemoted(originalUid)) {
                android.util.Log.i(TAG, "原账号 $originalUid 处于低余额冷却期，不回滚")
            } else {
                android.util.Log.i(TAG, "换号后仍失败，切回原账号 $originalUid")
                locked {
                    TraeAuthStore.setActive(app, originalUid)
                    TraeAuthStore.syncRegionToActiveAccount(app)
                }
            }
        }
        // 本地按账号排队用的可用账号数量：只统计受支持区域（国服）且未冷却的账号。
        s.accountCountProvider = {
            runCatching { TraeAuthStore.list(app).size }.getOrDefault(0)
        }
        s.usableAccountCountProvider = {
            val metas = runCatching { TraeAuthStore.list(app) }.getOrDefault(emptyList())
            metas.count { isChooserCandidate(app, it) }
        }
        // 多账号优先选空闲账号；全部满载时选排队人数更少的账号。只取本次请求用的凭证，不切 active。
        // 候选必须同时满足：受支持区域（当前仅国服）、未冷却、能取得非空 token；无效候选继续尝试下一个。
        s.accountChooser = choose@{ current, limit, model ->
            if (!isTempSelectEnabled(app)) return@choose null
            if (!current.region.isSupported) return@choose null
            val usable = runCatching { TraeAuthStore.list(app) }.getOrDefault(emptyList())
                .filter { isChooserCandidate(app, it, model) }
            if (usable.isEmpty()) return@choose null
            val curUsable = usable.firstOrNull { it.uid == current.uid }
            // 当前号仍可用且有空槽 → 保持当前号；当前号已冷却 → 即使只剩 1 个可用号也要切过去。
            if (curUsable != null && TraeUpstream.hasIdleSlot(current.region, current.uid, limit)) return@choose null
            val others = usable.filter { it.uid != current.uid }
            if (others.isEmpty()) return@choose null
            val idle = others.filter { TraeUpstream.hasIdleSlot(it.region, it.uid, limit) }
            val candidates = if (idle.isNotEmpty()) idle else when {
                curUsable == null -> listOfNotNull(
                    others.minByOrNull { TraeUpstream.waiterCount(it.region, it.uid) },
                )
                else -> {
                    val best = others.minByOrNull { TraeUpstream.waiterCount(it.region, it.uid) }
                    val curWait = TraeUpstream.waiterCount(current.region, current.uid)
                    if (best != null && TraeUpstream.waiterCount(best.region, best.uid) < curWait) {
                        listOf(best)
                    } else emptyList()
                }
            }
            for (picked in candidates) {
                val token = try {
                    TraeAuthApi.validTokenForUid(app, picked.uid, TraeAuthApi.RENEW_AHEAD_SEC)
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "可用账号 ${picked.uid} 取 token 失败: ${e.javaClass.simpleName}: ${e.message}")
                    null
                }
                if (token.isNullOrBlank()) continue
                val cred = TraeAuthStore.loadByUid(app, picked.uid) ?: continue
                if (cred.accessToken.isNotBlank()) return@choose cred.copy(accessToken = token)
            }
            null
        }
        server = s
        val ok = try {
            s.start()
            lastStartError = null
            true
        } catch (e: Exception) {
            // 端口被占（EADDRINUSE）/ 绑不上 0.0.0.0 / 权限问题都落在这里。
            // 必须把异常**兜住**：它是从 onStartCommand 调过来的，冒出去就是整个进程崩。
            server = null
            lastStartError = "端口 ${LocalFakeServer.PORT} 无法监听（可能被其它 App 占用）：" +
                "${e.javaClass.simpleName} ${e.message.orEmpty()}".trim()
            android.util.Log.e(TAG, "网关启动失败 → $lastStartError", e)
            false
        }
        if (!ok) return false
        // 积分监测线程随网关起停：只有网关在跑（才可能消耗积分）时它才有意义。
        // 注意它内部只做「锁内读本地 → 锁外发网络」，绝不在 tokenLock 内做网络请求。
        CreditMonitor.start(app)
        android.util.Log.i(TAG, "网关已启动，${if (isLanEnabled(app)) "局域网可访问 0.0.0.0" else "仅本机 127.0.0.1"}:${LocalFakeServer.PORT}")
        return true
    }

    /** 幂等停止：没启动时调用也安全（用户可能没开就退出）。 */
    @Synchronized
    fun stop() {
        CreditMonitor.stop()
        QueuePopup.hide()
        server?.stop()
        server = null
        // 清掉上次的失败原因：用户主动停掉服务后，界面不该再顶着一条过期的"启动失败"。
        lastStartError = null
        android.util.Log.i(TAG, "网关已停止")
    }

    /**
     * 自检：本地 API Key 必须**多次取值一致且非空**。
     *
     * 为什么值得钉：key 一旦变成"每次访问都重新生成"，所有已经填了 key 的客户端
     * 全部 401，而且现象是"昨天能用今天不能"，极难定位。
     */
    fun selfCheck(ctx: Context) {
        val a = apiKey(ctx)
        check(a.isNotBlank() && a.startsWith("sk-")) { "自检失败：本地 API Key 格式不对" }
        check(a == apiKey(ctx)) { "自检失败：本地 API Key 不稳定（每次取值都变会让所有客户端 401）" }
        // 自动选号只允许受支持区域（当前仅国服）；国际服账号不得进入候选或抬高并发上限。
        val cnMeta = TraeAuthStore.AccountMeta("1234567890123456", "cn", TraeRegion.CN.id, 0L)
        val sgMeta = TraeAuthStore.AccountMeta("6543210987654321", "intl", TraeRegion.SG.id, 0L)
        check(isChooserCandidate(ctx, cnMeta) && !isChooserCandidate(ctx, sgMeta)) {
            "自检失败：自动选号只应接受受支持区域（CN）账号"
        }
        check(listOf(sgMeta, cnMeta).filter { isChooserCandidate(ctx, it) } == listOf(cnMeta)) {
            "自检失败：国际服账号不得进入自动选号候选"
        }
        val coolModel = "selfcheck-cool-model"
        val otherModel = "selfcheck-other-model"
        CreditMonitor.markModelCooldown(cnMeta.uid, coolModel)
        check(!isChooserCandidate(ctx, cnMeta, coolModel) && isChooserCandidate(ctx, cnMeta, otherModel)) {
            "自检失败：账号×模型 4011 冷却只应屏蔽该模型，不影响同账号其它模型"
        }
        CreditMonitor.clearModelCooldown(cnMeta.uid, coolModel)
        check(!ROUTE_SWITCH_DEFAULT && LAN_ACCESS_DEFAULT && KEY_TEMP_SELECT != KEY_FAILOVER &&
            KEY_LAN_ACCESS != KEY_FAILOVER && KEY_LAN_ACCESS != KEY_TEMP_SELECT) {
            "自检失败：转发选号默认关闭、局域网访问默认开启且键名独立"
        }
        QueuePopup.selfCheck()
        KeepAliveReceiver.selfCheck()
        // 注意：这里**不要**顺手调 ModelsRepo.init() —— 它会装入磁盘缓存，
        // 而 MainActivity.onCreate 的 ModelsRepo.selfCheck() 断言"初始必须为空"，
        // 两个自检的先后顺序就成了隐性依赖。缓存装在 Gateway.start() 里（幂等）即可。
    }
}
