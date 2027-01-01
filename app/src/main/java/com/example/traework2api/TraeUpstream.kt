package com.example.traework2api

import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Request.Builder
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

/**
 * 单次客户端请求共享的传输尝试预算（P1-2）。
 * LocalFakeServer 每个客户端请求新建一个 [CancelSignal]，换号重试复用同一个 → 初始请求、
 * 传输重试、function 候选切换、agent-v3 回落与换号首次尝试全部共享这 3 次出站 HTTP 上限。
 */
internal class RequestBudget {
    companion object {
        const val MAX_ATTEMPTS = 3
        private const val RETRY_FIRST_MS = 400L
        private const val RETRY_SECOND_MS = 1200L
        private const val JITTER_MAX_MS = 200L
    }

    private var attempts = 0
    private var retries = 0
    private var session = ""

    /** 最近一次失败（预算耗尽后的换号入口直接补这个错误）。 */
    @Volatile
    var lastError: String? = null
        private set

    val remaining: Int get() = synchronized(this) { (MAX_ATTEMPTS - attempts).coerceAtLeast(0) }
    val transportRetries: Int get() = synchronized(this) { retries }

    /** 每个客户端请求只生成一次 session_id（客户端显式给了就用客户端的），跨直连/agent-v3/重试/换号保持。 */
    fun sessionId(explicit: String = ""): String = synchronized(this) {
        if (session.isEmpty()) session = explicit.ifBlank { java.util.UUID.randomUUID().toString() }
        session
    }

    /** 尝试一次出站 HTTP：预算不足返回 false（不得再发起请求）。 */
    fun tryConsume(): Boolean = synchronized(this) {
        if (attempts >= MAX_ATTEMPTS) false else { attempts++; true }
    }

    fun recordFailure(err: String) {
        if (err.isNotBlank()) lastError = err
    }

    /** 请求级退避档位：第一次重试 400ms、第二次 1200ms，各加 0–200ms jitter。 */
    fun nextRetryDelayMs(
        jitterMs: Long = ThreadLocalRandom.current().nextLong(0L, JITTER_MAX_MS + 1),
    ): Long = synchronized(this) {
        val base = if (retries == 0) RETRY_FIRST_MS else RETRY_SECOND_MS
        retries++
        base + jitterMs.coerceIn(0L, JITTER_MAX_MS)
    }
}

/** 一次出站传输尝试：共享请求级 session_id，并记录首个完整 SSE 事件是否已到达。 */
internal class Attempt(val sessionId: String) {
    @Volatile
    var firstEvent: Boolean = false
        private set

    /** 非 2xx 时抓取的白名单诊断头（x-tt-logid / x-tt-trace-id / x-dsa-origin-status），只进失败日志。 */
    @Volatile
    var diag: String = ""

    fun onFirstEvent() { firstEvent = true }
}

/**
 * 首事件看门狗：从发请求开始计时，到首个完整 SSE 事件（含排队/agent_identity）为止；
 * 超时调用 [onTimeout] 取消本次 Call。daemon 线程 + CountDownLatch，首事件或 finally disarm
 * 立即退出，不留下长期定时器。
 */
internal class FirstEventWatchdog(
    timeoutMs: Long,
    private val onTimeout: () -> Unit,
) {
    private val latch = CountDownLatch(1)
    private val fired = AtomicBoolean(false)

    init {
        thread(name = "first-event-watchdog", isDaemon = true) {
            try {
                if (!latch.await(timeoutMs.coerceAtLeast(0), TimeUnit.MILLISECONDS) &&
                    fired.compareAndSet(false, true)) {
                    onTimeout()
                }
            } catch (_: InterruptedException) { }
        }
    }

    val timedOut: Boolean get() = fired.get()
    fun firstEvent() { latch.countDown() }
    fun disarm() { latch.countDown() }
}

/**
 * 空闲看门狗：每次 [kick] 重置计时，[disarm] 后永久停止。
 * 用于 agent-v3 首事件之后：排队/心跳事件只 kick（保持等待），真正正文/工具/用量/完成事件才 disarm。
 */
internal class IdleWatchdog(
    private val timeoutMs: Long,
    private val onTimeout: () -> Unit,
) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var lastKickNanos = System.nanoTime()
    private var disarmed = false
    private var fired = false

    init {
        thread(name = "idle-watchdog", isDaemon = true) {
            var shouldFire = false
            try {
                lock.lock()
                try {
                    while (!disarmed && !fired) {
                        val remainNanos = timeoutMs * 1_000_000L - (System.nanoTime() - lastKickNanos)
                        if (remainNanos <= 0L) {
                            fired = true
                            shouldFire = true
                            break
                        }
                        changed.awaitNanos(remainNanos)
                    }
                } finally {
                    lock.unlock()
                }
            } catch (_: InterruptedException) {
                return@thread
            }
            if (shouldFire) onTimeout()
        }
    }

    val timedOut: Boolean get() {
        lock.lock()
        try { return fired } finally { lock.unlock() }
    }

    fun kick() {
        lock.lock()
        try {
            if (!disarmed && !fired) {
                lastKickNanos = System.nanoTime()
                changed.signalAll()
            }
        } finally { lock.unlock() }
    }

    fun disarm() {
        lock.lock()
        try {
            disarmed = true
            changed.signalAll()
        } finally { lock.unlock() }
    }
}

/** 看门狗超时（首事件前）统一映射为 silent；取消优先，首事件后保持原错误。 */
internal fun mapSilentError(
    err: String?,
    timedOut: Boolean,
    firstEvent: Boolean,
    cancelled: Boolean,
    silent: String,
): String? = when {
    err == null -> null
    cancelled -> "cancelled"
    timedOut && !firstEvent -> silent
    else -> err
}

private val IO_EXCEPTION_NAMES = setOf(
    "IOException", "InterruptedIOException", "SocketTimeoutException", "ConnectException",
    "UnknownHostException", "SocketException", "SSLException", "SSLHandshakeException",
    "SSLPeerUnverifiedException", "EOFException", "ProtocolException", "StreamResetException",
)

/** P1-2 可重试的传输失败：仅连接/IO 异常、HTTP 502/503/504、首事件前静默/中断。 */
internal fun isRetryableTransportError(err: String?): Boolean {
    if (err == null) return false
    return when (err) {
        "solo:http:502", "solo:http:503", "solo:http:504",
        "agent:http:502", "agent:http:503", "agent:http:504",
        "solo:silent", "agent:silent",
        "interrupted", "agent:interrupted",
        -> true
        else -> (err.startsWith("solo:exception:") || err.startsWith("agent:exception:")) &&
            err.substringAfterLast(':') in IO_EXCEPTION_NAMES
    }
}

/**
 * 上游请求取消信号：客户端断开/取消对话时调用 [cancel]，
 * 立即 cancel 已注册的 OkHttp Call —— 阻塞在排队或读 SSE 的线程会立刻抛异常退出，
 * 不会再占着连接位（悬浮窗「转发中」计数）和排队列表。
 */
class CancelSignal {
    @Volatile
    var isCancelled: Boolean = false
        private set
    private val calls = ArrayList<okhttp3.Call>()
    private val cancelLatch = CountDownLatch(1)

    /** 本次客户端请求共享的传输尝试预算（随请求生命周期走，换号复用同一个 CancelSignal）。 */
    internal val requestBudget = RequestBudget()

    fun register(call: okhttp3.Call) {
        val cancelNow = synchronized(this) {
            if (isCancelled) true else { calls.add(call); false }
        }
        if (cancelNow) runCatching { call.cancel() }
    }

    @Synchronized
    fun unregister(call: okhttp3.Call) {
        calls.remove(call)
    }

    fun cancel() {
        val pending: List<okhttp3.Call> = synchronized(this) {
            if (isCancelled) emptyList() else {
                isCancelled = true
                ArrayList(calls).also { calls.clear() }
            }
        }
        cancelLatch.countDown()
        for (c in pending) runCatching { c.cancel() }
    }

    /**
     * 等待 [timeoutMs] 或直到 [cancel] 被调用。返回 true = 已取消/线程被中断（退避必须立即停止），
     * false = 正常等满。用于 P1-2 传输退避等待，点「停止」不用等满 400/1200ms。
     */
    fun awaitCancelled(timeoutMs: Long): Boolean {
        val stopped = try {
            cancelLatch.await(timeoutMs.coerceAtLeast(0), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            true
        }
        return stopped || isCancelled
    }
}

private const val QUEUE_WAIT_MS = 60_000L
private const val QUEUE_POLL_MS = 150L

/**
 * 单账号的本地并发闸门：名额按 [limit] 动态判断（1 路或 2 路），多出来的请求按 FIFO 公平排队。
 * 等待期间每 [QUEUE_POLL_MS] 醒一次检查取消/超时，客户端断开不用等满 60 秒。
 */
internal class AccountGate {
    enum class Result { OK, CANCELLED, TIMEOUT }

    private class Waiter

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val waiters = java.util.ArrayDeque<Waiter>()
    private var active = 0

    fun acquire(limit: Int, cancel: CancelSignal?, timeoutMs: Long = QUEUE_WAIT_MS): Result {
        if (cancel?.isCancelled == true) return Result.CANCELLED
        val max = limit.coerceAtLeast(1)
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0))
        val me = Waiter()
        var queued = false
        lock.lock()
        try {
            if (waiters.isEmpty() && active < max) {
                active++
                return Result.OK
            }
            waiters.addLast(me)
            queued = true
            while (true) {
                if (cancel?.isCancelled == true) return Result.CANCELLED
                val remain = deadlineNanos - System.nanoTime()
                if (remain <= 0) return Result.TIMEOUT
                if (waiters.peekFirst() === me && active < max) {
                    waiters.removeFirst()
                    queued = false
                    active++
                    return Result.OK
                }
                try {
                    changed.awaitNanos(minOf(remain, TimeUnit.MILLISECONDS.toNanos(QUEUE_POLL_MS)))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return Result.CANCELLED
                }
            }
        } finally {
            if (queued) {
                waiters.remove(me)
                changed.signalAll()
            }
            lock.unlock()
        }
    }

    fun release() {
        lock.lock()
        try {
            if (active <= 0) return
            active--
            changed.signalAll()
        } finally {
            lock.unlock()
        }
    }

    /** 当前是否有空闲名额（没有等待者且在途数未满）。 */
    fun hasIdleSlot(limit: Int): Boolean {
        val max = limit.coerceAtLeast(1)
        lock.lock()
        try { return waiters.isEmpty() && active < max } finally { lock.unlock() }
    }

    fun waiterCount(): Int {
        lock.lock()
        try { return waiters.size } finally { lock.unlock() }
    }
}

/**
 * Trae 上游公共层：请求体校验/改写（[prepareBody]）、模型表（[fetchModels]）、
 * 额度/签到（ug 系列）、OpenAI 流内错误帧（[errorFrame]）。
 *
 * 聊天转发：CN/SG 先走直连 `llm_utils_chat`；仅 CN 个人账号在零 choices 的 4011 后可尝试一次
 * agent-v3 create_agent_task。绝不回落 remote/v1 云端沙箱；remote/v1 仅保留模型目录 [EP_CATALOG] 读取。
 * ⚠️ 直连必须带 `X-Device-Id`（见 [solo]）：缺它或形状非法是已确认的 4011 诱因，
 * 但合法身份也可能因账号状态、并发或时间窗等原因收到 4011，不能当作充分保证。
 * 注意：traeToken 绝不落日志/源码/Git。
 */
object TraeUpstream {

    /** 日志 tag（任务书要求用 `TraeUpstream:*`；**只打模型名，绝不打 token**）。 */
    private const val TAG = "TraeUpstream"

    /** 首事件（首个完整 SSE 事件，含排队/agent_identity）静默阈值（P1-2）；t3 记录各模型耗时后再校准。 */
    internal const val FIRST_EVENT_TIMEOUT_MS = 15_000L
    /** agent-v3 首事件静默阈值：实测健康首事件 P90≈2.8s、max≈4.5s，异常窗 ≥15s 零事件，单独取 8s。 */
    internal const val AGENT_FIRST_EVENT_TIMEOUT_MS = 8_000L
    /** 同一逻辑调用内首帧静默最多原地重试 1 次，避免连续多次长静默占死本地并发名额；总出站仍受 RequestBudget 约束。 */
    internal const val MAX_SILENT_RETRIES = 1

    // host 随区域变化，统一从 TraeRegion 取（见该文件；国内版为已实测值）。
    //
    // ⚠️ **不要在长流程里反复读这些 getter**：`TraeRegion.current` 会被 UI 线程改写
    // （切账号 → `syncRegionToActiveAccount`、复制登录链接 → `TraeRegion.set`），
    // 而本文件的方法跑在服务连接线程上、单次请求可长达 180s。中途翻面 = 一次 CN 分支
    // 的请求把 CN token 发往 SG host（区域串号，见 [chatStream] 的快照写法）。
    // 规则：**每个对外方法入口快照一次区域，之后全程用局部值**。
    private val region: TraeRegion get() = TraeRegion.current
    private val AGENT_HOST: String get() = region.agentHost
    private val UG_HOST: String get() = region.ugHost

    const val EP_MODELS = "/api/ide/v1/get_detail_param"
    /**
     * 远端名录：官方客户端「模型选择器」真正读的那一份，按 function 分组。
     * 只用于拉模型名单/顺序，不是聊天接口（remote/v1 聊天与云端沙箱已删除）。
     *
     * 详细表（[EP_MODELS]）永远比它多（内部件 `title_generation` / `input_optimization`…）或少
     * （主 function 下没有 `deepseek-v4.1-flash-1214` 等 5 个），所以**名单与顺序以它为准**，
     * 详细表只用来补倍率/会员/促销标签（见 [fetchModels]）。
     */
    const val EP_CATALOG = "/api/remote/v1/models"
    /** 直连聊天端点（CN/SG 单 POST）。必须带保守形状的 `X-Device-Id`（见 [solo]）。 */
    const val EP_CHAT = "/api/agent/v3/llm_utils_chat"
    const val EP_CHECKIN_STATUS = "/trae/api/v2/ug/checkin_credits/status"
    const val EP_CLAIM = "/trae/api/v2/ug/checkin_credits/claim"
    const val EP_ENT_USAGE = "/trae/api/v2/pay/ide_user_ent_usage"

    /**
     * 「快到期」的前瞻窗口：7 天。
     *
     * 不用 3 天：签到包是一天一个、到期日一天一天往后排（实测 33 个包里 26 个签到包
     * 的`end_time`从 11-27 一路排到 12-27）。只看 3 天会把"再过 5 天就作废"的额度
     * 判成没风险，那条"先花快过期的"规则就永远不触发。
     */
    private const val EXPIRY_WINDOW_MS = 7L * 24 * 3600 * 1000


    const val APP_ID = "6eefa01c-1036-4c7e-9ca5-d891f63bfcd8"
    const val IDE_VERSION = TraeRegion.IDE_VERSION
    /**
     * 上游按版本码**决定给哪张模型配置表**（2026-12-16 实测，同一账号同一 function）：
     * `20260716` 时 `solo_agent` 只有 53 项、没有 `deepseek-v4.1-flash-1214`；`20260820` 多出
     * `qwen3.8-flash`；`20261001` 多出 `Kuka-T`；`20261201` 起 86 项、官方 24 个模型齐全。
     * 拿旧版本码调新模型不报 HTTP 错误，而是流内 `code=4001` —— **列表和实际可用性是同一张表**，
     * 所以版本码必须跟着官方客户端走，不能停在旧值。
     */
    const val IDE_VERSION_CODE = "20261201"
    const val DEVICE_BRAND = "83DG"
    const val OS_VERSION = "Windows 11 Pro"
    /**
     * 上游 function 值。**必须 `solo_work_remote`**：
     *
     * 实测（2026-09-25，CN 账号）新模型（`deepseek-v4.1-flash` / `glm-5.3` / `step-5-preview`）
     * **只挂在 `solo_work_remote` 下**；用老的 `solo_work_lite` 打它们一律 `error code=4001
     * param is invalid`。反过来旧 12 个模型在 `solo_work_remote` 下逐个实测全部正常，
     * 工具调用也无回归 —— 所以全局换过来是"白捡"新模型。
     */
    const val FUNCTION = "solo_work_remote"

    /** 官方客户端「内置模型」用的 function：24 个模型全在这一组（远端名录与详细表都是）。 */
    const val AGENT_FUNCTION = "solo_agent"

    /** 合法模型 id 形状（上游 `config_name` 就是这套字符集，含 `o4-mini` 这类名字）。 */
    private val MODEL_ID_RE = Regex("^[A-Za-z0-9._-]{1,64}$")

    /** [resolveModel] 的结果：Ok = 当前目录内的合法 id；Rejected = 本地 400，不得转发上游。 */
    sealed class ModelResolution {
        data class Ok(val model: String) : ModelResolution()
        data class Rejected(val code: String, val message: String) : ModelResolution()
    }

    /**
     * 解析客户端请求里的 `model`（0.4.81）。纯函数，只读传入的 [catalog]（默认当前模型目录，
     * 不内置静态兜底表）：
     *  - 目录为空（或没有非空 id）→ 拒绝 `model_catalog_not_ready`（fail-closed，不拿任何模型打上游）；
     *  - 缺失/空白 → 回落目录内第一个 `member_only != true` 的条目，没有则目录第一条；
     *  - 形状非法（不匹配 [MODEL_ID_RE]）→ 拒绝 `invalid_model`，不再回落成另一个模型；
     *  - 形状合法但不在目录 `id` 列表（精确匹配、区分大小写）→ 拒绝 `model_not_found`：
     *    显式请求未知模型时静默换模型会误导客户端与用量，还会让上游回 4011/4001 触发 10 分钟冷却。
     */
    internal fun resolveModel(requested: String, catalog: JSONArray = ModelsRepo.current()): ModelResolution {
        val ids = ArrayList<String>()
        var first: String? = null
        var free: String? = null
        for (i in 0 until catalog.length()) {
            val m = catalog.optJSONObject(i) ?: continue
            val id = m.optString("id", "")
            if (id.isBlank()) continue
            ids.add(id)
            if (first == null) first = id
            if (free == null && !m.optBoolean("member_only", false)) free = id
        }
        if (ids.isEmpty()) {
            return ModelResolution.Rejected(
                "model_catalog_not_ready",
                "模型目录尚未加载，请先在 App「模型」页刷新模型目录后重试",
            )
        }
        val model = requested.trim()
        if (model.isEmpty()) return ModelResolution.Ok(free ?: first!!)
        if (!MODEL_ID_RE.matches(model)) {
            return ModelResolution.Rejected("invalid_model", "模型名非法：${model.take(40)}")
        }
        if (model !in ids) {
            return ModelResolution.Rejected(
                "model_not_found",
                "模型不存在或不在当前模型目录：$model（当前目录 ${ids.size} 个，请从 /v1/models 选择）",
            )
        }
        return ModelResolution.Ok(model)
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .build()

    /**
     * 额度/签到接口专用 client：**读超时 15 秒**，不是 180。
     *
     * 为什么必须分开：`ug()` 是轻请求（一个 JSON 空 body），却一直蹭聊天那个 180s 的 client。
     * 批量签到时「每账号 3 次 ug」× 180s = 单账号最坏 9 分钟，10 个账号直接超出
     * `CheckinReceiver` 的 2 分钟唤醒锁与广播预算 —— 签到被系统腰斩，用户第二天发现"漏签"。
     * 15s 对额度查询极其宽松（实测正常在 1s 内），超时就是真的连不上，早失败更好。
     */
    private val ugClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /** OpenAI 请求体 → Trae 请求体（原地改写）。[quiet] 供自检调用：不把预期内的告警写进用户可见日志。 */
    fun prepareBody(raw: JSONObject, quiet: Boolean = false): JSONObject {
        raw.put("stream", true)
        raw.put("function", FUNCTION)

        if (raw.has("messages")) {
            val msgs = raw.getJSONArray("messages")
            for (i in 0 until msgs.length()) {
                val m = msgs.optJSONObject(i) ?: continue
                val role = m.optString("role", "")
                if (role == "assistant" && m.has("tool_calls")) {
                    val kept = JSONArray()
                    val tcs = m.getJSONArray("tool_calls")
                    for (j in 0 until tcs.length()) {
                        val tc = tcs.optJSONObject(j) ?: continue
                        val fn = tc.optJSONObject("function")
                        if (fn != null) { tc.put("function_call", fn); tc.remove("function") }
                        val fc = tc.optJSONObject("function_call")
                        if (fc != null && fc.optString("name", "").trim().isEmpty()) continue
                        kept.put(tc)
                    }
                    if (kept.length() == 0) m.remove("tool_calls") else m.put("tool_calls", kept)
                }
                if (m.has("content") && !m.isNull("content") && m.get("content") is String) {
                    m.put("content", JSONArray()
                        .put(JSONObject().put("type", "text").put("text", m.getString("content"))))
                }
            }
        }

        val model = raw.optString("model", "").trim()
        // **模型名是信任边界**：它来自客户端请求体，会被原样写进 `config_name`/`model` 后
        // POST 到上游。调用方（LocalFakeServer）已先经 [resolveModel] 把 model 解析为当前目录内
        // 的 id 并本地拒绝非法/未知值；这里保留形状断言作最后一道防御，绝不回落到任何默认模型。
        // 自检也要走这条路径（否则断言测的不是真代码），quiet 时不打日志。
        if (!MODEL_ID_RE.matches(model)) {
            if (!quiet) android.util.Log.w(TAG, "模型名非法: ${model.take(40)}")
            throw IllegalArgumentException("模型名非法：${model.take(40)}")
        }
        raw.put("config_name", model)
        raw.put("model", model)

        normalizeToolChoice(raw)
        normalizeTools(raw)
        return raw
    }

    private fun normalizeToolChoice(obj: JSONObject) {
        val suppress = { obj.remove("tools"); obj.remove("functions") }
        if (!obj.has("tool_choice")) return
        val tc = obj.get("tool_choice")
        when (tc) {
            is String -> {
                if (tc.trim().equals("none", true)) { obj.remove("tool_choice"); suppress() }
            }
            is JSONObject -> {
                when (tc.optString("type", "").lowercase().trim()) {
                    "none" -> { obj.remove("tool_choice"); suppress() }
                    "auto", "required" -> obj.put("tool_choice", tc.optString("type").lowercase().trim())
                    "function" -> {
                        var name = tc.optJSONObject("function")?.optString("name", "") ?: ""
                        if (name.isEmpty()) name = tc.optString("name", "")
                        name = name.trim()
                        obj.put("tool_choice", if (name.isNotEmpty()) name else "auto")
                    }
                    else -> obj.remove("tool_choice")
                }
            }
            else -> obj.remove("tool_choice")
        }
    }

    private fun normalizeTools(obj: JSONObject) {
        if (!obj.has("tools")) return
        val list = obj.optJSONArray("tools") ?: return
        if (list.length() == 0) { obj.remove("tools"); return }
        val out = JSONArray()
        for (i in 0 until list.length()) {
            val t = list.optJSONObject(i) ?: continue
            val fn = t.optJSONObject("function") ?: continue
            val params = fn.opt("parameters")
            if (params is JSONObject) fn.put("parameters", params.toString())
            out.put(t)
        }
        if (out.length() == 0) obj.remove("tools") else obj.put("tools", out)
    }

    /**
     * SOLO 请求头（chat / fetchModels 共用；token 只进内存，不落盘日志）。
     *
     * [region] 必须由调用方**在入口快照好再传进来**，不能在这里读全局 —— 见文件头
     * 关于 `region` getter 的说明（长流程中途翻面会把 token 发到错误区域）。
     */
    private fun Builder.solo(token: String, stream: Boolean, uid: String = "", region: TraeRegion = TraeRegion.current): Builder {
        if (stream) header("Accept", "text/event-stream") else header("Accept", "application/json")
        val b = header("Content-Type", "application/json")
            .header("User-Agent", "Trae/$IDE_VERSION")
            .header("Authorization", "Cloud-IDE-JWT $token")
            .header("X-Cloudide-Token", token)
            .header("X-Ide-Token", token)
        // reference headers.go:26-28 对 SOLO 请求必带 X-Uid（空则不带）。
        // 缺这个头时上游会接受连接却不返回任何数据（聊天请求挂死）。
        if (uid.isNotBlank()) {
            b.header("X-Uid", uid)
            // 缺失/非法设备号是已确认的 4011 诱因；合法号只排除这一类病因，不保证免除其它 4011。
            // 本地生成域保守取 <= 2^52-2；这是本地策略，不宣称上游精确阈值就在这里。
            val deviceId = deviceIdFor(uid)
            check(isConservativeDeviceId(deviceId)) { "派生的 X-Device-Id 超出本地保守生成域" }
            b.header("X-Device-Id", deviceId)
        }
        return b
            .header("X-App-Id", APP_ID)
            .header("X-App-Version", "default")
            .header("X-Ide-Version", IDE_VERSION)
            .header("X-Ide-Version-Code", IDE_VERSION_CODE)
            .header("X-App-Version-Code", IDE_VERSION_CODE)
            .header("X-Ide-Version-Type", "stable")
            .header("X-Device-Type", "windows")
            .header("X-OS-Version", OS_VERSION)
            .header("X-Device-Brand", DEVICE_BRAND)
            .header("Request-Traffic-Type", "prod")
    }

    /** ug 接口（usage / checkin status / claim）headers + 出参 JSON；token 只进内存。
     *
     * 头集合逐条对齐参考实现 `luckymiaow/trae-mate`（`checkin.rs::build_headers`，
     * 源头 `inlayin/trae-check` + `device_proxy`）—— 那是**实测能签到成功**的一套。
     * 关键：三个配套设备标识都必须带，缺任一个上游仍判为"共用设备"→ 9074。
     */
    private fun ug(token: String, url: String, uid: String, region: TraeRegion = TraeRegion.current): JSONObject? {
        val b = Request.Builder().url(url)
            .post("{}".toRequestBody("application/json".toMediaType()))
            .header("Authorization", "Cloud-IDE-JWT $token")
            .header("Accept", "*/*")
            .header("Content-Type", "application/json")
            .header("User-Agent", "VSCode 1.107.1 (TRAE SOLO CN)")
            .header("X-Market-Client-Id", "VSCode 1.107.1")
            .header("X-Market-User-Id", marketUserIdFor(uid))
            .header("X-Device-Id", deviceIdFor(uid))
            .header("Vscode-Sessionid", sessionIdFor(uid))
            .header("X-Lgw-Req-Sdk-Type", "3")
            .header("Package-Type", "stable_cn")
            .header("X-Lscbd-Aid", "787976")
            .header("X-Lscbd-Platform", "windows")
            .header("App-Version", "0.1.45")
            .header("X-Tt-Trace-Id", "00-" + uuidNoDash().substring(0, 16) + "-01")
            .header("X-Request-Id", java.util.UUID.randomUUID().toString())
            .header("Sec-Fetch-Dest", "empty")
            .header("Sec-Fetch-Mode", "no-cors")
            .header("Sec-Fetch-Site", "none")
            .header("X-User-Region", region.userRegionHeader.ifBlank { "CN" })
        val req = b.build()
        return try {
            // 用 ugClient（15s 读超时）而不是聊天那个 180s 的：见 ugClient 注释
            ugClient.newCall(req).execute().use { r ->
                if (!r.isSuccessful || r.body == null) null else JSONObject(r.body!!.string())
            }
        } catch (_: Exception) { null }
    }

    private fun uuidNoDash(): String = java.util.UUID.randomUUID().toString().replace("-", "")

    // ===== 设备身份：从 uid 稳定派生（对齐 device_proxy / device_map.rs 算法）=====
    //
    // 上游按**设备维度**限制签到（同一设备每天只能领一次）。多个账号共用同一设备 id
    // 会被判「操作太过频繁」(code 9074) —— 参考项目 trae_instance.rs:111 原话。
    // 所以每个账号必须有**自己的、稳定的**设备身份：以 uid 为种子确定性派生，
    // 同一账号永远得到同一套（不漂移），不同账号天然隔离（不互撞）。

    /** 确定性字节流：反复取 SHA-256(salt:seed || 计数器大端4字节)，直到够长。 */
    private fun seededStream(seed: String, salt: String, nbytes: Int): ByteArray {
        val data = "$salt:$seed".toByteArray(Charsets.UTF_8)
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (out.size() < nbytes) {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            md.update(data)
            md.update(byteArrayOf(
                (i ushr 24).toByte(), (i ushr 16).toByte(), (i ushr 8).toByte(), i.toByte()
            ))
            out.write(md.digest())
            i++
        }
        return out.toByteArray().copyOf(nbytes)
    }

    /** 本地保守生成域上限：2^52-2。只是本地策略，不是上游精确边界。 */
    private const val MAX_GENERATED_DEVICE_ID = 4_503_599_627_370_494L

    /** 十进制且 <= 2^52-2；拼聊天头与自检共用，避免两处口径漂移。 */
    internal fun isConservativeDeviceId(value: String): Boolean {
        if (value.isEmpty() || value.any { it !in '0'..'9' }) return false
        val number = value.toLongOrNull() ?: return false
        return number <= MAX_GENERATED_DEVICE_ID
    }

    /** `x-device-id`：既有 uid 的 15 位派生算法保持不变，不迁移既有设备身份。 */
    internal fun deviceIdFor(uid: String): String {
        val bs = seededStream(uid, "devid", 16)
        val sb = StringBuilder(15)
        for (i in 0 until 15) sb.append(((bs[i].toInt() and 0xFF) % 10).toString())
        return sb.toString()
    }

    /** `vscode-sessionid`：64 位 hex。 */
    internal fun sessionIdFor(uid: String): String {
        val bs = seededStream(uid, "sess", 32)
        val sb = StringBuilder(64)
        for (b in bs) sb.append(String.format("%02x", b.toInt() and 0xFF))
        return sb.toString().substring(0, 64)
    }

    /** `x-market-user-id`：标准 UUID v4（确定性派生，修正 version/variant 位）。 */
    internal fun marketUserIdFor(uid: String): String {
        val bs = seededStream(uid, "market", 16)
        bs[6] = ((bs[6].toInt() and 0x0F) or 0x40).toByte()
        bs[8] = ((bs[8].toInt() and 0x3F) or 0x80).toByte()
        val hex = StringBuilder(32)
        for (b in bs) hex.append(String.format("%02x", b.toInt() and 0xFF))
        val h = hex.toString()
        return h.substring(0, 8) + "-" + h.substring(8, 12) + "-" + h.substring(12, 16) + "-" +
            h.substring(16, 20) + "-" + h.substring(20, 32)
    }

    /** 当前可用积分。来源于 ide_user_ent_usage.usage_summary。失败/区域未配置返回 null。
     *
     * 可用 = `total_amount − consumed_amount`（实测 5100 − 1931.46 = 3168.54，UI 取整 3168）。
     *
     * 实测（2026-10-10 dump 过原始返回）：`total_amount` 是**当前所有未过期积分包的
     * `credits_limit` 之和**，即"额度池总量"——**不是固定上限**，会随积分包过期/新增而变
     * （见过 8350 → 5100），所以它不适合当"当前可用"以外的对外指标，已不再展示。
     * 校验：`consumed_amount / total_amount` 与上游给的 `consumption_ratio` 逐位吻合
     * （1931.46 / 5100 = 0.37871764705882355），确认这两个字段就是"池内已用 / 池总量"。
     */
    /** 余额，等价于 `fetchUsageDetail(...)?.balance`（老调用点不用改）。 */
    fun fetchUsage(tok: String, uid: String, region: TraeRegion = TraeRegion.current): Long? =
        fetchUsageDetail(tok, uid, region)?.balance

    /**
     * 一次用量读数：余额 + 最早到期 + 7 天内会作废的额度。
     *
     * `user_entitlement_pack_list` 是**逐包**的账（2026-11-26 用真账号 dump 过 33 个包）：
     * `entitlement_base_info.end_time`（**秒**）+ `quota.credits_limit`（发放额）
     * + `usage.credits_amount`（该包已用）。逐包剩余相加正好等于 `total_balance`，
     * 与 `total_amount - consumed_amount` 同一个数，所以余额算法不动。
     *
     * 两个必须遵守的口径：
     *  - **只认还有剩余的包**：已用完的包到期时间往往最早，算进去会把"最早到期"指到 0 额度。
     *  - **Work 桶不算**：`available_endpoint=0` 是聊天能花的通用桶，`1` 是 Work 桶（本工程花不到）。
     */
    data class Usage(
        val balance: Long,
        /** 最早一笔还有余额的积分包到期时间（epoch ms，0 = 上游没给）。 */
        val expiresAt: Long,
        /** [expiresAt] 所在窗口（7 天）内会作废的额度合计。 */
        val expiringSoon: Long,
        /** 最早到期那一笔自己的剩余额度 —— 「其中 X 积分最早于…」的那个 X。 */
        val soonestAmount: Long,
    )

    fun fetchUsageDetail(
        tok: String,
        uid: String,
        region: TraeRegion = TraeRegion.current,
    ): Usage? {
        val reg = region   // 批量签到按账号传区域；单账号调用不传=沿用全局（旧路径不变）
        if (!reg.canQueryQuota) return null
        val root = ug(tok, reg.ugHost + EP_ENT_USAGE, uid, reg) ?: return null
        val sum = root.optJSONObject("usage_summary") ?: return null
        val total = sum.optDouble("total_amount", -1.0)
        if (total < 0) return null
        val balance = (total - sum.optDouble("consumed_amount", 0.0)).toLong()

        var soonest = 0L
        var soonestAmount = 0.0
        var expiring = 0.0
        val now = System.currentTimeMillis()
        val packs = root.optJSONArray("user_entitlement_pack_list")
        if (packs != null) for (i in 0 until packs.length()) {
            val pack = packs.optJSONObject(i) ?: continue
            val base = pack.optJSONObject("entitlement_base_info") ?: continue
            if (base.optInt("available_endpoint", 0) != 0) continue
            val productLimit = base.optJSONObject("product_extra")?.optJSONObject("package_extra")
                ?.optJSONObject("quota")?.optDouble("credits_limit", -1.0) ?: -1.0
            val limit = if (productLimit > 0) productLimit else
                base.optJSONObject("quota")?.optDouble("credits_limit", -1.0) ?: -1.0
            if (limit <= 0) continue
            val remain = limit - (pack.optJSONObject("usage")?.optDouble("credits_amount", 0.0) ?: 0.0)
            if (remain <= 0) continue
            val endMs = epochMs(base.optLong("end_time", 0L))
            if (endMs <= now) continue
            if (soonest == 0L || endMs < soonest) {
                soonest = endMs
                soonestAmount = remain
            }
            if (endMs - now <= EXPIRY_WINDOW_MS) {
                expiring += remain
            }
        }
        return Usage(balance, soonest, expiring.toLong(), soonestAmount.toLong())
    }

    /**
     * 上游 epoch 归一到毫秒。实测 `end_time` 是**秒**（1796054399 = 2026-11-30）；
     * 当毫秒读会落到 1970，于是"最早到期"永远是那个假日期。>1e12 视为上游改成了毫秒。
     */
    private fun epochMs(v: Long): Long = when {
        v <= 0L -> 0L
        v > 1_000_000_000_000L -> v
        else -> v * 1000L
    }

    /**
     * 签到状态（`checkin_credits/status`）。失败/区域未配置返回 null。
     *
     * 上游真实返回（2026-09-25 用真账号 dump 过，三种请求体返回一致）：
     * `{"checked_in":true,"code":0,"credits":150,"did_checked_in":false,"enable":true,`
     * `"extra_credits":50,"message":"success"}`
     *
     * - [CheckinStatus.checkedIn] 今日是否已签（true 时 UI 必须置灰按钮，见 MainActivity）
     * - [CheckinStatus.credits] 签到每日可领积分
     * - [CheckinStatus.enable] 该账号是否开放签到；上游 `false` 时**不该发 claim**
     */
    data class CheckinStatus(val checkedIn: Boolean, val credits: Long, val enable: Boolean)

    /** 查签到状态的原始结果：status=null 时由 code 区分网络失败（null）与业务拒绝（如 9074/1001）。 */
    data class CheckinLookup(val status: CheckinStatus?, val code: Int?)

    internal fun fetchCheckinLookup(tok: String, uid: String, region: TraeRegion = TraeRegion.current): CheckinLookup {
        val reg = region
        if (!reg.canQueryQuota) return CheckinLookup(null, null)
        val root = ug(tok, reg.ugHost + EP_CHECKIN_STATUS, uid, reg)
            ?: return CheckinLookup(null, null)
        return CheckinLookup(parseCheckin(root), root.optInt("code", 0))
    }

    fun fetchCheckin(tok: String, uid: String, region: TraeRegion = TraeRegion.current): CheckinStatus? =
        fetchCheckinLookup(tok, uid, region).status

    /**
     * 执行签到（`checkin_credits/claim`）。返回业务 code，网络失败返回 null。
     *
     * ⚠️ **这里曾连着错两次，两次都是"把一个业务码读成了状态"**，别再退回旧写法：
     *
     * 1. 最初 `9004 -> "今日已签到"`。实测（2026-09-26）证明 `9004` 是
     *    **缺设备头 → 参数校验失败**（`The submitted order parameters are incorrect`），
     *    不是"已签"——那正是"没签到却提示签到成功"的源头。
     * 2. 上一版补了 `X-Device-Id` 后仍回 `9074`，便下结论"上游限流、客户端无解"。
     *    **也错了**。`9074`（"操作太过频繁"）的真正成因是**设备身份不独立**：
     *    上游按**设备维度**限制领取，只发一个设备 id（尤其格式不对时）会被判成
     *    "多个账号共用同一设备" → 9074。参考实现 `luckymiaow/trae-mate` 的
     *    `trae_instance.rs:111` 原话："多个账号共用同一设备 id 领取会被判
     *    操作太过频繁(code 9074)"。修法是补齐 [deviceIdFor] / [sessionIdFor] /
     *    [marketUserIdFor] 三个**配套**标识（缺一不可）。
     *
     * ⚠️ 幂等性：重复领取**不会**扣积分或改坏状态（已复测 `checked_in`/`credits` 不变），
     * 但会产生无谓请求 —— UI 仍应在 `checkedIn=true` 时禁止点击。
     *
     * ⚠️ `code` **不能单独当成功判据**：`ug()` 只在 HTTP 非 2xx / 解析失败时返回 null，
     * 而上游业务失败时也回 **HTTP 200 + 业务体**，所以被拒也可能带 `code` 回来。
     * 成功与否由 [checkinSucceeded]（"成功码 AND 状态跃迁"的合取）判定，`code` 只用于文案。
     */
    fun claimCheckin(tok: String, uid: String, region: TraeRegion = TraeRegion.current): Int? {
        val reg = region   // 同 fetchUsage：批量按账号传，缺省沿用全局
        if (!reg.canQueryQuota) return null
        return ug(tok, reg.ugHost + EP_CLAIM, uid, reg)?.optInt("code", -1)
    }

    /**
     * 本次签到是否**真的**刚签上。判据是**合取**：成功码 + 状态跃迁，两者缺一不可。
     *
     * - 只看 `code`：会被"HTTP 200 + 业务拒绝"骗 —— `ug()` 只在非 2xx 返回 null。
     * - 只看状态跃迁：本地状态陈旧时（卡片显示"未签"、其实今天早已签过）会误报
     *   —— `code=9004` 是"今天已签过"，不是"这次签上了"，而积分也不会变。
     *
     * 合取之后 `code=9004` 不再被算成本次成功，由调用方走 `after.checkedIn` 分支
     * 正确归到「今日已签到」。这才是"没签到就不许说成功"的完整实现。
     *
     * - 查不到状态（[after] 为 null）一律判**未成功**：宁可不报喜，也不能重演误报。
     * - 计划前就已签（[before] 已 true）不算本次成功。
     * - [code] 为 null（网络失败）或 `-1`（字段缺失）都不算成功。
     */
    internal fun checkinSucceeded(before: CheckinStatus?, after: CheckinStatus?, code: Int?): Boolean =
        code == 0 && after != null && after.checkedIn && before?.checkedIn != true

    /**
     * 把上游 status 的 JSON 解析成 [CheckinStatus]；**业务失败返回 null**（= 查不到状态）。
     *
     * 抽出来单独一个函数是为了**能自检**（`fetchCheckin` 要发网络请求，自检里不能打上游）。
     * 回落规则：字段缺失按 `false`/`0` 处理，**不抛异常** —— 上游多给/少给字段不该让页面崩。
     *
     * ⚠️ **必须先看 `code`**：上游鉴权失败时也回 **HTTP 200**，body 和"未开放签到"长得一模一样
     * （2026-12-10 实测失效 token：`{"checked_in":false,"code":1001,"enable":false,
     * "message":"We're sorry, but we are not able to authenticate you..."}`）。
     * 不看 code 就会把"登录已失效"读成"该账号未开放签到"，还会被 BatchCheckin 持久化成
     * 上次批量结果 —— 概览页说「今日已签到」、账号页说「未开放签到」就是这么来的。
     *
     * `code` 缺失按 0 放行：上游少字段仍要能解析（自检里的 `{}` 用例）。
     */
    internal fun parseCheckin(root: JSONObject): CheckinStatus? {
        if (root.optInt("code", 0) != 0) return null
        return CheckinStatus(
            checkedIn = root.optBoolean("checked_in", false),
            credits = root.optLong("credits", 0),
            enable = root.optBoolean("enable", false),
        )
    }

    /**
     * 拉上游真实模型表。**名单与顺序**来自远端名录（[EP_CATALOG] 的 [AGENT_FUNCTION] 组，
     * 就是官方客户端「内置模型」那 24 个），倍率/会员/促销标签来自详细表（[EP_MODELS]）。
     *
     * 为什么不能只拉详细表（2026-12-16 实测）：
     *  - 主 function [FUNCTION]（`solo_work_remote`）只有 19 个，缺 `deepseek-v4.1-flash-1214` 等 5 个；
     *  - `solo_agent` 的详细表有 86 项，混着 `title_generation` / `input_optimization` 这类内部件
     *    （[isChatModel] 的判据排不掉），两组并集端出去就是上次那版"26 个"。
     * 远端名录拿不到时退回主 function 一家的详细表（19 个），不拿并集凑数。
     *
     * 返回 OpenAI `/v1/models` 形状的数组（id/name/config_name/object/owned_by/created，
     * 外加 rate/original_rate/discount/multimodal/thinking/member_only/promo/function；
     * `context_length` 只在上游给了真实窗口时才有，且**只供 App 界面显示**，网关输出时会去掉）；
     * 全部失败/解析出空表返回 null —— **调用方必须保留旧表**，空表覆盖会让所有客户端看不到模型。
     *
     * token 只进内存与请求头，绝不落日志。
     */
    fun fetchModels(tok: String, uid: String = "", region: TraeRegion = TraeRegion.current): JSONArray? {
        // 区域由调用方显式传（UI 传当前账号的 cred.region）；缺省沿用全局只为兼容旧调用。
        // 表也走同一个 SOLO 端点，只有 CN 实测过。
        val reg = region
        if (!reg.canQueryQuota) return null
        val mainFn = if (reg == TraeRegion.SG) reg.chatFunction else FUNCTION
        val main = fetchDetail(tok, uid, reg, mainFn)
        val agent = fetchDetail(tok, uid, reg, AGENT_FUNCTION)
        val catalog = fetchCatalog(tok, uid, reg)
        return if (catalog != null) {
            mergeCatalog(catalog, agent, main, mainFn, if (reg == TraeRegion.SG) reg.chatFunction else AGENT_FUNCTION)
        } else if (reg == TraeRegion.SG) {
            main ?: agent
        } else {
            main
        }
    }

    /** 单个 function 的详细表（已按 [isChatModel] 过滤）；请求失败/空表返回 null。 */
    private fun fetchDetail(tok: String, uid: String, reg: TraeRegion, fn: String): JSONArray? {
        val body = JSONObject()
            .put("function", fn)
            .put("config_names", JSONObject.NULL)
            .put("need_prompt", false)
            .put("current_config_info", JSONObject.NULL)
            .put("poly_prompt", true)
            .put("mode_type", JSONObject.NULL)
            .put("agent_type", JSONObject.NULL)
        val req = Request.Builder()
            .url(reg.agentHost + EP_MODELS)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .solo(tok, stream = false, uid = uid, region = reg)
            .build()
        return try {
            client.newCall(req).execute().use { r ->
                val text = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    android.util.Log.w(TAG, "拉模型表失败($fn): http ${r.code} ${text.take(200)}")
                    null
                } else parseModels(JSONObject(text))
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "拉模型表异常($fn): ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    /**
     * 远端名录里 [AGENT_FUNCTION] 组的模型，官方顺序：`Triple(id, 展示名, 上下文窗口)`。
     * 窗口取 `context_window_tokens.max`（上游给 `{dev, max}` 两档，dev 是客户端默认用的较低档）。
     * `functions` 必须显式带上 —— 不带只回 `solo_coder` 一组。失败/缺组返回 null。
     */
    /** 名录查询的 functions 参数：CN 保持已实测的两组；SG 按参考项目实测用 solo_agent_remote。 */
    internal fun catalogQueryFunctions(region: TraeRegion): String =
        if (region == TraeRegion.SG) "solo_agent_remote,solo_work_remote" else "$AGENT_FUNCTION,$FUNCTION"

    /** 名录里取哪一组做官方骨架：CN = solo_agent；SG = solo_agent_remote（2026-09-15 实测 7 个）。 */
    internal fun catalogGroupFunction(region: TraeRegion): String =
        if (region == TraeRegion.SG) "solo_agent_remote" else AGENT_FUNCTION

    private fun fetchCatalog(tok: String, uid: String, reg: TraeRegion): List<Triple<String, String, Long>>? {
        val req = Request.Builder()
            .url(reg.agentHost + EP_CATALOG + "?functions=" + catalogQueryFunctions(reg))
            .get()
            .solo(tok, stream = false, uid = uid, region = reg)
            .build()
        return try {
            client.newCall(req).execute().use { r ->
                val text = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    android.util.Log.w(TAG, "拉远端名录失败: http ${r.code} ${text.take(200)}")
                    return null
                }
                val groups = JSONObject(text).optJSONObject("data")?.optJSONArray("list") ?: return null
                val out = ArrayList<Triple<String, String, Long>>()
                val wantGroup = catalogGroupFunction(reg)
                for (g in 0 until groups.length()) {
                    val group = groups.optJSONObject(g) ?: continue
                    if (group.optString("function") != wantGroup) continue
                    val models = group.optJSONArray("models") ?: continue
                    for (i in 0 until models.length()) {
                        val m = models.optJSONObject(i) ?: continue
                        val id = m.optString("name", "").trim()
                        if (id.isEmpty()) continue
                        val cwt = m.optJSONObject("context_window_tokens")
                        val ctx = cwt?.optLong("max", 0L)?.takeIf { it > 0L } ?: (cwt?.optLong("dev", 0L) ?: 0L)
                        out.add(Triple(id, m.optString("display_name", "").trim(), ctx))
                    }
                }
                if (out.isEmpty()) null else out
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "拉远端名录异常: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    /**
     * 以远端名录为骨架合并详细表：顺序/展示名/上下文窗口跟名录（只有名录带 max 那档），
     * 倍率/会员/促销跟详细表
     * （[AGENT_FUNCTION] 优先，缺的才找主 function）；名录里有而详细表没有的照样保留。
     * 每个条目写上归属 `function`：主表里有就走 [FUNCTION]，否则走 [AGENT_FUNCTION]
     * —— 聊天必须按归属回放，发错 function 上游回 HTTP 200 但流内 `code=4001`。
     */
    internal fun mergeCatalog(
        catalog: List<Triple<String, String, Long>>,
        agent: JSONArray?,
        main: JSONArray?,
        mainFunction: String = FUNCTION,
        otherFunction: String = AGENT_FUNCTION,
    ): JSONArray? {
        val byId = HashMap<String, JSONObject>()
        for (list in listOfNotNull(agent, main)) {
            for (i in 0 until list.length()) {
                val m = list.optJSONObject(i) ?: continue
                byId.putIfAbsent(m.optString("id"), m)
            }
        }
        val mainIds = HashSet<String>()
        if (main != null) for (i in 0 until main.length()) {
            mainIds.add(main.optJSONObject(i)?.optString("id") ?: "")
        }
        val out = JSONArray()
        for ((id, name, ctx) in catalog) {
            val m = byId[id] ?: JSONObject()
                .put("id", id).put("name", id).put("config_name", id)
                .put("multimodal", false).put("thinking", false).put("member_only", false)
                .put("object", "model").put("owned_by", "trae-solo").put("created", 1753600000)
            if (name.isNotEmpty()) m.put("name", name)
            // 窗口一律以名录为准（只有名录带 max 那档）；名录没给才保留详细表的；两边都没有就不写
            if (ctx > 0L) m.put("context_length", ctx)
            m.put("function", if (id in mainIds) mainFunction else otherFunction)
            out.put(m)
        }
        return if (out.length() == 0) null else out
    }

    /** 模型表里这个 id 的归属 function；没记录返回 null（调用方沿用默认 [FUNCTION]）。 */
    internal fun functionOf(models: JSONArray, id: String): String? {
        for (i in 0 until models.length()) {
            val m = models.optJSONObject(i) ?: continue
            if (m.optString("id") == id) return m.optString("function", "").takeIf { it.isNotEmpty() }
        }
        return null
    }

    /**
     * 解析 `config_info_list` → `/v1/models` 数组。空 `config_name` 跳过（reference 同款闸）。
     *
     * `name` 取 `display_config.display_name`（空则回落 id）。
     *
     * 上下文：只认 `context_window_tokens`（上游真实窗口），优先 `max` 那档、没给 max 才用 `dev`。
     * 拿不到就**不写** `context_length` ——
     * `max_input_tokens` 对不少模型是占位值 65536，131072 更是我们自己编的默认值；用户明确不要默认值。
     * 这份内部值只给 App 的「模型」页详情卡显示最大值，网关 `/v1/models` 对外一律不带上下文（见 LocalFakeServer）。
     *
     * 倍率：埋在 `display_contact_config`（一个 JSON **字符串**）里，要解两层：
     * `consumption_rate.data.rate` 是当前倍率，`activity_discount.data.current` 里还有
     * `before_consumption_rate`（原价）与 `discount`（折扣百分比）。实测 dump：
     * Seed-2.1-Turbo 原价 0.4、补贴 5 折、当前 0.2、会员 0.1。
     *
     * 多模态 / 思考：`display_contact_config.multimodal.enable` / `.reasoning.enable`
     * （比 `reasoning_effort_config.support_thinking` 更直接、覆盖更全）。
     *
     * 会员门槛：`display_contact_config.access.data.identity_list` 不含 `0`（Free）就是「需会员」
     * （2026-12-16 实测 glm-5.4 = [5,1,2,3,100]、deepseek-v4.1-flash-1214 = [0,5,1,2,3,100]；
     * 官方客户端就是按账号 identity 是否在表里画锁）。这里只判「免费用户能不能用」——
     * App 不知道账号自己的 identity，**会员账号登录时这枚标签仍会显示**（说的是模型的门槛）。
     *
     * 促销标签：`activity_free.enable` → 限时免费；`activity_discount.subKey` 含 `subsidy` → 专属补贴、
     * 含 `off_peak` → 限时折扣（对应官方客户端模型名右侧那几枚小标签）。
     *
     * **过滤**：上游表混着大量非聊天项（`custom_model_*` 占位、`summary` / `file_search_agent` /
     * `browser_use_subagent` 等内部 agent、以及各类子能力项）。它们当 config_name 发过去
     * 聊天会 4001，摆在「模型」Tab 里只会让用户选错。判据见 [isChatModel]。
     */
    internal fun parseModels(root: JSONObject): JSONArray? {
        val list = root.optJSONArray("config_info_list") ?: return null
        val arr = JSONArray()
        for (i in 0 until list.length()) {
            val cfg = list.optJSONObject(i) ?: continue
            val id = cfg.optString("config_name", "").trim()
            if (id.isEmpty()) continue
            if (!isChatModel(cfg)) continue
            val dc = cfg.optJSONObject("display_config")
            val name = dc?.optString("display_name", "")?.trim().orEmpty()
            // 上下文：只认 context_window_tokens（上游真实窗口），优先 max 那档、没给 max 才用 dev。
            // max_input_tokens 对不少模型是占位值 65536，131072 更是我们自己编的 —— 用户明确不要默认值，拿不到就不写这个字段。
            val cwt = cfg.optJSONObject("context_window_tokens")
            val ctx = cwt?.optLong("max", 0L)?.takeIf { it > 0L } ?: (cwt?.optLong("dev", 0L) ?: 0L)
            // 倍率 + 能力：display_contact_config 是 JSON 字符串，解两层
            val contact = runCatching {
                JSONObject(cfg.optString("display_contact_config", ""))
            }.getOrNull()
            val rate = contact?.optJSONObject("consumption_rate")
                ?.optJSONObject("data")?.optDouble("rate", -1.0) ?: -1.0
            val promo = contact?.optJSONObject("activity_discount")
                ?.optJSONObject("data")?.optJSONObject("current")
            val originalRate = promo?.optDouble("before_consumption_rate", -1.0) ?: -1.0
            val discount = promo?.optInt("discount", -1) ?: -1
            val multimodal = contact?.optJSONObject("multimodal")
                ?.optBoolean("enable", false) ?: false
            val thinking = contact?.optJSONObject("reasoning")
                ?.optBoolean("enable", false) ?: false
            // 会员门槛：identity_list 里没有 0（Free）就是「需会员」
            val identities = contact?.optJSONObject("access")?.optJSONObject("data")
                ?.optJSONArray("identity_list")
            val memberOnly = identities != null && identities.length() > 0 &&
                (0 until identities.length()).none { identities.optInt(it, -1) == 0 }
            // 促销标签：限时免费 > 专属补贴 > 限时折扣（互斥，取最先命中的那枚）
            val subKey = contact?.optJSONObject("activity_discount")?.optString("subKey", "").orEmpty()
            val promoTag = when {
                contact?.optJSONObject("activity_free")?.optBoolean("enable", false) == true -> "限时免费"
                subKey.contains("subsidy") -> "专属补贴"
                subKey.contains("off_peak") -> "限时折扣"
                else -> ""
            }

            val obj = JSONObject()
                .put("id", id).put("name", name.ifEmpty { id })
                .put("config_name", id)
                .put("multimodal", multimodal).put("thinking", thinking)
                .put("member_only", memberOnly)
                .put("object", "model").put("owned_by", "trae-solo")
                .put("created", 1753600000)
            if (ctx > 0L) obj.put("context_length", ctx)
            if (rate >= 0.0) obj.put("rate", rate)
            if (originalRate >= 0.0) obj.put("original_rate", originalRate)
            if (discount >= 0) obj.put("discount", discount)
            if (promoTag.isNotEmpty()) obj.put("promo", promoTag)
            arr.put(obj)
        }
        return if (arr.length() == 0) null else arr
    }

    /**
     * 这个条目是不是**Trae 官方内置、且能直接聊天**的模型。
     *
     * 判据全部来自上游字段（2026-09-25 把 49 项逐项 dump 出来核对过），**不再猜名字**：
     *
     *  1. **`config_source == 1`** —— 只留官方内置。实测你的表里 `config_source=3` 的那批
     *     （`mistral-small-4` / `gemini-3.1-pro`(肖恩ai-…) / `glm-4.5-air` / `oc/muse-spark-…` /
     *     `deepseek-v4-flash-0731`(ZZ …) / 两个 `TRAE-DeepSeek-V4-Flash`）正是**用户自己接入的第三方 API**。
     *     它们不该出现在"Trae 内置模型"页里 —— 名字里的「肖恩ai」「ZZ」就是用户配置时的前缀。
     *  2. **`display_config.is_custom_model == false`** —— 与上一条互为印证（第三方项均为 true）。
     *  3. **`is_invisible_to_user == false`** —— 上游自己标"不对用户展示"的内部项
     *     （实测：`glm-5` / `glm-5-turbo` / `DeepSeek-V4-Flash` / `DeepSeek-V4-Pro` /
     *     `summary` / `file_search_agent` / `sagitta` / `aquila`…）不该露出来。
     *     ⚠️ 注意：**同名两条**（一条 invisible、一条可见）正是靠这条区分开的，
     *     之前只按名字过滤会把两条都留下，UI 里出现重复的 `DeepSeek-V4-Flash`。
     *  4. **名字里没有内部 agent 词形** —— 兜底：`custom_model_*` 占位、`*_agent`、`summary`、
     *     `sagitta`、`aquila`、`file_search_*`、`explore_*`、`computer_use_*`、`browser_use_*`。
     *     这些即使上游标了可见也不是给人聊天的。
     *
     * 任一条不满足即排除。前三条是上游的**权威字段**，第四条只是补充，所以不再依赖名字猜测。
     *
     * ⚠️ **已知局限**：本判据无法排除「官方内置但当前账号用不了」的模型。
     * 实测 `Doubao-Seed-Evolving`（会员专属，见任务书 §1.3）确实出现在表里且
     * `config_source=1`/可见，但真实聊天返回 `4001`（当前账号不是会员）。
     * 上游表里没有一个"当前账号是否有权用"的字段可判，所以**只能留着**——
     * 它确实是一个 Trae 内置模型，只是该账号无权调用。真要按权限过滤得逐个试聊天（太贵，不做）。
     */
    internal fun isChatModel(cfg: JSONObject): Boolean {
        if (cfg.optInt("config_source", 0) != 1) return false
        val dc = cfg.optJSONObject("display_config")
        if (dc?.optBoolean("is_custom_model", false) == true) return false
        if (cfg.optBoolean("is_invisible_to_user", false)) return false
        if (dc == null) return false          // 没有 display_config 的条目不是正常模型
        return isBuiltinChatName(cfg.optString("config_name", "").trim())
    }

    /** 名字词形兜底（见 [isChatModel] 第 4 条）：挡住内部 agent / 占位项。 */
    private fun isBuiltinChatName(id: String): Boolean {
        val s = id.lowercase()
        if (s.startsWith("custom_model")) return false
        val blocked = listOf(
            "agent", "subagent", "summary", "sagitta", "aquila",
            "file_search", "explore_", "computer_use", "browser_use",
        )
        return blocked.none { s.contains(it) }
    }

    /**
     * 解析自检。**fixture 照抄上游真实字段形状**（2026-09-25 dump 过 49 项），
     * 每个 check 对应一个真实踩过/差点踩到的坑。
     */
    fun selfCheck() {
        // 客户端取消信号：已注册和取消后才注册的 Call 都必须被 cancel（否则队列/连接位清不掉）
        run {
            val sig = CancelSignal()
            val first = client.newCall(Request.Builder().url("http://127.0.0.1:1/").build())
            sig.register(first)
            sig.cancel()
            check(first.isCanceled()) { "自检失败：CancelSignal.cancel() 必须取消已注册的上游 Call" }
            val late = client.newCall(Request.Builder().url("http://127.0.0.1:1/").build())
            sig.register(late)
            check(late.isCanceled()) { "自检失败：cancel 之后注册的 Call 也必须立即取消" }
            sig.unregister(first)
            // 退避等待可被 cancel 立即唤醒；未取消时正常等满返回 false
            val quiet = CancelSignal()
            check(!quiet.awaitCancelled(10L)) { "自检失败：未取消的退避等待应超时返回 false" }
            val waking = CancelSignal()
            val waker = thread(name = "cancel-wake-selfcheck") { Thread.sleep(20); waking.cancel() }
            val waitStart = System.nanoTime()
            check(waking.awaitCancelled(2_000L)) { "自检失败：cancel 必须唤醒退避等待" }
            check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitStart) < 1_000L) {
                "自检失败：cancel 后等待必须立即返回"
            }
            waker.join()
            check(waking.awaitCancelled(0L)) { "自检失败：已取消的信号应立即返回 true" }
        }

        // 流内错误帧必须是 OpenAI 形状（`data: {"error":…}` + `[DONE]`），不能是
        // `event: error` + 字符串 data：后者到客户端只会解析失败并被静默丢弃。
        run {
            val f = errorFrame("boom", "http_500")
            val lines = f.trim().split("\n").filter { it.isNotBlank() }
            check(lines.size == 2 && lines[0].startsWith("data: ") && lines[1] == "data: [DONE]") {
                "自检失败：错误帧必须是 一条 data:{…} + 一条 data:[DONE]，得到 $f"
            }
            val obj = JSONObject(lines[0].removePrefix("data: ").trim())
            check(obj.getJSONObject("error").getString("message") == "boom") { "自检失败：错误帧缺 message" }
            check(obj.getJSONObject("error").getString("code") == "http_500") { "自检失败：错误帧缺 code" }
            check(!f.contains("event:")) { "自检失败：错误帧不该带 event: 前缀（客户端不认）" }
        }

        // 排队提示（2026-12-16 实测 Kuka-T 的原始流）：queue_begin → 带 position 的
        // request_wait_in_queue 每 3 秒重发一次（名次会变）→ 只有 progress_notice 心跳 → 正文一个字节都不发。
        // 每次名次变化都走 [onQueue] 回调（App 侧负责 20 秒节拍、多请求合并和屏幕底部弹窗）；
        // 回复正文保持干净，不写任何排队文字。
        run {
            val posEvents = (0..6).joinToString("") { i ->
                "event:request_wait_in_queue\ndata:{\"position\":${1974 - i},\"message\":\"Too many current requests.\"}\n\n"
            }
            val raw = "event:queue_begin\ndata:{\"queue_id\":\"q\"}\n\n" + posEvents +
                "event:progress_notice\ndata:\";Processing\"\n\n" +
                "event:output\ndata:{\"response\":\"好\"}\n\n" +
                "event:done\ndata:{\"finish_reason\":\"stop\"}\n\n"
            val chunks = ArrayList<String>()
            val notices = ArrayList<Int>()
            var err: String? = "未收尾"
            streamSse(raw.reader().buffered(), { chunks.add(it) }, { _, e -> err = e }, { notices.add(it) })
            check(notices == (1973 downTo 1967).toList()) {
                "自检失败：每个排队事件都应以最新名次（position-1）回调 onQueue，得到 $notices"
            }
            check(chunks.none { it.contains("上游排队中") }) {
                "自检失败：排队提示不该写进回复正文，得到 $chunks"
            }
            check(err == null && chunks.last() == "data: [DONE]\n\n") { "自检失败：排队提示不该影响正常收尾" }
            // 没有排队事件的普通流一条提示都不该有
            val plain = ArrayList<String>()
            val plainNotices = ArrayList<Int>()
            streamSse("event:output\ndata:{\"response\":\"好\"}\n\nevent:done\ndata:{\"finish_reason\":\"stop\"}\n\n"
                .reader().buffered(), { plain.add(it) }, { _, _ -> }, { plainNotices.add(it) })
            check(plainNotices.isEmpty()) { "自检失败：普通流不该出现排队提示，得到 $plainNotices" }
        }

        // 缓存字段归一：上游用 cache_read_input_tokens，客户端读 prompt_tokens_details.cached_tokens。
        // 漏了这一步，客户端「缓存命中」恒为 0%。
        run {
            val raw = JSONObject()
                .put("prompt_tokens", 1000).put("completion_tokens", 10)
                .put("total_tokens", 1010).put("cache_read_input_tokens", 800)
            val n = normalizeUsage(raw)
            check(n.getJSONObject("prompt_tokens_details").getInt("cached_tokens") == 800) {
                "自检失败：缓存命中数没有归一到 prompt_tokens_details.cached_tokens"
            }
            check(n.getInt("prompt_cache_hit_tokens") == 800) { "自检失败：缺 DeepSeek 形状的 prompt_cache_hit_tokens" }
            check(n.getInt("prompt_tokens") == 1000 && n.getInt("total_tokens") == 1010) {
                "自检失败：归一缓存字段时不该改动 prompt_tokens/total_tokens（计费口径）"
            }
            check(normalizeUsage(n).getJSONObject("prompt_tokens_details").getInt("cached_tokens") == 800) {
                "自检失败：归一必须幂等（流式 + 非流式会各调一次）"
            }
            // 上游没报缓存：不许伪造 0，也不许多塞字段
            val plain = JSONObject().put("prompt_tokens", 7).put("completion_tokens", 1).put("total_tokens", 8)
            val pn = normalizeUsage(plain)
            check(!pn.has("prompt_tokens_details") && !pn.has("prompt_cache_hit_tokens")) {
                "自检失败：上游没报缓存时不该凭空造出缓存字段"
            }
            // 异常口径：缓存数大于 prompt_tokens 时必须封顶（命中率不能超过 100%）
            val over = JSONObject().put("prompt_tokens", 100).put("cache_read_input_tokens", 180)
            check(normalizeUsage(over).getJSONObject("prompt_tokens_details").getInt("cached_tokens") == 100) {
                "自检失败：cached_tokens 超过 prompt_tokens 时应封顶"
            }
            // 嵌套字段为 null 应视为"没报"，继续看后面的字段，而不是当成 0 命中
            val nulled = JSONObject().put("prompt_tokens", 100)
                .put("prompt_tokens_details", JSONObject().put("cached_tokens", JSONObject.NULL))
                .put("cache_read_input_tokens", 30)
            check(normalizeUsage(nulled).getJSONObject("prompt_tokens_details").getInt("cached_tokens") == 30) {
                "自检失败：嵌套 cached_tokens 为 null 时应继续看后面的字段"
            }
        }

        // 设备身份派生必须与参考实现（trae-mate `device_map.rs` 的 Python 对标向量）**逐位一致**：
        // 派生错了设备身份就不独立，领取会被判"共用设备"→ 9074。改派生逻辑必先过这里。
        check(deviceIdFor("1234567890123456") == "413174708280782") { "自检失败：device_id 派生不符" }
        check(sessionIdFor("1234567890123456") ==
            "fbabf7aa1e173b90385c623e1ec49157860cc07a4b01f53f7ca141b17d876eae") { "自检失败：sessionid 派生不符" }
        check(marketUserIdFor("1234567890123456") == "746608f9-7f37-4960-b4c7-8553cec6d366") {
            "自检失败：market uuid 派生不符"
        }
        check(deviceIdFor("9876543210") == "630512735296035") { "自检失败：device_id 派生不符(第二组)" }
        // 同 uid 必须稳定（不漂移）、不同 uid 必须隔离（不互撞）—— 这是"设备身份独立"的全部要求
        check(deviceIdFor("a") == deviceIdFor("a")) { "自检失败：同 uid 派生必须稳定" }
        check(deviceIdFor("a") != deviceIdFor("b")) { "自检失败：不同 uid 必须派生不同设备" }

        // **格式契约**：上游是按格式认这三个标识的，格式错了就等于没带（会被判"共用设备"→9074）。
        // 上面钉的是"值"，这里钉"形状"，两者都要 —— 换实现方式时值可能不变而形状会变。
        // 用一个真实 uid 形状的种子（16 位 CN 号）验证，别用 "a"/"b" 这类短种子蒙混过去。
        run {
            val real = "1234567890123456"
            val dev = deviceIdFor(real)
            val sess = sessionIdFor(real)
            val mkt = marketUserIdFor(real)
            check(dev.length == 15 && dev.all { it.isDigit() }) { "自检失败：device_id 必须是 15 位纯数字" }
            check(sess.length == 64 && sess.all { it in "0123456789abcdef" }) { "自检失败：sessionid 必须是 64 位小写 hex" }
            check(mkt.length == 36 && mkt[14] == '4' && mkt[19] in "89ab" &&
                mkt.count { it == '-' } == 4) { "自检失败：market id 必须是合法 UUID v4" }
            // 三个标识之间也必须互不相同（同一 uid 派生出三份一样的就算串了）
            check(dev != sess && sess != mkt && dev != mkt) { "自检失败：三个设备标识不许互相相同" }
            // 换一个 uid 后三个都要变（防"某个 salt 忘了拼进种子"这类错误）
            val other = "1234567890123456789"
            check(deviceIdFor(other) != dev && sessionIdFor(other) != sess &&
                marketUserIdFor(other) != mkt) { "自检失败：换 uid 后三个标识都必须变" }
        }

        // 设备头回归钉：非法形状是已确认的 4011 诱因；这里只钉本地保守生成域，
        // 不把 2^52-2 说成已实测的上游精确阈值，也不宣称合法身份能彻底避免 4011。
        run {
            val uid = "1234567890123456"
            val probe = Request.Builder().url("https://example.invalid/")
                .solo("t", stream = true, uid = uid, region = TraeRegion.CN).build()
            check(probe.header("X-Device-Id") == deviceIdFor(uid)) {
                "自检失败：聊天头缺 X-Device-Id"
            }
            check(isConservativeDeviceId(deviceIdFor(uid))) {
                "自检失败：既有派生 device_id 必须留在本地保守生成域"
            }
            check(isConservativeDeviceId("4503599627370494")) {
                "自检失败：2^52-2 应进入本地保守生成域"
            }
            check(!isConservativeDeviceId("4503599627370495")) {
                "自检失败：2^52-1 不应进入本地保守生成域"
            }
            check(!isConservativeDeviceId("0123456789abcdef")) {
                "自检失败：hex 不是保守十进制设备号"
            }
            val noUid = Request.Builder().url("https://example.invalid/")
                .solo("t", stream = true, uid = "", region = TraeRegion.CN).build()
            check(noUid.header("X-Uid") == null && noUid.header("X-Device-Id") == null) {
                "自检失败：空 uid 必须同时省略 X-Uid 与 X-Device-Id"
            }
        }

        /** 造一条上游条目：[src]=config_source、[invisible]/[custom] 是上游自己的标记。 */
        fun entry(id: String, name: String = "", src: Int = 1, invisible: Boolean = false,
                  custom: Boolean = false, ctx: Long = 0L, withDc: Boolean = true, dev: Long = 0L,
                  max: Long = 0L): JSONObject {
            val o = JSONObject().put("config_name", id)
                .put("config_source", src).put("is_invisible_to_user", invisible)
            if (withDc) {
                o.put("display_config", JSONObject()
                    .put("display_name", name).put("is_custom_model", custom))
            }
            if (ctx > 0) o.put("model_detail_list", JSONArray().put(JSONObject().put("max_input_tokens", ctx)))
            if (dev > 0 || max > 0) o.put("context_window_tokens", JSONObject().put("dev", dev).put("max", max))
            return o
        }

        val root = JSONObject().put("config_info_list", JSONArray()
            .put(entry("DeepSeek-V4-Flash", "DeepSeek V4 Flash", ctx = 65536, dev = 350000, max = 1064000))   // 官方内置可见 → 留下
            .put(entry("  "))                                                    // 空 config_name → 跳过
            .put(entry("no-name-no-detail", withDc = false))                     // 无 display_config → 过滤
            .put(entry("custom_model_gpt-6", "x"))                               // 占位项 → 过滤
            .put(entry("summary", "x"))                                          // 内部 agent → 过滤
            .put(entry("file_search_agent", "search_agent_qwen_fast"))           // 内部 agent → 过滤
            .put(entry("glm-5", "GLM-5", invisible = true))                      // 上游标"不对用户展示" → 过滤
            // 🔴 第三方接入：config_source=3 + is_custom_model=true（"肖恩ai-…"/"ZZ …" 就是这类）→ 过滤
            .put(entry("gemini-3.1-pro", "肖恩ai-gemini-3.1-pro", src = 3, custom = true))
            .put(entry("DeepSeek-V4-Flash", "TRAE-DeepSeek-V4-Flash", src = 3, custom = true)))
        val out = parseModels(root) ?: throw IllegalStateException("自检失败：模型表解析返回 null")

        // 只有官方内置那条该留下：空名、无 display_config、占位、agent、不可见、第三方全部挡掉
        check(out.length() == 1) { "自检失败：应只剩 1 条官方内置模型，得到 ${out.length()} 条" }
        val a = out.getJSONObject(0)
        check(a.getString("id") == "DeepSeek-V4-Flash") { "自检失败：留下的不是官方内置模型" }
        check(a.getString("name") == "DeepSeek V4 Flash") { "自检失败：name 应取 display_name" }
        check(a.getLong("context_length") == 1064000L) {
            "自检失败：context_length 应取 context_window_tokens.max（最大值），不是 dev"
        }
        // 上游只给 dev 那档（没 max）就退回 dev
        val devOnly = parseModels(JSONObject().put("config_info_list",
            JSONArray().put(entry("only-dev", dev = 350000))))!!
        check(devOnly.getJSONObject(0).getLong("context_length") == 350000L) {
            "自检失败：上游没给 max 时应退回 dev"
        }

        // 回落规则：name 缺省回落 id；上下文**不设默认值** —— 上游没给真实窗口就不写这个字段
        val fb = parseModels(JSONObject().put("config_info_list",
            JSONArray().put(entry("no-name-no-detail"))))!!
        check(fb.getJSONObject(0).getString("name") == "no-name-no-detail") { "自检失败：name 缺省应回落 id" }
        check(!fb.getJSONObject(0).has("context_length")) { "自检失败：上游没给窗口时不该写 context_length" }
        // max_input_tokens 对不少模型是占位值 65536，不能当上下文用
        val ph = parseModels(JSONObject().put("config_info_list",
            JSONArray().put(entry("only-placeholder", ctx = 65536))))!!
        check(!ph.getJSONObject(0).has("context_length")) { "自检失败：max_input_tokens 占位值不该当上下文" }

        // 空表 / 无表必须返回 null（否则会把静态表覆盖成空 = 所有客户端看不到模型）
        check(parseModels(JSONObject()) == null) { "自检失败：没有 config_info_list 时应返回 null" }
        check(parseModels(JSONObject().put("config_info_list", JSONArray())) == null) {
            "自检失败：空表应返回 null（空表覆盖会让所有客户端看不到模型）"
        }

        // 逐条边界（用真实 id 钉住，防止以后改判据把真模型误伤）
        val builtin = { id: String -> entry(id, "x") }
        check(isChatModel(builtin("deepseek-v4.1-flash"))) { "自检失败：新模型 deepseek-v4.1-flash 被误过滤" }
        check(isChatModel(builtin("glm-5.3"))) { "自检失败：新模型 glm-5.3 被误过滤" }
        check(isChatModel(builtin("step-5-preview"))) { "自检失败：新模型 step-5-preview 被误过滤" }
        check(isChatModel(builtin("DeepSeek-V4-Flash"))) { "自检失败：DeepSeek-V4-Flash 被误过滤" }
        check(!isChatModel(entry("mistral-small-4", src = 3, custom = true))) { "自检失败：第三方模型应被过滤" }
        check(!isChatModel(entry("gemini-3.1-pro", src = 3, custom = true))) { "自检失败：第三方模型应被过滤" }
        check(!isChatModel(entry("glm-4.5-air", src = 3, custom = true))) { "自检失败：第三方模型应被过滤" }
        check(!isChatModel(builtin("custom_model_gpt-6"))) { "自检失败：custom_model_* 占位项应被过滤" }
        check(!isChatModel(builtin("summary"))) { "自检失败：summary 应被过滤" }
        check(!isChatModel(builtin("file_search_agent"))) { "自检失败：内部 agent 应被过滤" }
        check(!isChatModel(builtin("browser_use_subagent"))) { "自检失败：内部 subagent 应被过滤" }
        check(!isChatModel(builtin("explore_sub_agent_v2"))) { "自检失败：内部 agent 应被过滤" }
        check(!isChatModel(entry("glm-5", invisible = true))) { "自检失败：上游标不可见的项应被过滤" }

        // 会员门槛 + 促销标签（字段形状取自 2026-12-16 官方客户端的模型表）
        fun contact(c: JSONObject) = JSONObject().put("config_info_list", JSONArray()
            .put(entry("glm-5.4", "GLM-5.4").put("display_contact_config", c.toString())))
        val locked = parseModels(contact(JSONObject()
            .put("access", JSONObject().put("data", JSONObject()
                .put("identity_list", JSONArray(listOf(5, 1, 2, 3, 100)))))
            .put("activity_discount", JSONObject().put("enable", true)
                .put("subKey", "subsidy_member_discount")
                .put("data", JSONObject().put("current", JSONObject()
                    .put("before_consumption_rate", 0.4).put("discount", 50))))
            .put("consumption_rate", JSONObject().put("data", JSONObject().put("rate", 0.2)))))!!
            .getJSONObject(0)
        check(locked.getBoolean("member_only")) { "自检失败：identity_list 不含 0（Free）应标为需会员" }
        check(locked.getString("promo") == "专属补贴") { "自检失败：subsidy_* 应标为专属补贴" }
        check(locked.getDouble("rate") == 0.2 && locked.getInt("discount") == 50) {
            "自检失败：倍率/折扣应照旧解析"
        }
        val free = parseModels(contact(JSONObject()
            .put("access", JSONObject().put("data", JSONObject()
                .put("identity_list", JSONArray(listOf(0, 5)))))
            .put("activity_free", JSONObject().put("enable", true))))!!.getJSONObject(0)
        check(!free.getBoolean("member_only")) { "自检失败：identity_list 含 0（Free）不该标需会员" }
        check(free.getString("promo") == "限时免费") { "自检失败：activity_free.enable 应标为限时免费" }
        val offPeak = parseModels(contact(JSONObject()
            .put("activity_discount", JSONObject().put("enable", true)
                .put("subKey", "off_peak_discount"))))!!.getJSONObject(0)
        check(offPeak.getString("promo") == "限时折扣") { "自检失败：off_peak_* 应标为限时折扣" }
        check(!parseModels(contact(JSONObject()))!!.getJSONObject(0).has("promo")) {
            "自检失败：上游没有促销字段时不该带 promo"
        }

        // 远端名录合并：顺序/展示名跟名录、标签跟详细表、归属 function 跟着走
        run {
            check(catalogQueryFunctions(TraeRegion.CN) == "$AGENT_FUNCTION,$FUNCTION") {
                "自检失败：CN 名录查询 function 不应变化"
            }
            check(catalogGroupFunction(TraeRegion.SG) == "solo_agent_remote") {
                "自检失败：SG 名录应取 solo_agent_remote 组"
            }
            check(soloFunctionCandidates(TraeRegion.SG, "solo_agent") == listOf("solo_work_lite", FUNCTION)) {
                "自检失败：SG 候选 function 应跳过不可聊天的 solo_agent，默认 solo_work_lite"
            }
            check(soloFunctionCandidates(TraeRegion.CN, "solo_agent") == listOf("solo_agent", FUNCTION)) {
                "自检失败：CN 候选 function 应优先回放模型表归属，其次回落主 function"
            }
            check(soloErrorMessage("solo:1005").contains("套餐") && soloErrorCode("solo:1005") == "model_plan_required") {
                "自检失败：1005 应映射成套餐不支持提示"
            }
            check(soloErrorCode("solo:4011") == "rate_limit" && !isWrongFunctionError("solo:1005")) {
                "自检失败：4011 应映射限流，1005 不应触发 function 重试"
            }
            val http4011 = failureLogFields(
                TraeRegion.CN, "u1", "m1", 1, "solo:http:4011", false, null, 25,
            )
            val sse4011 = failureLogFields(
                TraeRegion.SG, "u2", "m2", 2, "solo:4011", true, 18, 30,
            )
            check(http4011.contains("region=CN") && http4011.contains("uid=u1") &&
                http4011.contains("model=m1") && http4011.contains("attempt=1") &&
                http4011.contains("channel=HTTP") && http4011.contains("code=4011") &&
                http4011.contains("choices=false") && http4011.contains("cooldownDecision=COOLDOWN") &&
                http4011.contains("firstByteMs=-1") && http4011.contains("totalMs=25")) {
                "自检失败：HTTP 4011 日志缺少判因字段：$http4011"
            }
            check(sse4011.contains("region=SG") && sse4011.contains("channel=SSE") &&
                sse4011.contains("code=4011") && sse4011.contains("choices=true") &&
                sse4011.contains("firstByteMs=18")) {
                "自检失败：SSE 4011 日志没有与 HTTP 4011 区分：$sse4011"
            }
            check(listOf("token=", "refreshToken", "prompt=", "DeviceProof", "deviceId=")
                .none { it in http4011 || it in sse4011 }) {
                "自检失败：4011 日志白名单不应包含凭证、prompt 或设备私密材料"
            }
            val diagHeadersObj = Headers.headersOf(
                "x-tt-logid", "log-123",
                "x-tt-trace-id", "trace\tforged",
                "x-dsa-origin-status", "403",
                "authorization", "Bearer secret-token",
            )
            val diagText = diagHeaders(diagHeadersObj)
            check(diagText == "x-tt-logid=log-123;x-tt-trace-id=trace forged;x-dsa-origin-status=403" &&
                !diagText.contains("secret") && !diagText.contains("\n")) {
                "自检失败：诊断头白名单/清洗不符：$diagText"
            }
            val diagLog = failureLogFields(
                TraeRegion.CN, "u1", "m1", 1, "agent:http:403", false, null, 25, diag = diagText,
            )
            check(diagLog.endsWith(" diag=$diagText") && !diagLog.contains("token=")) {
                "自检失败：失败日志应追加白名单诊断头：$diagLog"
            }
            check(soloErrorCode("agent:4011_denied") == "access_denied" &&
                soloErrorMessage("agent:4011_denied").contains("拒绝") &&
                soloErrorCode("agent:context_too_long") == "context_length_exceeded" &&
                soloErrorCode("agent:4026") == "context_length_exceeded" &&
                soloErrorCode("agent:compaction_required") == "context_length_exceeded" &&
                soloErrorMessage("agent:context_too_long").contains("对话过长") &&
                soloErrorMessage("agent:4026").contains("对话过长")) {
                "自检失败：4011 拒绝与长上下文错误映射不符"
            }
            check(isWrongFunctionError("solo:4001") && isWrongFunctionError("solo:4023")) {
                "自检失败：4001/4023 应视为 function 不匹配"
            }
            val agent = JSONArray()
                .put(JSONObject().put("id", "new").put("name", "新模型").put("member_only", true))
                .put(JSONObject().put("id", "old").put("name", "旧模型").put("context_length", 1000))
            val main = JSONArray().put(JSONObject().put("id", "old").put("name", "旧模型"))
            val merged = mergeCatalog(
                listOf(Triple("new", "新模型", 1000L), Triple("old", "旧模型", 2000L), Triple("ghost", "名录独有", 3000L)),
                agent, main)!!
            check(merged.length() == 3 && merged.getJSONObject(0).getString("id") == "new") {
                "自检失败：合并结果应按名录顺序，且保留名录独有的项"
            }
            check(merged.getJSONObject(0).getBoolean("member_only")) { "自检失败：详细表的标签应保留" }
            check(merged.getJSONObject(0).getString("function") == AGENT_FUNCTION &&
                merged.getJSONObject(1).getString("function") == FUNCTION) {
                "自检失败：归属 function 应按主表里有没有它来定"
            }
            check(merged.getJSONObject(1).getLong("context_length") == 2000L) {
                "自检失败：名录有窗口时应以名录为准（只有它带 max 那档），覆盖详细表的"
            }
            check(merged.getJSONObject(2).getLong("context_length") == 3000L) {
                "自检失败：名录独有项应带名录的上下文窗口"
            }
            val noCtx = mergeCatalog(listOf(Triple("ghost", "名录独有", 0L)), null, null)!!
            check(!noCtx.getJSONObject(0).has("context_length")) {
                "自检失败：名录也没给窗口时不该编默认值"
            }
            check(functionOf(merged, "new") == AGENT_FUNCTION && functionOf(merged, "nope") == null) {
                "自检失败：functionOf 应按 id 查、查不到返回 null"
            }
            check(mergeCatalog(emptyList(), agent, main) == null) { "自检失败：空名录不应产出表（否则会覆盖旧表）" }
        }

        // 签到状态解析：用**上游真实返回**当 fixture（2026-09-25 真账号 dump 的原文）
        val real = parseCheckin(JSONObject(
            """{"checked_in":true,"code":0,"credits":150,"did_checked_in":false,""" +
                """"enable":true,"extra_credits":50,"message":"success"}"""
        )) ?: throw IllegalStateException("自检失败：code=0 的正常返回不该解析失败")
        check(real.checkedIn) { "自检失败：checked_in=true 应解析为已签" }
        check(real.credits == 150L) { "自检失败：credits 应解析为 150" }
        check(real.enable) { "自检失败：enable=true 应解析为开放签到" }
        // 未签 + 未开放：两个布尔必须各自独立解析（混了会让按钮该灰的时候可点）
        val fresh = parseCheckin(JSONObject("""{"checked_in":false,"enable":false,"credits":100}"""))
            ?: throw IllegalStateException("自检失败：无 code 字段应按 0 放行")
        check(!fresh.checkedIn && !fresh.enable) { "自检失败：未签/未开放应都为 false" }
        check(fresh.credits == 100L) { "自检失败：未签时 credits 仍应解析" }
        // 字段缺失不许崩（上游加字段/少字段都要活）
        val empty = parseCheckin(JSONObject("{}"))
            ?: throw IllegalStateException("自检失败：字段缺失应回落而非判失败")
        check(!empty.checkedIn && !empty.enable && empty.credits == 0L) { "自检失败：字段缺失应回落而非抛异常" }
        // 业务失败必须判"查不到状态"：失效 token 的真实返回（2026-12-10 实测）带 enable:false，
        // 不看 code 就会被读成"该账号未开放签到"并持久化 —— 概览与账号页自相矛盾的根因。
        check(parseCheckin(JSONObject(
            """{"checked_in":false,"code":1001,"enable":false,""" +
                """"message":"We're sorry, but we are not able to authenticate you."}"""
        )) == null) { "自检失败：code=1001 必须判为查不到状态，不许读成未开放签到" }

        // 签到成功的判据是「成功码 AND 状态跃迁」的**合取**，两个方向都要钉住：
        // 只会 code → 被"HTTP 200 + 业务拒绝"骗；只看跃迁 → 把 code=9004 的
        // "今天早已签过"误报成"这次签上了"（积分并不会变，这就是误报的残留形态）
        check(checkinSucceeded(fresh, real, 0)) { "自检失败：成功码+未签→已签应判成功" }
        check(!checkinSucceeded(fresh, fresh, 0)) { "自检失败：状态没变不许报成功（误报根因）" }
        check(!checkinSucceeded(fresh, real, 9004)) { "自检失败：9004 是已签过，不算本次刚签上" }
        check(!checkinSucceeded(fresh, real, null)) { "自检失败：网络失败不许报成功" }
        check(!checkinSucceeded(fresh, real, -1)) { "自检失败：码缺失（-1）不许报成功" }
        check(!checkinSucceeded(real, real, 0)) { "自检失败：本来就已签不算本次成功" }
        check(!checkinSucceeded(null, null, 0)) { "自检失败：查不到状态不许报成功" }
        check(!checkinSucceeded(fresh, null, 0)) { "自检失败：重查失败不许报成功" }

        // 模型名信任边界：合法名原样透传；非法名（JSON 注入/控制字符/超长）本地拒绝。
        // 这钉的是"客户端不能靠 model 字段篡改出站 JSON"。
        check(MODEL_ID_RE.matches("DeepSeek-V4-Flash")) { "自检失败：正常模型名被判非法" }
        check(MODEL_ID_RE.matches("glm-5.3")) { "自检失败：带点的模型名被判非法" }
        check(MODEL_ID_RE.matches("o4-mini")) { "自检失败：带连字符的模型名被判非法" }
        check(!MODEL_ID_RE.matches("a\",\"x\":\"1")) { "自检失败：注入型 model 必须被拒" }
        check(!MODEL_ID_RE.matches("a\nb")) { "自检失败：含换行的 model 必须被拒" }
        check(!MODEL_ID_RE.matches("")) { "自检失败：空 model 形状必须被判非法" }
        check(!MODEL_ID_RE.matches("a".repeat(65))) { "自检失败：超长 model 必须被拒" }
        // 模型解析（0.4.81）：目录已加载时缺失回落目录内可用项；非法/未知/空目录本地拒绝。
        // 夹具 25 项、不含旧默认 DeepSeek-V4-Flash（它在目录外，送上游会撞 4011/4001）。
        run {
            val catalog = JSONArray()
                .put(JSONObject().put("id", "vip-only").put("member_only", true))
                .put(JSONObject().put("id", "doubao-seed-2.2-turbo").put("member_only", false))
            for (i in 2 until 25) catalog.put(JSONObject().put("id", "model-$i"))
            check(catalog.length() == 25 && !catalog.toString().contains("DeepSeek-V4-Flash")) {
                "自检前提失败：模型目录夹具应为 25 项且不含旧默认模型"
            }
            check(resolveModel("", catalog) == ModelResolution.Ok("doubao-seed-2.2-turbo")) {
                "自检失败：空白 model 应回落目录内非会员首项"
            }
            check(resolveModel("   ", catalog) == ModelResolution.Ok("doubao-seed-2.2-turbo")) {
                "自检失败：纯空格 model 应回落目录内非会员首项"
            }
            check(resolveModel("model-7", catalog) == ModelResolution.Ok("model-7")) {
                "自检失败：目录内合法 model 应原样通过"
            }
            val allVip = JSONArray().put(JSONObject().put("id", "vip-a").put("member_only", true))
            check(resolveModel("", allVip) == ModelResolution.Ok("vip-a")) {
                "自检失败：全会员目录应回落目录第一条"
            }
            val bad = resolveModel("bad\"name", catalog)
            check(bad is ModelResolution.Rejected && bad.code == "invalid_model" &&
                bad.message == "模型名非法：bad\"name") {
                "自检失败：非法形状 model 应本地拒绝 invalid_model，得到 $bad"
            }
            val unknown = resolveModel("no-such-model-xyz", catalog)
            check(unknown is ModelResolution.Rejected && unknown.code == "model_not_found" &&
                unknown.message.contains("no-such-model-xyz") &&
                unknown.message.contains("当前目录 25 个")) {
                "自检失败：目录外 model 应本地拒绝 model_not_found，得到 $unknown"
            }
            check(resolveModel("MODEL-7", catalog) is ModelResolution.Rejected) {
                "自检失败：目录 id 匹配必须区分大小写"
            }
            val emptyCatalog = resolveModel("glm-5.3", JSONArray())
            check(emptyCatalog is ModelResolution.Rejected && emptyCatalog.code == "model_catalog_not_ready") {
                "自检失败：空目录必须本地拒绝 model_catalog_not_ready，得到 $emptyCatalog"
            }
            val blankIds = resolveModel("glm-5.3", JSONArray().put(JSONObject().put("id", "  ")))
            check(blankIds is ModelResolution.Rejected && blankIds.code == "model_catalog_not_ready") {
                "自检失败：无非空 id 的目录也应按空目录拒绝"
            }
            // 真跑一遍查表路径：解析后的目录 id 原样写入 config_name/model；非法形状直接抛异常、不回落。
            val body = prepareBody(JSONObject().put("model", "model-7").put("messages", JSONArray()), quiet = true)
            check(body.getString("config_name") == "model-7" && body.getString("model") == "model-7") {
                "自检失败：prepareBody 应保留解析后的目录 id"
            }
            check(runCatching {
                prepareBody(JSONObject().put("model", "bad\"name").put("messages", JSONArray()), quiet = true)
            }.isFailure) { "自检失败：prepareBody 必须拒绝非法 model，不得回落默认" }
        }

        // 排队提示的生命周期：入队回调一次，开始出正文（离开队列）就应回调 onQueueEnd，
        // 且整条流里只回调一次 —— 否则排队弹窗会在正文输出期间每 20 秒继续误弹。
        val sse = "event: request_wait_in_queue\ndata: {\"position\":3}\n\n" +
            "event: output\ndata: {\"response\":\"hi\"}\n\n" +
            "event: done\ndata: {\"finish_reason\":\"stop\"}\n\n"
        val queueAhead = ArrayList<Int>()
        var queueEnds = 0
        var chunksBeforeQueueEnd = -1
        val chunks = ArrayList<String>()
        streamSse(
            java.io.BufferedReader(java.io.StringReader(sse)),
            { chunks.add(it) },
            { _, _ -> },
            { a -> queueAhead.add(a) },
            {
                queueEnds++
                if (chunksBeforeQueueEnd < 0) chunksBeforeQueueEnd = chunks.size
            },
        )
        check(queueAhead == listOf(2)) { "自检失败：排队名次应按 position-1 回调" }
        check(queueEnds == 1) { "自检失败：离开队列后 onQueueEnd 应且只应回调一次" }
        check(chunksBeforeQueueEnd == 0) { "自检失败：出正文前就应结束排队态" }
        check(chunks.any { it.contains("\"choices\"") }) { "自检失败：排队后的 output 应正常产出正文块" }

        // ---- 本地按账号排队：动态上限 / 取消 / 超时 / FIFO ----
        run {
            check(effectiveConcurrencyLimit(0) == 1 && effectiveConcurrencyLimit(1) == 1) {
                "自检失败：单可用账号并发上限应为 1"
            }
            check(effectiveConcurrencyLimit(2) == 2 && effectiveConcurrencyLimit(5) == 2) {
                "自检失败：多可用账号每号并发上限应为 2"
            }
            val gate = AccountGate()
            check(gate.acquire(1, null, 1000) == AccountGate.Result.OK) { "自检失败：1 路闸门应能拿到第 1 个名额" }
            check(!gate.hasIdleSlot(1)) { "自检失败：1 路闸门占满后不应有空闲名额" }
            check(gate.acquire(1, null, 30) == AccountGate.Result.TIMEOUT) { "自检失败：闸门占满时第 2 个请求应等待超时" }
            // 动态上限 2：占着 1 个名额时还能再拿第 2 个，但第 3 个必须等
            check(gate.acquire(2, null, 1000) == AccountGate.Result.OK) { "自检失败：2 路闸门应允许第 2 个并发" }
            check(!gate.hasIdleSlot(2)) { "自检失败：2 路闸门占满后不应有空闲名额" }
            check(gate.acquire(2, null, 30) == AccountGate.Result.TIMEOUT) { "自检失败：2 路闸门占满后第 3 个请求应等待" }
            gate.release()
            gate.release()
            check(gate.hasIdleSlot(1)) { "自检失败：释放名额后闸门应重新空闲" }

            val cancelled = CancelSignal().also { it.cancel() }
            check(gate.acquire(1, cancelled, 1000) == AccountGate.Result.CANCELLED) {
                "自检失败：已取消的请求排队应立即返回 CANCELLED"
            }

            // 公平 FIFO：先排队的线程先拿到名额；第二个必须等第一个释放
            val fair = AccountGate()
            check(fair.acquire(1, null, 1000) == AccountGate.Result.OK) { "自检失败：FIFO 测试初始化失败" }
            val order = java.util.Collections.synchronizedList(ArrayList<String>())
            val first = thread(name = "gate-fifo-1", isDaemon = true) {
                if (fair.acquire(1, null, 2000) == AccountGate.Result.OK) {
                    order.add("t1")
                    Thread.sleep(60)
                    fair.release()
                }
            }
            val deadline1 = System.currentTimeMillis() + 1000
            while (fair.waiterCount() < 1 && System.currentTimeMillis() < deadline1) Thread.sleep(5)
            check(fair.waiterCount() == 1) { "自检失败：FIFO 第 1 个等待者未入队" }
            val second = thread(name = "gate-fifo-2", isDaemon = true) {
                if (fair.acquire(1, null, 2000) == AccountGate.Result.OK) {
                    order.add("t2")
                    fair.release()
                }
            }
            val deadline2 = System.currentTimeMillis() + 1000
            while (fair.waiterCount() < 2 && System.currentTimeMillis() < deadline2) Thread.sleep(5)
            check(fair.waiterCount() == 2) { "自检失败：FIFO 第 2 个等待者未入队" }
            fair.release()
            first.join(2000)
            second.join(2000)
            check(!first.isAlive && !second.isAlive) { "自检失败：排队线程未在限时内结束" }
            check(order == listOf("t1", "t2")) { "自检失败：排队应按 FIFO 公平放行，得到 $order" }

            check(accountKey(TraeRegion.CN, "u1") != accountKey(TraeRegion.SG, "u1") &&
                accountKey(TraeRegion.CN, "u1") != accountKey(TraeRegion.CN, "u2")) {
                "自检失败：账号排队 key 必须按 host + uid 隔离"
            }
            check(soloErrorMessage("local_queue_timeout").contains("本地排队")) {
                "自检失败：本地排队超时应返回中文提示"
            }
        }
        TraeAgentV3Upstream.selfCheck()
        TraeAgentV5Upstream.selfCheck()
        agentV3RoutingSelfCheck()
        transportRetrySelfCheck()
        android.util.Log.i(TAG, "上游自检全部通过")
    }

    /** 同一账号（按 host + uid 区分）本地并发闸门；不同账号互不阻塞。 */
    private val queueGates = ConcurrentHashMap<String, AccountGate>()

    private fun accountKey(region: TraeRegion, uid: String): String = "${region.agentHost}\u0000$uid"

    /** 单可用账号 1 路，多可用账号每号 2 路。 */
    internal fun effectiveConcurrencyLimit(usableAccounts: Int): Int = if (usableAccounts >= 2) 2 else 1

    internal fun hasIdleSlot(region: TraeRegion, uid: String, limit: Int): Boolean =
        queueGates[accountKey(region, uid)]?.hasIdleSlot(limit) ?: true

    internal fun waiterCount(region: TraeRegion, uid: String): Int =
        queueGates[accountKey(region, uid)]?.waiterCount() ?: 0

    /**
     * 转发到 Trae 并流式转换。每产生一块要写给客户端的内容就调用 [out]（已是完整 `data: ...\n\n`）。
     * 流转结束后（成功/出错）调用 [onResult]：参数为 最终 usage（可能 null）与 错误类型（null=成功）。
     *
     * CN 个人非 SaaS 号：默认 V5 原生（`/api/agent/v5/generate`）→ 预输出失败单次回退 V3+Helios；
     * 绝不回退已对个人号失效的 `llm_utils_chat`，已吐 choices 后绝不换通道重放，取消立即终止。
     * SG / SaaS token：保持原 `llm_utils_chat` 直连候选路径。
     */
    fun chatStream(
        prepared: JSONObject,
        traeToken: String,
        uid: String,
        region: TraeRegion,
        out: (String) -> Unit,
        cancel: CancelSignal? = null,
        onQueue: (Int) -> Unit = {},
        onQueueEnd: () -> Unit = {},
        concurrencyLimit: Int = 1,
        onResult: (JSONObject?, String?) -> Unit,
    ) {
        chatStreamWithTransports(
            prepared, traeToken, uid, region, out, cancel, onQueue, onQueueEnd, concurrencyLimit,
            direct = { fn, attempt, directOut, endQueue, result ->
                soloChat(prepared, traeToken, uid, region, fn, directOut, onQueue, endQueue, cancel, attempt, result)
            },
            agent = { attempt, agentOut, result ->
                TraeAgentV3Upstream.chat(
                    prepared, traeToken, uid, client, agentOut, cancel, result, attempt,
                    onQueue = onQueue, onQueueEnd = onQueueEnd,
                )
            },
            v5 = { attempt, v5Out, result ->
                TraeAgentV5Upstream.chat(
                    prepared, traeToken, uid, client, v5Out, cancel, result, attempt,
                    onQueue = onQueue, onQueueEnd = onQueueEnd,
                )
            },
            onResultRaw = onResult,
        )
    }

    /** 传输可替换，编排仍走真实 AccountGate/cancel/choices 状态；自检因此无需网络。 */
    private fun chatStreamWithTransports(
        prepared: JSONObject,
        traeToken: String,
        uid: String,
        region: TraeRegion,
        out: (String) -> Unit,
        cancel: CancelSignal?,
        onQueue: (Int) -> Unit,
        onQueueEnd: () -> Unit,
        concurrencyLimit: Int,
        direct: (String, Attempt, (String) -> Unit, () -> Unit, (JSONObject?, String?) -> Unit) -> Unit,
        agent: (Attempt, (String) -> Unit, (JSONObject?, String?) -> Unit) -> Unit,
        v5: (Attempt, (String) -> Unit, (JSONObject?, String?) -> Unit) -> Unit = { _, _, result -> result(null, "agent:ineligible") },
        quiet: Boolean = false,
        wait: ((Long) -> Boolean)? = null,
        onResultRaw: (JSONObject?, String?) -> Unit,
    ) {
        // 终态错误只认最后一次 onResult 回调（回落成功时 err=null），不能把中间直连错误码当最终结果写日志。
        var finalErr: String? = null
        val onResult: (JSONObject?, String?) -> Unit = { u, e ->
            val modelName = prepared.optString("config_name", prepared.optString("model"))
            if (uid.isNotBlank() && modelName.isNotBlank()) {
                if (e == null) CreditMonitor.clearModelCooldown(uid, modelName)
                else if (region == TraeRegion.CN && isModelDeniedError(e)) CreditMonitor.markModelCooldown(uid, modelName)
            }
            // 真实运行路径的最终拒访才计入同设备/同网络熔断；自检/quiet 路由不污染运行时状态。
            if (!quiet && e != null && region == TraeRegion.CN && uid.isNotBlank() &&
                (isModelDeniedError(e) || e == "agent:access_rejected" || e == "agent:http:403")) {
                CreditMonitor.noteDeniedUid(uid)
            }
            finalErr = e
            onResultRaw(u, e)
        }
        val budget = cancel?.requestBudget ?: RequestBudget()
        if (cancel?.isCancelled == true) { onResult(null, "cancelled"); return }
        if (budget.remaining <= 0) {
            // 预算已用尽（典型：LocalFakeServer 换号入口）：0 上游调用，直接补最后一次错误的终态帧。
            val last = budget.lastError ?: "interrupted"
            out(errorFrame(soloErrorMessage(last), soloErrorCode(last)))
            onResult(null, last)
            return
        }
        val sessionId = budget.sessionId(prepared.optString("session_id", "").trim())
        val gate = queueGates.computeIfAbsent(accountKey(region, uid)) { AccountGate() }
        val limit = concurrencyLimit.coerceAtLeast(1)
        val queueStart = System.nanoTime()
        if (!quiet && !gate.hasIdleSlot(limit)) {
            android.util.Log.i(TAG, "本地账号并发已满（上限 $limit），开始排队（最多 ${QUEUE_WAIT_MS / 1000}s）")
        }
        var queueWaitMs = 0L
        when (gate.acquire(limit, cancel, QUEUE_WAIT_MS)) {
            AccountGate.Result.CANCELLED -> { onResult(null, "cancelled"); return }
            AccountGate.Result.TIMEOUT -> {
                if (!quiet) android.util.Log.w(TAG, "本地排队超时（${QUEUE_WAIT_MS / 1000}s，并发上限 $limit）")
                out(errorFrame(soloErrorMessage("local_queue_timeout"), "local_queue_timeout"))
                onResult(null, "local_queue_timeout")
                return
            }
            AccountGate.Result.OK -> {
                queueWaitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - queueStart)
                if (!quiet && queueWaitMs >= 50) android.util.Log.i(TAG, "本地排队结束，等待 ${queueWaitMs}ms 后获得名额（上限 $limit）")
            }
        }
        val execStartWallMs = System.currentTimeMillis()
        var emitted = false
        var err: String? = null
        try {
            var usage: JSONObject? = null
            val cnPersonal = region == TraeRegion.CN && uid.isNotBlank() && !TraeAgentV3Upstream.isSaasToken(traeToken)
            val waitCancellable: (Long) -> Boolean = wait ?: { ms ->
                cancel?.awaitCancelled(ms) ?: try {
                    Thread.sleep(ms); false
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt(); true
                }
            }

            /** 单次逻辑调用内的传输退避：预算不足不发请求；首事件后/已出 choices 绝不重试。 */
            fun runWithRetry(
                prefix: String,
                noResult: String,
                call: (Attempt, (JSONObject?, String?) -> Unit) -> Unit,
            ): Triple<JSONObject?, String?, String> {
                var silentRetries = 0
                var lastDiag = ""
                while (true) {
                    if (!budget.tryConsume()) return Triple(null, budget.lastError ?: noResult, lastDiag)
                    val attempt = Attempt(sessionId)
                    var attemptUsage: JSONObject? = null
                    var attemptErr: String? = null
                    var settled = false
                    try {
                        call(attempt) { u, e -> settled = true; attemptUsage = u; attemptErr = e }
                    } catch (e: Exception) {
                        settled = true
                        attemptErr = "$prefix:exception:${e.javaClass.simpleName}"
                    }
                    lastDiag = attempt.diag
                    if (cancel?.isCancelled == true) return Triple(attemptUsage, "cancelled", lastDiag)
                    if (settled && attemptErr == null) return Triple(attemptUsage, null, lastDiag)
                    val failure = attemptErr ?: noResult
                    budget.recordFailure(failure)
                    val isSilent = failure == "agent:silent" || failure == "solo:silent"
                    val silentCapped = isSilent && silentRetries >= MAX_SILENT_RETRIES
                    if (!emitted && !attempt.firstEvent && isRetryableTransportError(failure) && !silentCapped && budget.remaining > 0) {
                        if (isSilent) silentRetries++
                        val delayMs = budget.nextRetryDelayMs()
                        if (!quiet) {
                            android.util.Log.w(TAG, "传输退避 ${delayMs}ms（已重试 ${budget.transportRetries} 次，剩余预算 ${budget.remaining}）err=$failure")
                        }
                        if (waitCancellable(delayMs) || cancel?.isCancelled == true) return Triple(attemptUsage, "cancelled", lastDiag)
                        continue
                    }
                    return Triple(attemptUsage, failure, lastDiag)
                }
            }

            /** 跑一条 agent 通道（V5 或 V3+Helios），统一维护 choices 状态、首字节耗时与日志。 */
            fun runAgentTransport(
                label: String,
                transport: (Attempt, (String) -> Unit, (JSONObject?, String?) -> Unit) -> Unit,
            ): Triple<JSONObject?, String?, String> {
                val start = System.nanoTime()
                var firstByteMs: Long? = null
                val guarded: (String) -> Unit = guarded@{ frame ->
                    if (cancel?.isCancelled == true) return@guarded
                    if (firstByteMs == null) firstByteMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                    if (frame.contains("\"choices\"")) emitted = true
                    out(frame)
                }
                val (u, e, diag) = runWithRetry("agent", "agent:no_result") { attempt, result ->
                    transport(attempt, guarded, result)
                }
                if (e != null && !quiet) {
                    val fields = failureLogFields(region, uid, prepared.optString("config_name"), budget.transportRetries + 1,
                        e, emitted, firstByteMs, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), diag = diag)
                    android.util.Log.w(TAG, "$label 失败 $fields")
                }
                return Triple(u, e, diag)
            }

            fun finishEmittedFailure(failErr: String): Boolean {
                if (cancel?.isCancelled == true || failErr == "cancelled") { onResult(null, "cancelled"); return true }
                if (!emitted) return false
                if (failErr != "interrupted") out(errorFrame(soloErrorMessage(failErr), "upstream_error"))
                onResult(null, failErr)
                return true
            }

            if (cnPersonal) {
                val v3Model = prepared.optString("config_name", prepared.optString("model"))
                val v3Eligible = TraeAgentV3Upstream.eligible(prepared, traeToken, uid, region)
                var v3Tried = false
                // 近 1 小时内同一账号×模型 V3 兜底成功过：直接先走 V3，避免每次再撞一遍 V5 的 4011/U002。
                if (v3Eligible && budget.remaining > 0 &&
                    TraeAgentV3Upstream.preferenceActive(region, uid, model = v3Model)) {
                    v3Tried = true
                    if (!quiet) android.util.Log.w(TAG, "agent-v3 1 小时内已成功过，本请求优先 V3")
                    val (v3Usage, v3Err, _) = runAgentTransport("agent-v3", agent)
                    if (cancel?.isCancelled == true || v3Err == "cancelled") { onResult(null, "cancelled"); return }
                    if (v3Err == null) { onResult(v3Usage, null); return }
                    TraeAgentV3Upstream.clearPreference(region, uid, model = v3Model)
                    if (finishEmittedFailure(v3Err)) return
                    // 优先 V3 失败：清除优先状态，继续走一次 V5 主通道（若还有预算）。
                }

                val (v5Usage, v5Err, _) = runAgentTransport("agent-v5", v5)
                if (cancel?.isCancelled == true || v5Err == "cancelled") { onResult(null, "cancelled"); return }
                if (v5Err == null) { onResult(v5Usage, null); return }
                if (finishEmittedFailure(v5Err)) return

                // V5 预输出失败：只在当前轮无图片（V3 eligible）且错误属于可回退类别时，回退 V3+Helios 一次。
                // 绝不回退 llm_utils_chat（个人号已实测持续 4011/U002 死亡）。
                val v5Failure = v5Err ?: budget.lastError ?: "agent:empty"
                if (v3Eligible && !v3Tried && budget.remaining > 0 && TraeAgentV5Upstream.shouldFallbackV5ToV3(v5Failure)) {
                    if (!quiet) android.util.Log.w(TAG, "agent-v5 预输出失败 err=$v5Failure，回退 agent-v3(Helios) 一次")
                    val (v3Usage, v3Err, _) = runAgentTransport("agent-v3", agent)
                    if (cancel?.isCancelled == true || v3Err == "cancelled") { onResult(null, "cancelled"); return }
                    if (v3Err == null) {
                        TraeAgentV3Upstream.markSuccess(region, uid, model = v3Model)
                        onResult(v3Usage, null); return
                    }
                    TraeAgentV3Upstream.clearPreference(region, uid, model = v3Model)
                    if (finishEmittedFailure(v3Err)) return
                    val finalAgentErr = v3Err ?: v5Failure
                    out(errorFrame(soloErrorMessage(finalAgentErr), soloErrorCode(finalAgentErr)))
                    onResult(v3Usage ?: v5Usage, finalAgentErr)
                    return
                }
                out(errorFrame(soloErrorMessage(v5Failure), soloErrorCode(v5Failure)))
                onResult(v5Usage, v5Failure)
                return
            }

            // 非 CN 个人号（SG / SaaS token）：保留原 llm_utils_chat 直连候选路径，行为不变。
            val model = prepared.optString("config_name")
            val modelFn = functionOf(ModelsRepo.current(), model)
            val candidates = soloFunctionCandidates(region, modelFn)
            if (budget.remaining > 0) {
                for ((idx, fn) in candidates.withIndex()) {
                    val attemptStart = System.nanoTime()
                    var firstByteMs: Long? = null
                    var queueEnded = false
                    val endAttemptQueue = {
                        if (!queueEnded) { queueEnded = true; onQueueEnd() }
                    }
                    val guarded: (String) -> Unit = guarded@{ s ->
                        if (cancel?.isCancelled == true) return@guarded
                        if (firstByteMs == null) {
                            firstByteMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - attemptStart)
                        }
                        if (s.contains("\"choices\"")) emitted = true
                        out(s)
                    }
                    val (attemptUsage, attemptErr, attemptDiag) = runWithRetry("solo", "solo:exception:no_result") { attempt, result ->
                        try {
                            direct(fn, attempt, guarded, endAttemptQueue, result)
                        } finally {
                            endAttemptQueue()
                        }
                    }
                    if (cancel?.isCancelled == true || attemptErr == "cancelled") {
                        onResult(null, "cancelled"); return
                    }
                    if (attemptErr == null) { onResult(attemptUsage, null); return }
                    val failure = attemptErr
                    usage = attemptUsage
                    err = failure
                    val totalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - attemptStart)
                    val failureFields = failureLogFields(
                        region, uid, model, idx + 1, failure, emitted, firstByteMs, totalMs, diag = attemptDiag,
                    )
                    if (!quiet) android.util.Log.w(TAG, "直连失败 $failureFields")
                    if (emitted) {
                        // 已经吐过正文：不能换 function 重来（会把两段不连贯内容拼进同一个流），如实报错。
                        // "interrupted" 时传输层已经补过 [DONE]，不能再追一个错误帧。
                        if (failure != "interrupted") out(errorFrame(soloErrorMessage(failure), "solo_error"))
                        onResult(null, failure)
                        return
                    }
                    val next = candidates.getOrNull(idx + 1)
                    if (next != null && isWrongFunctionError(failure) && budget.remaining > 0) {
                        if (!quiet) android.util.Log.w(TAG, "直连重试 $failureFields nextFunction=$next")
                        continue
                    }
                    break
                }
            }
            if (cancel?.isCancelled == true) { onResult(null, "cancelled"); return }
            val finalErr = err ?: budget.lastError ?: "interrupted"
            out(errorFrame(soloErrorMessage(finalErr), soloErrorCode(finalErr)))
            onResult(usage, finalErr)
        } finally {
            if (!quiet) {
                android.util.Log.i(TAG, "耗时拆分 uid=$uid model=${prepared.optString("config_name")} queueMs=$queueWaitMs execMs=${System.currentTimeMillis() - execStartWallMs} emitted=$emitted err=${finalErr ?: "none"}")
            }
            gate.release()
        }
    }

    /** 真编排 + 假传输：覆盖 CN 个人号 V5→V3+Helios、绝不回旧直连、零重放、取消，以及 SG/SaaS 原直连路径。 */
    private fun agentV3RoutingSelfCheck() {
        val base = JSONObject().put("config_name", "glm-5").put("model", "glm-5")
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "hi")))
        val choice = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"}}]}\n\n"
        val done = "data: [DONE]\n\n"
        val usage = JSONObject().put("prompt_tokens", 5).put("completion_tokens", 2).put("total_tokens", 7)

        data class R(val frames: List<String>, val usage: JSONObject?, val err: String?)

        fun route(
            uid: String,
            region: TraeRegion = TraeRegion.CN,
            token: String = "personal",
            request: JSONObject = base,
            cancel: CancelSignal? = null,
            wait: ((Long) -> Boolean)? = { false },
            direct: (String, Attempt, (String) -> Unit, () -> Unit, (JSONObject?, String?) -> Unit) -> Unit =
                { _, _, _, _, cb -> cb(null, "solo:4011") },
            agent: (Attempt, (String) -> Unit, (JSONObject?, String?) -> Unit) -> Unit,
            v5: (Attempt, (String) -> Unit, (JSONObject?, String?) -> Unit) -> Unit,
        ): R {
            val frames = ArrayList<String>()
            val results = ArrayList<Pair<JSONObject?, String?>>()
            chatStreamWithTransports(
                request, token, uid, region, frames::add, cancel, {}, {}, 1,
                direct, agent, v5 = v5, quiet = true, wait = wait,
            ) { u, e -> results.add(u to e) }
            check(results.size == 1) { "自检失败：路由 fake onResult 必须恰好一次" }
            check(hasIdleSlot(region, uid, 1)) { "自检失败：路由 fake 后 AccountGate 未释放" }
            return R(frames, results[0].first, results[0].second)
        }

        fun v5Ok(out: (String) -> Unit, cb: (JSONObject?, String?) -> Unit) {
            out(choice); out(done); cb(usage, null)
        }
        fun v3Ok(out: (String) -> Unit, cb: (JSONObject?, String?) -> Unit) {
            val raw = "event: thought\ndata: {\"thought\":\"from-v3\"}\n\n" +
                "event: token_usage\ndata: {\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}\n\n" +
                "event: turn_completion\ndata: {\"task_completion\":true}\n\n"
            TraeAgentV3Upstream.consume(raw.reader().buffered(), "glm-5", emptySet(), out, null, cb)
        }
        fun doneCount(frames: List<String>) = frames.sumOf { it.split("data: [DONE]").size - 1 }
        fun errCount(frames: List<String>) = frames.count { it.contains("\"error\"") }

        // 1. V5 直接成功：不碰 V3、不碰 llm_utils_chat
        run {
            var v5C = 0; var v3C = 0; var dC = 0
            val r = route("v5-ok",
                direct = { _, _, _, _, cb -> dC++; cb(null, "solo:4011") },
                agent = { _, _, cb -> v3C++; cb(null, null) },
                v5 = { _, out, cb -> v5C++; v5Ok(out, cb) })
            check(v5C == 1 && v3C == 0 && dC == 0 && r.err == null && r.usage?.getInt("prompt_tokens") == 5 && doneCount(r.frames) == 1) {
                "自检失败：CN 个人号应默认走 V5 且不碰 V3/旧直连（v5=$v5C v3=$v3C direct=$dC）"
            }
        }

        // 2. V5 预输出失败回退 V3+Helios 一次且绝不回旧直连（非传输退避类错误）
        for (code in listOf("agent:4011", "agent:4011_denied", "agent:empty", "agent:5100010", "agent:http:500")) {
            var v5C = 0; var v3C = 0; var dC = 0
            val r = route("v5-fb-$code",
                direct = { _, _, _, _, cb -> dC++; cb(null, null) },
                agent = { _, out, cb -> v3C++; v3Ok(out, cb) },
                v5 = { _, _, cb -> v5C++; cb(null, code) })
            check(v5C == 1 && v3C == 1 && dC == 0 && r.err == null &&
                r.frames.joinToString("").contains("from-v3") && errCount(r.frames) == 0 && doneCount(r.frames) == 1) {
                "自检失败：V5 $code 预输出失败应单次回退 V3+Helios 且不回旧直连（v5=$v5C v3=$v3C direct=$dC err=${r.err}）"
            }
        }

        // 2b. V5 4011_denied 后 V3 成功：同一账号×模型 1 小时内后续请求直接优先 V3，不再先撞一遍 V5
        run {
            var v5C = 0; var v3C = 0
            val first = route("v5-pref", agent = { _, out, cb -> v3C++; v3Ok(out, cb) },
                v5 = { _, _, cb -> v5C++; cb(null, "agent:4011_denied") })
            val second = route("v5-pref", agent = { _, out, cb -> v3C++; v3Ok(out, cb) },
                v5 = { _, out, cb -> v5C++; v5Ok(out, cb) })
            check(first.err == null && second.err == null && v5C == 1 && v3C == 2) {
                "自检失败：V3 兜底成功后同账号×模型 1 小时内应优先 V3（v5=$v5C v3=$v3C）"
            }
            TraeAgentV3Upstream.clearPreference(TraeRegion.CN, "v5-pref", model = "glm-5")
        }

        // 2c. 两端 4011 失败：按账号×模型冷却 15 分钟（不影响同账号其它模型）；后续成功会清除冷却
        run {
            val uid = "v5-model-cool"
            CreditMonitor.clearModelCooldown(uid, "glm-5")
            val bad = route(uid, agent = { _, _, cb -> cb(null, "agent:4011_denied") },
                v5 = { _, _, cb -> cb(null, "agent:4011_denied") })
            check(bad.err == "agent:4011_denied" && CreditMonitor.isModelCooled(uid, "glm-5") &&
                !CreditMonitor.isModelCooled(uid, "other-model") &&
                isModelDeniedError("agent:4011") && isModelDeniedError("agent:4011_denied") &&
                !isModelDeniedError("agent:access_rejected") && !isModelDeniedError(null)) {
                "自检失败：4011 最终失败应写账号×模型冷却且模型隔离"
            }
            val ok = route(uid, agent = { _, _, cb -> cb(null, "agent:empty") },
                v5 = { _, out, cb -> v5Ok(out, cb) })
            check(ok.err == null && !CreditMonitor.isModelCooled(uid, "glm-5")) {
                "自检失败：账号×模型后续成功后应清除 4011 冷却"
            }
        }

        // 3. 两端都失败：最终错误码与单次错误帧，绝不回旧直连；4011 分类为 FAIL_FAST（不冷却号不换号）
        run {
            var v5C = 0; var v3C = 0; var dC = 0
            val r = route("v5-v3-both-fail",
                direct = { _, _, _, _, cb -> dC++; cb(null, null) },
                agent = { _, _, cb -> v3C++; cb(null, "agent:4011") },
                v5 = { _, _, cb -> v5C++; cb(null, "agent:4011") })
            check(v5C == 1 && v3C == 1 && dC == 0 && r.err == "agent:4011" && errCount(r.frames) == 1 && doneCount(r.frames) == 1 &&
                LocalFakeServer.classifyUpstreamError("agent:4011") == LocalFakeServer.Companion.UpstreamAction.FAIL_FAST &&
                LocalFakeServer.classifyUpstreamError("agent:4011_denied") == LocalFakeServer.Companion.UpstreamAction.FAIL_FAST &&
                LocalFakeServer.classifyUpstreamError("agent:context_too_long") == LocalFakeServer.Companion.UpstreamAction.FAIL_FAST &&
                LocalFakeServer.classifyUpstreamError("agent:compaction_required") == LocalFakeServer.Companion.UpstreamAction.FAIL_FAST &&
                LocalFakeServer.classifyUpstreamError("agent:access_rejected") == LocalFakeServer.Companion.UpstreamAction.FAIL_FAST &&
                LocalFakeServer.classifyUpstreamError("agent:4008") == LocalFakeServer.Companion.UpstreamAction.SWITCH_ACCOUNT &&
                soloErrorCode("agent:4011") == "rate_limit" && soloErrorMessage("agent:access_rejected").contains("风控")) {
                "自检失败：V5 与 V3 同败时不得回旧直连、4011 不冷却号（err=${r.err} v3=$v3C d=$dC）"
            }
        }

        // 4. access_rejected（U001/U002 非 4011）与额度 4008 不在 V5→V3 回退名单：快速终止、不乱切通道
        for (code in listOf("agent:access_rejected", "agent:context_too_long", "agent:4026", "agent:compaction_required", "agent:4008", "agent:1005", "agent:content_security", "agent:image_remote")) {
            var v3C = 0; var dC = 0; var v5C = 0
            val r = route("v5-nofb-$code",
                direct = { _, _, _, _, cb -> dC++; cb(null, null) },
                agent = { _, _, cb -> v3C++; cb(null, null) },
                v5 = { _, _, cb -> v5C++; cb(null, code) })
            check(v5C == 1 && v3C == 0 && dC == 0 && r.err == code) {
                "自检失败：$code 不应在 V5→V3 通道间来回跳（v5=$v5C v3=$v3C err=${r.err}）"
            }
        }

        // 5. V5 已吐 choices 后失败：绝不回 V3 或 direct、不重复 DONE
        run {
            var v5C = 0; var v3C = 0; var dC = 0
            val r = route("v5-post-choices",
                direct = { _, _, _, _, cb -> dC++; cb(null, null) },
                agent = { _, _, cb -> v3C++; cb(null, null) },
                v5 = { _, out, cb -> v5C++; out(choice); cb(null, "agent:4011") })
            check(v5C == 1 && v3C == 0 && dC == 0 && r.err == "agent:4011" &&
                r.frames[0] == choice && errCount(r.frames) == 1 && doneCount(r.frames) == 1) {
                "自检失败：V5 吐 choices 后失败不得重放（v5=$v5C v3=$v3C d=$dC）"
            }
        }

        // 6. 当前轮含图片：V5 负责；V5 失败绝不丢图回 V3（V3 flatten 会排除图片）
        run {
            val imgReq = JSONObject(base.toString()).put("messages", JSONArray().put(JSONObject()
                .put("role", "user").put("content", JSONArray()
                    .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:image/png;base64,AAAA"))))))
            var v5C = 0; var v3C = 0; var dC = 0
            val ok = route("img-ok", request = imgReq,
                direct = { _, _, _, _, cb -> dC++; cb(null, null) },
                agent = { _, _, cb -> v3C++; cb(null, null) },
                v5 = { _, out, cb -> v5C++; v5Ok(out, cb) })
            val fail = route("img-fail", request = imgReq,
                direct = { _, _, _, _, cb -> dC++; cb(null, null) },
                agent = { _, _, cb -> v3C++; cb(null, null) },
                v5 = { _, _, cb -> v5C++; cb(null, "agent:4011") })
            check(ok.err == null && fail.err == "agent:4011" && v5C == 2 && v3C == 0 && dC == 0) {
                "自检失败：图片请求必须只走 V5，不得丢图回 V3/direct（v5=$v5C v3=$v3C d=$dC）"
            }
        }

        // 7. SaaS token / SG 区域：保持原 llm_utils_chat 直连，不进 V5/V3；4001 候选 function 重试保留
        run {
            val payload = android.util.Base64.encodeToString("{\"scope\":\"saas\"}".toByteArray(),
                android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
            var v5C = 0; var v3C = 0; var dC = 0
            route("saas-cn", token = "x.$payload.x",
                direct = { _, _, out, _, cb -> dC++; out(choice); cb(usage, null) },
                agent = { _, _, cb -> v3C++; cb(null, null) },
                v5 = { _, _, cb -> v5C++; cb(null, null) })
            val sg4011 = route("sg-4011", region = TraeRegion.SG,
                direct = { _, _, _, _, cb -> dC++; cb(null, "solo:4011") },
                agent = { _, _, cb -> v3C++; cb(null, null) },
                v5 = { _, _, cb -> v5C++; cb(null, null) })
            check(v5C == 0 && v3C == 0 && dC == 2 && sg4011.err == "solo:4011") { "自检失败：SaaS/SG 必须保持原直连路径" }
            var sg4001 = 0
            val sgWrongFn = route("sg-4001", region = TraeRegion.SG,
                direct = { _, _, _, _, cb -> sg4001++; cb(null, "solo:4001") },
                agent = { _, _, cb -> v3C++; cb(null, null) },
                v5 = { _, _, cb -> v5C++; cb(null, null) })
            check(sg4001 == 2 && v3C == 0 && v5C == 0 && sgWrongFn.err == "solo:4001") { "自检失败：SG 4001 function 候选切换保留" }
        }

        // 8. 取消优先：首帧前取消 0 出站；流中取消不晚发、不回 V3/direct、不补 DONE
        run {
            val c1 = CancelSignal().apply { cancel() }
            var v5C = 0; var v3C = 0
            val pre = route("cancel-pre", cancel = c1,
                agent = { _, _, cb -> v3C++; cb(null, null) },
                v5 = { _, _, cb -> v5C++; cb(null, null) })
            check(pre.err == "cancelled" && v5C == 0 && v3C == 0 && pre.frames.isEmpty()) { "自检失败：首帧前取消必须 0 出站" }

            val c2 = CancelSignal()
            val mid = route("cancel-mid", cancel = c2,
                agent = { _, _, cb -> v3C++; cb(null, null) },
                v5 = { _, out, cb ->
                    out(choice); c2.cancel()
                    out("data: {\"choices\":[{\"delta\":{\"content\":\"late\"}}]}\n\n")
                    cb(null, "cancelled")
                })
            check(mid.err == "cancelled" && v3C == 0 && doneCount(mid.frames) == 0 && mid.frames.size == 1) {
                "自检失败：流中取消不得晚发、回退或补 DONE"
            }
        }
    }

    /** P1-2 传输层有限退避：fake 覆盖可重试/不重试、共享预算、取消打断与终态帧次数；不发真实网络。 */
    private fun transportRetrySelfCheck() {
        val base = JSONObject().put("config_name", "glm-5").put("model", "glm-5")
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "hi")))
        val choice = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"}}]}\n\n"
        val done = "data: [DONE]\n\n"
        val usage = JSONObject().put("prompt_tokens", 1).put("completion_tokens", 2).put("total_tokens", 3)

        fun route(
            uid: String,
            region: TraeRegion = TraeRegion.SG,
            request: JSONObject = base,
            cancel: CancelSignal? = null,
            wait: ((Long) -> Boolean)? = null,
            direct: (String, Attempt, (String) -> Unit, () -> Unit, (JSONObject?, String?) -> Unit) -> Unit,
            agent: (Attempt, (String) -> Unit, (JSONObject?, String?) -> Unit) -> Unit =
                { _, _, result -> result(null, "agent:empty") },
            v5: (Attempt, (String) -> Unit, (JSONObject?, String?) -> Unit) -> Unit =
                { _, _, result -> result(null, "agent:empty") },
        ): Triple<List<String>, JSONObject?, String?> {
            val frames = ArrayList<String>()
            val results = ArrayList<Pair<JSONObject?, String?>>()
            chatStreamWithTransports(
                request, "personal", uid, region, frames::add, cancel, {}, {}, 1,
                direct, agent, v5 = v5, quiet = true, wait = wait,
            ) { u, e -> results.add(u to e) }
            check(results.size == 1) { "自检失败：传输退避后 onResult 必须恰好一次" }
            check(hasIdleSlot(region, uid, 1)) { "自检失败：传输退避后 AccountGate 未释放" }
            return Triple(frames, results[0].first, results[0].second)
        }

        fun errorFrames(frames: List<String>) = frames.count { it.contains("\"error\"") }
        fun doneFrames(frames: List<String>) = frames.sumOf { f -> f.split("data: [DONE]").size - 1 }

        // 502/503/504：重试到总预算 3 次（间隔 400–600 / 1200–1400ms），终态错误帧 + DONE 各恰好一次
        for (code in listOf(502, 503, 504)) {
            val delays = ArrayList<Long>()
            var calls = 0
            val r = route("retry-http-$code", wait = { delays.add(it); false },
                direct = { _, _, _, _, cb -> calls++; cb(null, "solo:http:$code") })
            check(calls == 3 && delays.size == 2 && delays[0] in 400L..600L && delays[1] in 1200L..1400L &&
                r.third == "solo:http:$code" && errorFrames(r.first) == 1 && doneFrames(r.first) == 1) {
                "自检失败：HTTP $code 应退避重试到预算 3 次（delays=$delays calls=$calls err=${r.third}）"
            }
        }
        // V5 的 503：传输退避吃满请求预算 3 次（503 可重试），耗尽后不再开 V3 也不回旧直连
        run {
            val delays = ArrayList<Long>()
            var v5Calls = 0
            var v3Calls = 0
            var directCalls = 0
            val r = route("retry-v5-http", region = TraeRegion.CN, wait = { delays.add(it); false },
                direct = { _, _, _, _, cb -> directCalls++; cb(null, "solo:4011") },
                agent = { _, _, cb -> v3Calls++; cb(null, "agent:empty") },
                v5 = { _, _, cb -> v5Calls++; cb(null, "agent:http:503") })
            check(v5Calls == 3 && v3Calls == 0 && directCalls == 0 && delays.size == 2 && r.third == "agent:http:503") {
                "自检失败：V5 503 应在请求预算 3 次内重试，不得再开 V3 或直连（v5=$v5Calls v3=$v3Calls direct=$directCalls）"
            }
        }
        // V5 首帧静默最多原地重试 1 次（V5=2 次）；随后剩余 1 次预算给 V3+Helios 回落，total<=3 且不碰 direct
        run {
            val delays = ArrayList<Long>()
            var v5Calls = 0
            var v3Calls = 0
            var directCalls = 0
            check(AGENT_FIRST_EVENT_TIMEOUT_MS in 5_000L..10_000L && AGENT_FIRST_EVENT_TIMEOUT_MS < FIRST_EVENT_TIMEOUT_MS) {
                "自检失败：agent 首帧静默阈值必须小于直连阈值且在 5–10s 区间内"
            }
            val r = route("retry-v5-silent-cap", region = TraeRegion.CN, wait = { delays.add(it); false },
                direct = { _, _, _, _, cb -> directCalls++; cb(null, "solo:4011") },
                agent = { _, _, cb -> v3Calls++; cb(null, "agent:4011") },
                v5 = { _, _, cb -> v5Calls++; cb(null, "agent:silent") })
            check(v5Calls == 2 && v3Calls == 1 && directCalls == 0 && delays.size == 1 &&
                r.third == "agent:4011" && errorFrames(r.first) == 1 && doneFrames(r.first) == 1) {
                "自检失败：V5 连续首帧静默应最多重试 1 次后单次回落 V3（v5=$v5Calls v3=$v3Calls d=$directCalls err=${r.third}）"
            }
        }
        // IO 异常可重试；非 IO 异常（参数/解析错）不重试
        run {
            val delays = ArrayList<Long>()
            var calls = 0
            val r = route("retry-io", wait = { delays.add(it); false },
                direct = { _, _, _, _, cb -> calls++; cb(null, "solo:exception:IOException") })
            check(calls == 3 && delays.size == 2 && r.third == "solo:exception:IOException") {
                "自检失败：IO 异常应退避重试到预算 3 次"
            }
            var badCalls = 0
            val badDelays = ArrayList<Long>()
            val bad = route("retry-param", wait = { badDelays.add(it); false },
                direct = { _, _, _, _, cb -> badCalls++; cb(null, "solo:exception:JSONException") })
            check(badCalls == 1 && badDelays.isEmpty() && bad.third == "solo:exception:JSONException") {
                "自检失败：参数/解析异常不得重试"
            }
        }
        // 业务码 / 4xx / 500 / 429 不重试
        for (code in listOf("solo:1005", "solo:4008", "solo:http:400", "solo:http:401", "solo:http:429", "solo:http:500")) {
            val delays = ArrayList<Long>()
            var calls = 0
            val r = route("retry-no-$code", wait = { delays.add(it); false },
                direct = { _, _, _, _, cb -> calls++; cb(null, code) })
            check(calls == 1 && delays.isEmpty() && r.third == code) {
                "自检失败：$code 不得进入传输退避"
            }
        }
        // 4001/4023 仍只走 function 候选切换（不等待、不吃退避）
        run {
            var calls = 0
            val delays = ArrayList<Long>()
            val r = route("retry-candidate", wait = { delays.add(it); false },
                direct = { _, _, _, _, cb -> calls++; cb(null, "solo:4001") })
            check(calls == 2 && delays.isEmpty() && r.third == "solo:4001") {
                "自检失败：4001 仍只走原 function 候选切换且不等待"
            }
        }
        // 首事件前静默可重试；首事件后（含排队事件）与 choices 后绝不重放
        run {
            val delays = ArrayList<Long>()
            var calls = 0
            val r = route("retry-silent", wait = { delays.add(it); false },
                direct = { _, _, out, _, cb ->
                    calls++
                    if (calls == 1) cb(null, "solo:silent")
                    else { out(choice); out(done); cb(usage, null) }
                })
            check(calls == 2 && delays.size == 1 && delays[0] in 400L..600L && r.third == null &&
                r.second?.getInt("total_tokens") == 3 && doneFrames(r.first) == 1 && errorFrames(r.first) == 0) {
                "自检失败：首事件前静默应重试一次并只保留成功流的 usage/DONE"
            }
            var afterCalls = 0
            val afterDelays = ArrayList<Long>()
            val after = route("retry-first-event", wait = { afterDelays.add(it); false },
                direct = { _, attempt, _, _, cb -> afterCalls++; attempt.onFirstEvent(); cb(null, "solo:silent") })
            check(afterCalls == 1 && afterDelays.isEmpty() && after.third == "solo:silent") {
                "自检失败：已收到首事件（含排队）后不得重试"
            }
            var interruptedCalls = 0
            val interruptedDelays = ArrayList<Long>()
            val interrupted = route("retry-pre-interrupted", wait = { interruptedDelays.add(it); false },
                direct = { _, _, _, _, cb -> interruptedCalls++; cb(null, "interrupted") })
            check(interruptedCalls == 3 && interruptedDelays.size == 2 && interrupted.third == "interrupted") {
                "自检失败：首事件前 interrupted 应退避重试"
            }
            var postInterruptedCalls = 0
            val postDelays = ArrayList<Long>()
            val post = route("retry-post-interrupted", wait = { postDelays.add(it); false },
                direct = { _, attempt, _, _, cb ->
                    postInterruptedCalls++; attempt.onFirstEvent(); cb(null, "interrupted")
                })
            check(postInterruptedCalls == 1 && postDelays.isEmpty() && post.third == "interrupted") {
                "自检失败：首事件后 interrupted 不得重试"
            }
            var choicesCalls = 0
            val choicesDelays = ArrayList<Long>()
            val choices = route("retry-choices", wait = { choicesDelays.add(it); false },
                direct = { _, _, out, _, cb -> choicesCalls++; out(choice); cb(null, "solo:silent") })
            check(choicesCalls == 1 && choicesDelays.isEmpty() && choices.third == "solo:silent" &&
                choices.first.size == 2 && choices.first[0] == choice &&
                errorFrames(choices.first) == 1 && doneFrames(choices.first) == 1) {
                "自检失败：已输出 choices 后绝不重放，只补一次错误帧收尾"
            }
        }
        // V5 4011 后单次回落 V3+Helios，V3 silent 重试与 V5 共享同一请求级预算（1+2=3），绝不回旧直连
        run {
            val delays = ArrayList<Long>()
            var directCalls = 0
            var v5Calls = 0
            var agentCalls = 0
            val r = route("retry-4011-budget", region = TraeRegion.CN, wait = { delays.add(it); false },
                direct = { _, _, _, _, cb -> directCalls++; cb(null, "solo:4011") },
                agent = { _, _, cb -> agentCalls++; cb(null, "agent:silent") },
                v5 = { _, _, cb -> v5Calls++; cb(null, "agent:4011") })
            check(v5Calls == 1 && agentCalls == 2 && directCalls == 0 && delays.size == 1 &&
                delays[0] in 400L..600L && r.third == "agent:silent") {
                "自检失败：V5 4011 回落 V3 且重试共享请求级预算（v5=$v5Calls v3=$agentCalls d=$directCalls err=${r.third}）"
            }
        }
        check(
            soloHttpBodyCode("""{"code":4011,"message":"access_rejected [U002]"}""") == 4011 &&
                soloHttpBodyCode("""{"code":1001}""") == 1001 &&
                soloHttpBodyCode("""<html>403 Forbidden</html>""") == -1 &&
                soloHttpBodyCode("""{"message":"no code"}""") == -1
        ) { "自检失败：非 2xx bodyCode 提取边界不符" }

        // session_id 每请求一次，跨候选/回落/重试保持；客户端显式 session_id 优先
        run {
            val seen = ArrayList<String>()
            var v5Calls = 0
            var v3Calls = 0
            val r = route("retry-session-cn", region = TraeRegion.CN, wait = { false },
                direct = { _, _, _, _, cb -> cb(null, "solo:4011") },
                v5 = { attempt, _, cb -> seen.add(attempt.sessionId); v5Calls++; cb(null, "agent:4011") },
                agent = { attempt, out, cb ->
                    seen.add(attempt.sessionId); v3Calls++
                    out(choice); out(done); cb(usage, null)
                })
            check(r.third == null && v5Calls == 1 && v3Calls == 1 && seen.size == 2 &&
                seen.all { it == seen[0] } && seen[0].isNotBlank()) {
                "自检失败：session_id 必须跨 V5/V3 回落保持同一值"
            }
            var clientSession = ""
            route("retry-session-explicit",
                request = JSONObject(base.toString()).put("session_id", "client-session-1"),
                direct = { _, attempt, _, _, cb -> clientSession = attempt.sessionId; cb(null, "solo:http:400") })
            check(clientSession == "client-session-1") { "自检失败：客户端显式 session_id 必须保留" }
        }
        // 预算耗尽后的换号入口：0 上游调用，补 errorFrame + onResult(lastError)
        run {
            val cancel = CancelSignal()
            var calls = 0
            val first = route("retry-failover", cancel = cancel, wait = { false },
                direct = { _, _, _, _, cb -> calls++; cb(null, "solo:http:503") })
            val second = route("retry-failover", cancel = cancel,
                direct = { _, _, _, _, cb -> calls++; cb(null, null) })
            check(first.third == "solo:http:503" && calls == 3 && second.third == "solo:http:503" &&
                errorFrames(second.first) == 1 && doneFrames(second.first) == 1) {
                "自检失败：预算耗尽后的换号入口必须 0 上游调用并补最后一次错误"
            }
        }
        // 取消打断退避：真实 CancelSignal 等待被 cancel 唤醒，释放 AccountGate，不补错误帧
        run {
            val cancel = CancelSignal()
            var calls = 0
            val started = System.nanoTime()
            val canceller = thread(name = "retry-cancel-selfcheck") { Thread.sleep(40); cancel.cancel() }
            val r = route("retry-cancel", cancel = cancel,
                direct = { _, _, _, _, cb -> calls++; cb(null, "solo:http:503") })
            canceller.join()
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            check(r.third == "cancelled" && calls == 1 && r.first.isEmpty() && elapsed < 400L) {
                "自检失败：取消必须打断退避等待并释放名额（calls=$calls elapsed=${elapsed}ms）"
            }
            val cancel2 = CancelSignal()
            var calls2 = 0
            val r2 = route("retry-cancel-fake", cancel = cancel2, wait = { true },
                direct = { _, _, _, _, cb -> calls2++; cb(null, "solo:http:503") })
            check(r2.third == "cancelled" && calls2 == 1 && r2.first.isEmpty()) {
                "自检失败：退避等待被取消后不得继续下一次尝试"
            }
        }
        // 429 不进入传输退避（全冷却 429 由 LocalFakeServer 前置返回，上游 0 调用）
        run {
            val delays = ArrayList<Long>()
            var calls = 0
            val r = route("retry-429-check", wait = { delays.add(it); false },
                direct = { _, _, _, _, cb -> calls++; cb(null, "solo:http:429") })
            check(calls == 1 && delays.isEmpty() && r.third == "solo:http:429" &&
                LocalFakeServer.shouldRejectAllCooling(2, 0) &&
                !LocalFakeServer.shouldRejectAllCooling(2, 1)) {
                "自检失败：429 不得传输重试；全冷却前置应返回 429 且上游 0 调用"
            }
        }
        // 首事件看门狗：超时只触发一次，首事件/disarm 后立即解除；silent 映射优先级
        run {
            val hits = java.util.concurrent.atomic.AtomicInteger(0)
            val fired = CountDownLatch(1)
            val wd = FirstEventWatchdog(30L) { hits.incrementAndGet(); fired.countDown() }
            check(fired.await(1, TimeUnit.SECONDS) && wd.timedOut && hits.get() == 1) {
                "自检失败：首事件看门狗超时必须触发一次"
            }
            val disarmed = FirstEventWatchdog(30L) { hits.incrementAndGet() }
            disarmed.disarm()
            val first = FirstEventWatchdog(30L) { hits.incrementAndGet() }
            first.firstEvent()
            Thread.sleep(60)
            check(!disarmed.timedOut && !first.timedOut && hits.get() == 1) {
                "自检失败：首事件/disarm 后看门狗不得再触发"
            }
            check(mapSilentError("interrupted", true, false, false, "solo:silent") == "solo:silent" &&
                mapSilentError("interrupted", true, true, false, "solo:silent") == "interrupted" &&
                mapSilentError("interrupted", true, false, true, "solo:silent") == "cancelled" &&
                mapSilentError(null, true, false, false, "solo:silent") == null &&
                mapSilentError("solo:http:503", false, false, false, "solo:silent") == "solo:http:503") {
                "自检失败：首事件静默映射必须区分取消/首事件后/成功"
            }
            // 空闲看门狗：kick 重置计时，disarm 后不再触发
            val idleHits = java.util.concurrent.atomic.AtomicInteger(0)
            val idleFired = CountDownLatch(1)
            val idle = IdleWatchdog(250L) { idleHits.incrementAndGet(); idleFired.countDown() }
            Thread.sleep(60); idle.kick(); Thread.sleep(80)
            check(!idle.timedOut && idleHits.get() == 0) { "自检失败：空闲看门狗 kick 后不得提前触发" }
            check(idleFired.await(1, TimeUnit.SECONDS) && idle.timedOut && idleHits.get() == 1) {
                "自检失败：空闲看门狗超时必须触发一次"
            }
            val idleDisarmed = IdleWatchdog(40L) { idleHits.incrementAndGet() }
            idleDisarmed.disarm()
            Thread.sleep(80)
            check(!idleDisarmed.timedOut && idleHits.get() == 1) { "自检失败：空闲看门狗 disarm 后不得触发" }
        }
        // 退避档位：400ms / 1200ms + 0–200ms jitter；session_id 每请求只取一次
        run {
            val b = RequestBudget()
            check(b.remaining == 3 && b.tryConsume() && b.remaining == 2) { "自检失败：传输预算初始应为 3 次" }
            check(b.nextRetryDelayMs(0L) == 400L && b.nextRetryDelayMs(0L) == 1200L &&
                b.nextRetryDelayMs(999L) == 1400L) { "自检失败：退避档位必须 400/1200ms + 0–200ms jitter" }
            val b2 = RequestBudget()
            check(b2.sessionId("a") == "a" && b2.sessionId("b") == "a") {
                "自检失败：session_id 每请求只生成/采纳一次"
            }
        }
    }

    /** 本次直连请求要尝试的 function 顺序（最多 2 个，只在 4001/4023 时换下一个）。 */
    internal fun soloFunctionCandidates(region: TraeRegion, modelFn: String?): List<String> {
        val default = region.chatFunction
        return if (region == TraeRegion.SG) {
            // 国际服参考项目实测聊天默认 solo_work_lite；模型表若记录其它归属（排除不可聊天的
            // solo_agent）则作为第二个候选，兼容部分只有 solo_work_remote 可用的模型。
            val alt = modelFn?.takeIf { it.isNotBlank() && it != AGENT_FUNCTION && it != default } ?: FUNCTION
            listOf(default, alt).distinct()
        } else {
            val first = modelFn?.takeIf { it.isNotBlank() } ?: default
            val alt = if (first == default) AGENT_FUNCTION else default
            listOf(first, alt).distinct()
        }
    }

    /** 非 2xx 响应体顶层业务码：JSON 取 code（缺失/非 JSON 统一 -1），供识别「HTTP 403 外壳包 4011」。 */
    internal fun soloHttpBodyCode(errorBody: String): Int =
        runCatching { JSONObject(errorBody).optInt("code", -1) }.getOrDefault(-1)

    /** 直连流内 4001/4023 = function 与模型不匹配，可换候选 function；1005 是套餐门禁，重试无用。 */
    internal fun isWrongFunctionError(err: String?): Boolean =
        err == "solo:4001" || err == "solo:4023"

    internal fun soloErrorCode(err: String?): String = when (err) {
        "solo:1005", "agent:1005" -> "model_plan_required"
        "solo:4011", "solo:3004", "solo:4017", "agent:4011" -> "rate_limit"
        "agent:4011_denied" -> "access_denied"
        "agent:context_too_long", "agent:4026", "agent:compaction_required" -> "context_length_exceeded"
        "solo:4008", "agent:4008" -> "quota_exceeded"
        "agent:access_rejected", "agent:4001", "agent:image_remote", "agent:image_invalid",
        "agent:image_too_large", "agent:image_too_many" -> "invalid_request"
        "agent:content_security" -> "content_filter"
        else -> "upstream_error"
    }

    /** 账号×模型粒度的 4011 拒访（含 U002 access_rejected 归类的 4011_denied）。 */
    internal fun isModelDeniedError(err: String?): Boolean =
        err == "agent:4011" || err == "agent:4011_denied"

    internal fun soloErrorMessage(err: String?): String = when (err) {
        null -> "上游请求失败，请稍后重试"
        "solo:1005" -> "当前账号套餐不支持该模型（需会员）"
        "solo:4011" -> "直连通道被限流（4011），请稍后重试"
        "solo:3004" -> "直连通道排队限流（3004），请稍后重试"
        "solo:4017" -> "账号被临时风控限制（4017），请稍后重试"
        "solo:4008" -> "当前账号 SOLO 额度已用完（4008）"
        "solo:4001", "solo:4023" -> "模型与当前直连通道不匹配（${err.removePrefix("solo:")}）"
        "solo:silent" -> "直连通道首事件超时（静默），请稍后重试"
        "agent:4011" -> "Agent 通道请求被限流（4011），同号重试后仍被拒，请稍后重试"
        "agent:4011_denied" -> "上游拒绝当前账号访问该通道（4011/U002），未触发冷却或换号，请稍后重试或切换账号"
        "agent:context_too_long", "agent:4026", "agent:compaction_required" -> "对话过长，已超过上游上下文限制，请新开会话或缩短内容后重试"
        "agent:access_rejected" -> "上游风控拒绝当前请求（access_rejected），未触发换号或冷却，请稍后或调整输入后重试"
        "agent:4008", "agent:1008" -> "当前账号额度已用完（4008），请补充额度或开启自动换号"
        "agent:1005" -> "当前账号套餐不支持该模型（1005，需会员）"
        "agent:content_security" -> "输入内容触发上游安全审核，请修改后重试"
        "agent:image_remote" -> "当前通道不支持 http(s) 远程图片链接，请改为上传图片（base64）后重试"
        "agent:image_invalid" -> "图片格式不支持（支持 png/jpg/jpeg/webp/gif 的 base64 图片）"
        "agent:image_too_large" -> "单张图片超过 8MB 上限，请压缩后重试"
        "agent:image_too_many" -> "单次请求图片数量超过 4 张上限，请减少图片后重试"
        "agent:image_upload" -> "图片上传到上游失败，请稍后重试"
        "agent:silent" -> "Agent 通道首事件超时（静默），请稍后重试"
        "agent:stalled" -> "Agent 通道长时间未返回有效内容，请稍后重试"
        "agent:empty" -> "Agent 通道未返回有效内容"
        "agent:unfinished" -> "Agent 通道任务未完成且未返回有效内容"
        "agent:ineligible" -> "当前请求不适用该 Agent 通道"
        "local_queue_timeout" -> "本地排队等待超时，当前账号请求较多，请稍后重试"
        "interrupted" -> "上游流式响应中断"
        else -> when {
            err.startsWith("solo:http:") -> "直连上游返回 HTTP ${err.substringAfterLast(':')}"
            err.startsWith("solo:exception:") -> "直连请求异常（${err.substringAfterLast(':')}）"
            err.startsWith("agent:http:") -> "Agent 通道上游返回 HTTP ${err.substringAfterLast(':')}"
            err.startsWith("agent:exception:") -> "Agent 通道请求异常（${err.substringAfterLast(':')}）"
            err.startsWith("agent:") -> "Agent 通道请求失败（${err.removePrefix("agent:")}）"
            else -> "上游请求失败：$err"
        }
    }

    /** 只摘取白名单诊断头，去换行/制表符并截断 160 字符，避免把凭证或响应正文带进日志。 */
    internal fun diagHeaders(headers: Headers): String {
        val sb = StringBuilder()
        for (name in listOf("x-tt-logid", "x-tt-trace-id", "x-dsa-origin-status")) {
            val raw = headers[name].orEmpty()
            val v = raw.map { if (it == '\r' || it == '\n' || it == '\t') ' ' else it }.joinToString("").trim()
            if (v.isEmpty()) continue
            if (sb.isNotEmpty()) sb.append(';')
            sb.append(name).append('=').append(v)
        }
        return if (sb.length <= 160) sb.toString() else sb.substring(0, 160)
    }

    /** 失败/重试共用白名单字段；err 只由本地产出，响应正文、prompt 与凭证不进入日志。 */
    internal fun failureLogFields(
        region: TraeRegion,
        uid: String,
        model: String,
        attempt: Int,
        err: String,
        choicesEmitted: Boolean,
        firstByteMs: Long?,
        totalMs: Long,
        diag: String = "",
    ): String {
        val channel = when {
            err.startsWith("solo:http:") -> "HTTP"
            err.startsWith("solo:exception:") -> "EXCEPTION"
            err.startsWith("solo:") -> "SSE"
            err.startsWith("agent:http:") -> "AGENT_HTTP"
            err.startsWith("agent:exception:") -> "AGENT_EXCEPTION"
            err.startsWith("agent:") -> "AGENT"
            else -> "LOCAL"
        }
        val code = when (channel) {
            "HTTP" -> err.removePrefix("solo:http:")
            "SSE" -> err.removePrefix("solo:")
            "EXCEPTION" -> err.removePrefix("solo:exception:")
            "AGENT_HTTP" -> err.removePrefix("agent:http:")
            "AGENT_EXCEPTION" -> err.removePrefix("agent:exception:")
            "AGENT" -> err.removePrefix("agent:")
            else -> err
        }
        val cooldown = LocalFakeServer.classifyUpstreamError(err).name
        return "region=${region.name} uid=$uid model=$model attempt=$attempt channel=$channel " +
            "code=$code choices=$choicesEmitted cooldownDecision=$cooldown " +
            "firstByteMs=${firstByteMs ?: -1L} totalMs=$totalMs" +
            if (diag.isNotEmpty()) " diag=$diag" else ""
    }

    /**
     * 直连（CN/SG 统一 `llm_utils_chat`）：单 POST + SSE。
     *
     * ⚠️ **失败时一个字节都不写给客户端**（HTTP 错误与流内 `event:error` 都只回调 [onResult]）：
     * 由 [chatStream] 决定换候选 function 或统一输出中文错误帧，避免把失败通道的帧混进最终响应。
     */
    private fun soloChat(
        prepared: JSONObject,
        traeToken: String,
        uid: String,
        region: TraeRegion,
        fn: String,
        out: (String) -> Unit,
        onQueue: (Int) -> Unit,
        onQueueEnd: () -> Unit,
        cancel: CancelSignal? = null,
        attempt: Attempt,
        onResult: (JSONObject?, String?) -> Unit,
    ) {
        // 复制一份再补 session_id/function：不污染调用方的 prepared（候选 function 重试还要用它）。
        // session_id 官方客户端每次都带；缺了"新用户促销"类模型（如 minimax-m4）恒回 2001。
        // P1-2：session_id 由 RequestBudget 每请求生成一次，跨直连/agent-v3/重试/候选/换号保持。
        val body = JSONObject(prepared.toString())
        body.put("session_id", attempt.sessionId)
        body.put("function", fn)
        val req = Request.Builder()
            .url(region.agentHost + EP_CHAT)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .solo(traeToken, stream = true, uid = uid, region = region)
            .build()
        val call = client.newCall(req)
        cancel?.register(call)
        var reported = false
        fun report(u: JSONObject?, e: String?) {
            if (!reported) { reported = true; onResult(u, e) }
        }
        val watchdog = FirstEventWatchdog(FIRST_EVENT_TIMEOUT_MS) { runCatching { call.cancel() } }
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    attempt.diag = diagHeaders(resp.headers)
                    // 上游风控会把 4011 装进 HTTP 403 的 JSON body：只把内层 code=4011 归一为已有 solo:4011 回落，
                    // 其它 HTTP 错误保持 solo:http:<status>。日志只记数值 code，不落响应原文（白名单约束不变）。
                    val bodyCode = soloHttpBodyCode(runCatching { resp.peekBody(2048L).string() }.getOrDefault(""))
                    android.util.Log.w(TAG, "直连非 2xx http=${resp.code} bodyCode=$bodyCode model=${prepared.optString("config_name")}")
                    onQueueEnd()
                    report(null, if (bodyCode == 4011) "solo:4011" else "solo:http:${resp.code}")
                    return
                }
                val br = BufferedReader(InputStreamReader(resp.body!!.byteStream(), Charsets.UTF_8))
                streamSse(br, out, { u, e ->
                    report(u, mapSilentError(
                        e, watchdog.timedOut, attempt.firstEvent,
                        cancel?.isCancelled == true, "solo:silent",
                    ))
                }, onQueue, onQueueEnd, onFirstEvent = {
                    watchdog.firstEvent()
                    attempt.onFirstEvent()
                })
            }
        } catch (e: java.io.IOException) {
            onQueueEnd()
            report(null, mapSilentError(
                "solo:exception:${e.javaClass.simpleName}", watchdog.timedOut, attempt.firstEvent,
                cancel?.isCancelled == true, "solo:silent",
            ))
        } finally {
            watchdog.disarm()
            cancel?.unregister(call)
        }
    }

    // ------------------------------------------------------------------
    // Trae SSE → OpenAI SSE 流式转换（复刻 solosse.go::streamOpts）
    // ------------------------------------------------------------------

    internal fun streamSse(
        br: BufferedReader,
        out: (String) -> Unit,
        onResult: (JSONObject?, String?) -> Unit,
        onQueue: (Int) -> Unit = {},
        onQueueEnd: () -> Unit = {},
        onFirstEvent: (() -> Unit)? = null,
    ) {
        var queueEnded = false
        fun endQueue() {
            if (!queueEnded) { queueEnded = true; onQueueEnd() }
        }
        val id = "chatcmpl-${System.currentTimeMillis()}"
        var pendingUsage: JSONObject? = null
        var lastUsage: JSONObject? = null
        var sawDone = false
        var settled = false
        var wrote = false
        var firstEventSeen = false
        /** 本次流里出现过 tool_calls → done 的 finish_reason 要归一为 "tool_calls"（见下）。 */
        var sawToolCall = false
        val ev = SseState()

        fun settle(usage: JSONObject?, err: String?) {
            if (!settled) { settled = true; onResult(usage, err) }
        }

        fun writeChunk(delta: JSONObject, finish: String?) {
            val choice = JSONObject().put("index", 0)
            if (finish != null) choice.put("finish_reason", finish)
            val chunk = JSONObject()
                .put("id", id)
                .put("object", "chat.completion.chunk")
                .put("created", System.currentTimeMillis() / 1000)
                .put("model", "")
                .put("choices", JSONArray().put(choice))
            choice.put("delta", delta)
            // 缓存字段归一：客户端按 OpenAI 命名读 cached_tokens，上游用的是自家命名，
            // 不转换的话客户端「缓存命中」恒为 0%（见 normalizeUsage）。
            // 先取到局部变量再判空：pendingUsage 在闭包里被改，直接判空过不了 smart cast。
            val pu = pendingUsage
            if (pu != null) { chunk.put("usage", normalizeUsage(pu)); pendingUsage = null }
            wrote = true
            out("data: ${chunk.toString()}\n\n")
        }
        fun writeDONE() = out("data: [DONE]\n\n")

        while (true) {
            val line = br.readLine() ?: break
            val v = ev.scan(line) ?: continue
            if (!firstEventSeen) { firstEventSeen = true; onFirstEvent?.invoke() }
            when (v.event) {
                "output" -> {
                    // 上游开始吐正文（含思考/工具帧）就说明已经离开排队阶段，立刻收起排队态。
                    endQueue()
                    val delta = JSONObject()
                    if (v.response.isNotEmpty()) delta.put("content", v.response)
                    if (v.reasoning.isNotEmpty()) delta.put("reasoning_content", v.reasoning)
                    if (v.toolCallsRaw != null) {
                        val tc = stripSoloTools(v.toolCallsRaw!!)
                        if (tc != null) { delta.put("tool_calls", tc); sawToolCall = true }
                    }
                    if (delta.length() > 0) writeChunk(delta, null)
                }
                "token_usage" -> { pendingUsage = v.usage; lastUsage = v.usage }
                // 排队（2026-12-16 实测 Kuka-T）：上游先发 queue_begin，再每 3 秒发一次带 position 的
                // request_wait_in_queue（名次会变），之后只有 progress_notice 心跳、**正文一个字节都不发**。
                // 不提示的话用户看到的就是"一直不返回"。position = 你的名次，前面还排着 position-1 个。
                // 每次名次变化都回调 [onQueue]（App 侧负责 20 秒节拍、多请求合并、App 外底部弹窗），
                // 不写进回复正文。
                "request_wait_in_queue" -> if (v.queuePosition > 0L) {
                    val ahead = (v.queuePosition - 1).coerceAtLeast(0L)
                    onQueue(ahead.toInt())
                }
                "done" -> {
                    endQueue()
                    // 上游在带工具调用时也发 finish_reason:"stop"（实测），但 OpenAI 规范要求
                    // 这里是 "tool_calls" —— 客户端（Claude Code/Cursor）靠它决定「该执行工具了」，
                    // 收到 "stop" 会直接结束对话、工具永不执行。有 tool_calls 就归一为 "tool_calls"。
                    val fin = if (sawToolCall) "tool_calls" else v.finishReason
                    writeChunk(JSONObject(), fin); writeDONE(); sawDone = true; settle(lastUsage, null)
                }
                // 不写错误帧（4011/额度/参数错都只回调）：由 chatStream 决定换候选 function 或统一补中文错误帧。
                // **必须立刻收工**：上游在 error 之后还会补一个 `event:done`（实测），照读会把
                // 那个 done 帧也写给客户端 —— 既让上层误判"已经吐过正文"而放弃当前处理，
                // 又把失败通道的帧混进最终响应（表现为 HTTP 200 + 空内容）。
                "error" -> { endQueue(); sawDone = true; settle(null, "solo:${v.errorCode}"); return }
            }
        }
        // 上游中断幂等兜底：只有已经吐过正文才补 [DONE]（否则由 chatStream 统一补错误帧）。
        endQueue()
        if (!sawDone) { if (wrote) writeDONE(); settle(null, "interrupted") }
    }

    /**
     * 把上游 token_usage 的缓存字段归一成 OpenAI 规范形状。
     *
     * 为什么要做：Trae 的 usage 用自家/Anthropic 命名（`cache_read_input_tokens`），
     * 而客户端算「缓存命中」读的是 `usage.prompt_tokens_details.cached_tokens`
     * （DeepSeek 系客户端还会读 `prompt_cache_hit_tokens`）。字段名对不上，
     * 命中率就恒显示 0%。
     *
     * 纪律：**只搬运上游已有的数值**。上游没报缓存就原样返回，不伪造 0；
     * `prompt_tokens` / `completion_tokens` / `total_tokens` 一律不动（计费口径不变）。
     * 幂等：已经归一过的 usage 再调一次得到相同结果。
     */
    fun normalizeUsage(raw: JSONObject): JSONObject {
        val cached = pickCached(raw) ?: return raw
        val out = JSONObject(raw.toString())
        // 若上游 prompt_tokens 不含缓存（Anthropic 口径），cached 可能大于 prompt_tokens；
        // 客户端按 cached / prompt_tokens 算命中率，超过 100% 明显失真，因此以 prompt_tokens 封顶。
        val prompt = out.optInt("prompt_tokens", -1)
        val safe = if (prompt >= 0) cached.coerceIn(0, prompt) else cached.coerceAtLeast(0)
        val details = out.optJSONObject("prompt_tokens_details") ?: JSONObject()
        details.put("cached_tokens", safe)
        out.put("prompt_tokens_details", details)
        // 两套字段名同时给：OpenAI 系读嵌套，DeepSeek 系读 prompt_cache_hit_tokens。
        if (!out.has("prompt_cache_hit_tokens")) out.put("prompt_cache_hit_tokens", safe)
        if (!out.has("cache_read_input_tokens")) out.put("cache_read_input_tokens", safe)
        return out
    }

    /** 按「已知上游命名 → 标准命名」的顺序取缓存命中数；全都取不到返回 null。null 字段不算有值。 */
    private fun pickCached(u: JSONObject): Int? {
        u.optJSONObject("prompt_tokens_details")?.let { d ->
            if (!d.isNull("cached_tokens")) return d.optInt("cached_tokens", 0)
            if (!d.isNull("cache_read_input_tokens")) return d.optInt("cache_read_input_tokens", 0)
        }
        u.optJSONObject("input_tokens_details")?.let { d ->
            if (!d.isNull("cached_tokens")) return d.optInt("cached_tokens", 0)
        }
        for (k in CACHED_KEYS) {
            if (u.has(k) && !u.isNull(k)) return u.optInt(k, 0)
        }
        return null
    }

    private val CACHED_KEYS = arrayOf(
        "cached_tokens", "cache_read_input_tokens", "cache_read_tokens",
        "prompt_cache_hit_tokens", "input_cache_read_tokens",
    )

    private fun stripSoloTools(raw: Any): JSONArray? {
        val arr = when (raw) {
            is JSONArray -> raw
            is JSONObject -> JSONArray().put(raw)
            else -> return null
        }
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val call = arr.optJSONObject(i) ?: continue
            if (!call.isNull("function_call")) {
                call.put("function", call.get("function_call"))
                call.remove("function_call")
            }
            val fn = call.optJSONObject("function")
            if (fn != null) { fn.remove("namespace"); fn.remove("partial_arguments") }
            // 上游按 OpenAI 那样**分片**下发 tool_calls：首帧带 id/type/name，
            // 后续帧只带 index + arguments 片段（实测）。后续帧里上游会给空的 id/type/name，
            // 空字符串不是合法 OpenAI 分片内容（客户端可能当成"另一个工具"或覆盖首帧），去掉。
            if (call.optString("id", "").isEmpty()) call.remove("id")
            if (call.optString("type", "").isEmpty()) call.remove("type")
            if (fn != null && fn.optString("name", "").isEmpty()) fn.remove("name")
            out.put(call)
        }
        return out
    }

    // ------------------------------------------------------------------
    // SSE 行状态机（复刻 solosse.go::sseState + scanLine + ParseSOLOLine）
    // ------------------------------------------------------------------

    private class SseResult {
        var event = ""
        var response = ""
        var reasoning = ""
        var toolCallsRaw: Any? = null
        var usage: JSONObject? = null
        var finishReason = ""
        var errorCode = 0L
        var errorMessage = ""
        var queuePosition = 0L
    }

    private class SseState {
        var event = ""
        var data = StringBuilder()

        fun reset() { event = ""; data.setLength(0) }

        /** 逐行喂入；仅当一行事件闭合（空行）时返回结果，否则 null。 */
        fun scan(line: String): SseResult? {
            when {
                line.isEmpty() -> {
                    if (event.isEmpty()) { reset(); return null }
                    val r = parse(event, data.toString())
                    reset()
                    return r
                }
                line.startsWith("event:") -> event = line.removePrefix("event:").trim()
                line.startsWith("data:") -> data.append(line.removePrefix("data:"))
                line.startsWith(":") -> {} // 注释行
            }
            return null
        }

        private fun parse(eventName: String, dataLine: String): SseResult {
            val r = SseResult()
            r.event = eventName.trim()
            if (dataLine.isEmpty()) return r
            val raw = try { JSONObject(dataLine) } catch (_: Exception) { return r }
            when (r.event) {
                "output" -> {
                    r.response = raw.optString("response", "")
                    // 必须是「真字符串」才取：optString 会把 JSON null 变成字面量 "null"
                    // 发给客户端（实测踩过，每帧都挂着 "reasoning_content":"null"）。
                    // reference solosse.go:82 用的是 raw["reasoning_content"].(string) 类型断言，
                    // 非字符串一律落空 → 这里等价地判 isString。
                    r.reasoning = (raw.opt("reasoning_content") as? String).orEmpty()
                    if (raw.has("tool_calls") && !raw.isNull("tool_calls")) r.toolCallsRaw = raw.get("tool_calls")
                }
                "token_usage" -> r.usage = raw
                "request_wait_in_queue" -> r.queuePosition = raw.optLong("position", 0L)
                "done" -> r.finishReason = raw.optString("finish_reason", "")
                "error" -> {
                    r.errorCode = raw.optLong("code", 0)
                    r.errorMessage = raw.optString("message", "")
                }
            }
            return r
        }
    }

    /**
     * OpenAI 规范的流内错误帧：`data: {"error":{…}}` + `[DONE]`。
     *
     * ⚠️ **不能改回 `event: error` + 字符串 data**：客户端按 SSE 的 `data:` 行做 JSON 解析，
     * 解析失败就静默丢掉那一帧 —— 用户看到的是 HTTP 200 + 空气泡，既不报错也不会重试。
     * 自带 `[DONE]`，调用方不要再补。
     */
    internal fun errorFrame(msg: String, code: String = "upstream_error"): String =
        "data: " + JSONObject()
            .put("error", JSONObject().put("message", msg).put("type", "api_error").put("code", code))
            .toString() + "\n\ndata: [DONE]\n\n"
}
