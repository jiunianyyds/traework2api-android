package com.example.traework2api

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * session 式聊天上游（remote/v1 三段式）—— 国际服（SG）与国内服（CN）共用。
 *
 * CN 于 2026-12-10 迁入 —— 当时**误判**旧 `llm_utils_chat` 被服务端废弃（真因是聊天头漏了
 * `X-Device-Id`，上游恒回 4011）。2026-12-11 起 CN 优先走旧直连（见 [TraeUpstream.chatStream]），
 * 本通道降级为**兜底**：旧直连在吐正文之前失败时回落到这里。
 * 区域差异收敛在 [Cfg]（host / region 头 / agent_type / 历史拍平），其余流程共用。
 *
 * 协议来源：**浏览器 Network 实证抓包**（work.trae.ai 发消息时的真实请求），
 * 不是第三方逆向文档（那份文档此处已过时：它写 `query` 是对象、`agent_type=solo_agent_remote`，
 * 实测都会 500）。三段式流程：
 *
 *   ① POST /api/remote/v1/chat_sessions
 *        {mode, environment_id:"default", auto_create_project:false, env:"remote", origin:"web",
 *         initial_message:{
 *           chat_session_id:"", content:[],                      // content 留空数组
 *           query: "[{\"type\":\"text\",\"data\":{\"content\":\"<用户话>\"}}]",  // **JSON 字符串**
 *           model_name:"", agent_id:"solo_work_remote",
 *           agent_type:"solo_work_remote", model_selection_strategy:"auto",
 *           common_params: "{...}"                               // **JSON 字符串**
 *         }}
 *      → 返回 {chat_session_id, message_id}
 *   ② POST /api/remote/v1/chat_sessions/{id}/commit   {"title":"<用户话>"}
 *      ⚠️ **这一步不能省**：少了它事件流只会回一个 status_changed，模型根本不生成。
 *   ③ GET  /api/remote/v1/chat_sessions/{id}/events?reply_to_message_id={mid}   （SSE）
 *
 * SSE 事件（实测共 11 种）：status_changed / platform_timing / metadata / model_config /
 * session_title_message / session_icon_message / timing_events / **plan_item** / token_usage / done。
 * 其中只有 `plan_item` 承载正文：
 *   {"id","task_id","thought":"<正文>","reasoning_content":"...","timing":{...},"tool_call_info":{...}}
 *
 * ⚠️⚠️ `thought` 是**累积快照**（每帧给"到目前为止的全文"），**不是增量**。
 * 实测证据：请求"从1数到10"，相邻两帧分别是 `"1"` 与 `"1,2,3,4,"` ——
 * 后者**包含**前者。所以必须自己 diff 出新增部分再下发，否则客户端拼出来是 `11,2,3,4,`。
 * （对应实现见 [streamEvents] 里的 lastThought/lastReasoning。）
 * 注意同一 `id` 会跨多帧反复出现，不能靠 id 变化判断"新片段"。
 *
 * 安全：token 只进请求头，绝不落日志/源码。
 *
 * **多轮上下文**：国际服不接收 `messages`，只能靠**复用同一个 `chat_session_id`**（见 [sessions]）。
 * ⚠️ 不要试图把历史塞进 `initial_message.content` —— 实测会让上游**完全不生成**（见 [createBody]）。
 */
object TraeIntlUpstream {

    private const val TAG = "TraeIntlUpstream"
    private const val EP_SESSIONS = "/api/remote/v1/chat_sessions"

    /**
     * 区域协议参数。两区域三段式形状相同，只这组常量不同（CN 值 2026-12-10 实测）。
     * [embedHistory]：CN 网关客户端每轮发全量 messages，而新协议不接收历史
     * （塞 content 实测 400/不生成），只能拍平进 query 文本（实测能据历史正确回答）。
     */
    data class Cfg(
        val host: String,
        val userRegion: String,
        /** null = 不带 Origin/Referer（CN 实测不需要）。 */
        val origin: String?,
        val agentType: String,
        val scope: String,
        val appVersion: String,
        val appLanguage: String,
        val embedHistory: Boolean,
        /** 报错文案里的通道名；CN 回落共用本文件，不能写死“国际服”。 */
        val label: String,
    )

    val INTL = Cfg("https://core-normal.trae.ai", "US", "https://work.trae.ai",
        "solo_work_remote", "marscode-us", "1.0.0.63", "en", false, "国际服")
    val CN = Cfg("https://trae-api-cn.mchost.guru", "CN", null,
        "solo_agent", "marscode-cn", "20261124", "zh-cn", true, "国内服 remote/v1")

    /** 与账号区域无关；国际服 web 端固定用这组头。 */
    private const val UA_WEB =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)   // 事件流是长连接，读超时必须够长
        .build()

    /** 失败/取消后清理会话用的短超时客户端：不能被 DELETE 拖住而长期占着并发名额。 */
    private val cleanupClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    /** web 端通用请求头（各步共用；区域差异见 [Cfg]）。 */
    private fun headers(url: String, token: String, cfg: Cfg): Request.Builder {
        val b = Request.Builder().url(url)
            .header("Authorization", "Cloud-IDE-JWT $token")
            .header("X-Trae-Client-Type", "web")
            .header("x-user-region", cfg.userRegion)
            .header("User-Agent", UA_WEB)
        if (cfg.origin != null) b.header("Origin", cfg.origin).header("Referer", "${cfg.origin}/")
        return b
    }

    private fun postJson(url: String, token: String, body: String, cfg: Cfg): Request =
        headers(url, token, cfg)
            .post(body.toRequestBody("application/json".toMediaType()))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/plain, */*")
            .build()

    /**
     * 取本轮要发的 user 消息文本（国际服 `query` 只放这一句）。
     * ⚠️ 历史**不能**走建会话请求体（见 [createBody]），只能靠复用 `chat_session_id`（[sessionKey]）。
     */
    private fun promptOf(src: JSONObject): String {
        val msgs = src.optJSONArray("messages") ?: return ""
        for (i in msgs.length() - 1 downTo 0) {
            val m = msgs.optJSONObject(i) ?: continue
            if (m.optString("role", "") == "user") return flattenContent(m)
        }
        return ""
    }

    /** 取一条消息的纯文本：content 是字符串直接用；是多段数组则只拼 text 段。 */
    private fun flattenContent(m: JSONObject): String = when (val c = m.opt("content")) {
        is String -> c
        is JSONArray -> {
            val sb = StringBuilder()
            for (j in 0 until c.length()) {
                val p = c.optJSONObject(j) ?: continue
                if (p.optString("type", "") == "text") sb.append(p.optString("text", ""))
            }
            sb.toString()
        }
        else -> ""   // tool 结果若只带 tool_call_id 而无 content，这里得空串，属已知上限
    }

    /**
     * 全量 messages 拍平成单条 query 文本（仅 [Cfg.embedHistory] 区域用）。
     * 单条 user 原样透传不加包装；带 system/历史时加角色标记，
     * 让模型分得清指令与历史（实测：能据历史正确回答「我叫什么」）。
     * assistant 的 tool_calls 拍成 [call name args] 文本，不丢工具上下文。
     */
    private fun conversationText(src: JSONObject): String {
        val msgs = src.optJSONArray("messages") ?: return ""
        val sb = StringBuilder()
        var n = 0
        for (i in 0 until msgs.length()) {
            val m = msgs.optJSONObject(i) ?: continue
            val text = flattenContent(m)
            val tools = m.optJSONArray("tool_calls")
            val toolNote = if (tools != null) {
                val t = StringBuilder()
                for (j in 0 until tools.length()) {
                    val fn = tools.optJSONObject(j)?.optJSONObject("function") ?: continue
                    t.append("[call ").append(fn.optString("name", ""))
                        .append(" ").append(fn.optString("arguments", "")).append("]")
                }
                t.toString()
            } else ""
            val body = listOf(text, toolNote).filter { it.isNotEmpty() }.joinToString(" ")
            if (body.isEmpty()) continue
            if (n > 0) sb.append("\n\n")
            sb.append(m.optString("role", "")).append(": ").append(body)
            n++
        }
        if (n == 0) return ""
        if (n == 1) return sb.substring(sb.indexOf(": ") + 2)
        return "（以下为系统指令与历史对话，请据此回答，最后一条 user 消息是当前问题）\n\n$sb"
    }

    /**
     * 会话记忆：按「系统提示 + 首条 user」指纹指向一个 `chat_session_id`，**意图**用于多轮续聊。
     *
     * ⚠️ **实测（2026-09-23）：这条路目前走不通，等同于未生效。**
     * 把上一轮的 `chat_session_id` 回填进 `initial_message.chat_session_id` 后，
     * 上游**仍然返回一个全新的 session id**（`message_index` 恒为 3，不是追加），
     * 即 `POST /chat_sessions` 是**只建不续**的端点 —— 上下文接不上（实测第二轮问"我叫什么"仍答"不知道"）。
     * 要真正支持多轮，需要抓包确定 web 端**发第二条消息时的真实请求**（很可能不是这个端点，
     * 或需要额外的 `reply_to_message_id` / `last_message_id` 之类字段）。
     * 代码先留着：一旦抓到正确形状，改 [createBody] 即可生效。
     *
     * 刻意简化（`ponytail:` 上限）：
     * - 只在内存里，进程重启即失效，不落盘、不加密、不含任何凭据；
     * - key 取前 512 字符，改系统提示就会新建会话（宁可丢上下文，不可串台）；
     * - 上限 [SESSIONS_MAX] 条，超出按插入序删最早的（防长跑内存涨，非 LRU 也够用）。
     */
    private val sessions = ConcurrentHashMap<String, String>()
    private const val SESSIONS_MAX = 32

    private fun sessionKey(prepared: JSONObject, cfg: Cfg = INTL): String {
        val msgs = prepared.optJSONArray("messages") ?: return ""
        val sys = StringBuilder()
        var firstUser = ""
        for (i in 0 until msgs.length()) {
            val m = msgs.optJSONObject(i) ?: continue
            val role = m.optString("role", "")
            if (role == "system" && sys.length < 512) sys.append(flattenContent(m))
            if (role == "user" && firstUser.isEmpty()) { firstUser = flattenContent(m); break }
        }
        if (firstUser.isBlank()) return ""
        // host 进 key：CN/SG 同对话指纹不能串到对方区域的会话上
        return ("${cfg.host}\u0000$sys\u0000$firstUser").take(512)
    }

    private fun rememberSession(key: String, sid: String) {
        if (key.isEmpty()) return
        if (sessions.size >= SESSIONS_MAX && !sessions.containsKey(key)) {
            sessions.keys.firstOrNull()?.let { sessions.remove(it) }
        }
        sessions[key] = sid
    }

    /**
     * OpenAI `tools` → 国际服 `tool_plus_setting`。
     * 形状未实测（国际服 `tool_call_info.name` 一直是空），**失败不影响聊天**：
     * 建会话失败时 [chatStream] 会去掉它重试一次。
     */
    private fun toolSetting(prepared: JSONObject): String? {
        val arr = prepared.optJSONArray("tools") ?: return null
        val list = JSONArray()
        for (i in 0 until arr.length()) {
            val fn = arr.optJSONObject(i)?.optJSONObject("function") ?: continue
            val name = fn.optString("name", "").trim()
            if (name.isEmpty()) continue
            list.put(JSONObject()
                .put("name", name)
                .put("description", fn.optString("description", ""))
                .put("parameters", fn.opt("parameters") ?: JSONObject()))
        }
        if (list.length() == 0) return null
        return JSONObject().put("tools", list).toString()
    }

    /**
     * 转发国际服聊天。契约与 [TraeUpstream.chatStream] 一致：
     * [out] 收到的是完整 `data: ...\n\n`；结束时回调 [onResult]（usage, 错误码）。
     */
    fun chatStream(
        prepared: JSONObject,
        traeToken: String,
        uid: String,
        out: (String) -> Unit,
        onResult: (JSONObject?, String?) -> Unit,
        cfg: Cfg = INTL,
        cancel: CancelSignal? = null,
    ) {
        if (cancel?.isCancelled == true) { onResult(null, "cancelled"); return }
        val rawUserText = if (cfg.embedHistory) conversationText(prepared) else promptOf(prepared)
        if (rawUserText.isBlank()) {
            out(TraeUpstream.errorFrame("请求里没有 user 消息内容", "invalid_request_error"))
            onResult(null, "intl:empty_user_message")
            return
        }
        // 上游 remote/v1 对 query 的 content 有 20000 字符硬上限：超 1 个字符就回 409/991210，
        // 且在上游留下一个 status=1 僵尸会话（客户端拿不到 id，无法清理）。发送前先裁剪。
        val userText = capQuery(rawUserText)
        if (userText.length != rawUserText.length) {
            android.util.Log.w(TAG, "${cfg.label} query 超出 $QUERY_MAX_CHARS 字符上限，" +
                "${rawUserText.length} -> ${userText.length}（保留头尾，省略中段）")
        }
        val model = prepared.optString("model", "").trim()
        val key = sessionKey(prepared, cfg)
        val reuse = sessions[key]      // 命中的话：续聊同一个会话，历史才接得上

        // 按账号限制 remote/v1 并发会话数（上游 solo_agent_parallel_limit 实测 Free=2）。
        // 名额从建会话占到整个流结束（含失败清理）；多出来的请求最多等 60s，
        // 期间客户端断开可及时取消等待，不会再直接撞 991502。
        val gate = queueGates.computeIfAbsent(accountKey(cfg, uid)) { Semaphore(QUEUE_LIMIT, true) }
        val queueDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(QUEUE_WAIT_MS)
        val queueStart = System.nanoTime()
        var acquired = gate.tryAcquire()
        if (!acquired) {
            android.util.Log.i(TAG, "${cfg.label} 账号并发已满（上限 $QUEUE_LIMIT），开始排队（最多 ${QUEUE_WAIT_MS / 1000}s）")
            when (acquireQueueSlot(gate, cancel, queueDeadline)) {
                AcquireResult.CANCELLED -> {
                    val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - queueStart)
                    android.util.Log.i(TAG, "${cfg.label} 排队已取消（等待 ${waitedMs}ms）")
                    onResult(null, "cancelled"); return
                }
                AcquireResult.TIMEOUT -> {
                    android.util.Log.w(TAG, "${cfg.label} 排队超时（${QUEUE_WAIT_MS / 1000}s），未创建会话")
                    out(TraeUpstream.errorFrame("${cfg.label}并发已满，排队超时，请稍后重试", "intl_queue_timeout"))
                    onResult(null, "intl_queue_timeout")
                    return
                }
                AcquireResult.OK -> {
                    acquired = true
                    val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - queueStart)
                    android.util.Log.i(TAG, "${cfg.label} 排队结束，等待 ${waitedMs}ms 后获得名额")
                }
            }
        }
        if (!acquired) return  // 理论兜底，防止未拿到名额却释放

        var createdSid: String? = null
        var sessionOk = false
        var finished = false
        fun finish(usage: JSONObject?, err: String?) {
            if (finished) return
            finished = true
            if (err == null) sessionOk = true
            onResult(usage, err)
        }

        try {
            // ---------- ① 建会话（带 tools 失败就摘掉重试一次，工具字段是尽力而为） ----------
            val body = createBody(userText, model, uid, reuse ?: "", cfg)
            val ts = toolSetting(prepared)
            var created: CreateResult
            try {
                created = createSession(body, ts, traeToken, uid, cfg, cancel)
                // 991502 是创建前拒绝、不产生僵尸会话；本地名额已限 2，仍遇到多半是外部客户端占了名额。
                // 在总排队时限内短暂退避重试；991210/409 绝不重试（每次重试可能多落一个僵尸）。
                var retry = 0
                while (created.messageId == NO_SESSION && isParallelLimitError(created.errorBody) &&
                       retry < RETRY_991502_MAX && cancel?.isCancelled != true) {
                    val remainMs = TimeUnit.NANOSECONDS.toMillis(queueDeadline - System.nanoTime())
                    if (remainMs <= 0) break
                    val sleepMs = minOf(RETRY_991502_GAP_MS, remainMs)
                    retry++
                    android.util.Log.i(TAG, "${cfg.label} 上游并发已满(991502)，${sleepMs}ms 后重试($retry/$RETRY_991502_MAX)")
                    try { Thread.sleep(sleepMs) } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt(); break
                    }
                    if (cancel?.isCancelled == true) break
                    created = createSession(body, ts, traeToken, uid, cfg, cancel)
                }
            } catch (e: Exception) {
                if (cancel?.isCancelled == true) { finish(null, "cancelled"); return }
                out(TraeUpstream.errorFrame("${cfg.label}建会话异常: ${e.javaClass.simpleName}: ${e.message}", "intl_create_exception"))
                finish(null, "intl_create:exception")
                return
            }
            if (created.messageId == NO_SESSION) {
                if (cancel?.isCancelled == true) { finish(null, "cancelled"); return }
                android.util.Log.w(TAG, "${cfg.label}建会话失败 http ${created.sessionId} body=${created.errorBody.replace('\n', ' ').replace('\r', ' ').take(500)}")
                val hint = when {
                    created.errorBody.contains("991210") -> "（991210：上下文超过 20000 字符上限或账号并发冲突）"
                    created.errorBody.contains("991502") -> "（991502：账号并发会话已满）"
                    else -> ""
                }
                out(TraeUpstream.errorFrame("${cfg.label}建会话失败 http ${created.sessionId}$hint", "intl_create_${created.sessionId}"))
                finish(null, "intl_create:${created.sessionId}")
                return
            }
            val sid = created.sessionId
            val mid = created.messageId
            if (sid.isBlank()) {
                out(TraeUpstream.errorFrame("${cfg.label}建会话未返回 chat_session_id", "intl_create_no_session"))
                finish(null, "intl_create:no_session")
                return
            }
            // 只有新建的会话才由本轮负责清理；复用旧会话失败时不删，避免误删历史会话。
            if (sid != reuse) createdSid = sid
            rememberSession(key, sid)
            if (cancel?.isCancelled == true) { finish(null, "cancelled"); return }

            // ---------- ② commit（少了它模型不会生成） ----------
            try {
                val cb = JSONObject().put("title", userText.take(80)).toString()
                val commitCall = client.newCall(postJson("${cfg.host}$EP_SESSIONS/$sid/commit", traeToken, cb, cfg))
                cancel?.register(commitCall)
                try {
                    commitCall.execute().use { r ->
                        if (!r.isSuccessful) {
                            val t = r.body?.string().orEmpty()
                            out(TraeUpstream.errorFrame("${cfg.label} commit 失败 http ${r.code}: ${t.take(200)}", "intl_commit_${r.code}"))
                            finish(null, "intl_commit:${r.code}")
                            return
                        }
                    }
                } finally {
                    cancel?.unregister(commitCall)
                }
            } catch (e: Exception) {
                if (cancel?.isCancelled == true) { finish(null, "cancelled"); return }
                out(TraeUpstream.errorFrame("${cfg.label} commit 异常: ${e.javaClass.simpleName}", "intl_commit_exception"))
                finish(null, "intl_commit:exception")
                return
            }

            // ---------- ③ 订阅事件流 ----------
            val evReq = headers("${cfg.host}$EP_SESSIONS/$sid/events?reply_to_message_id=$mid", traeToken, cfg)
                .get()
                .header("Accept", "text/event-stream")
                .build()
            try {
                val eventCall = client.newCall(evReq)
                cancel?.register(eventCall)
                try {
                    eventCall.execute().use { resp ->
                        if (!resp.isSuccessful) {
                            val t = resp.body?.string().orEmpty()
                            out(TraeUpstream.errorFrame("${cfg.label}事件流失败 http ${resp.code}: ${t.take(200)}", "intl_events_${resp.code}"))
                            finish(null, "intl_events:${resp.code}")
                            return
                        }
                        streamEvents(resp.body!!.source(), out) { u, e -> finish(u, e) }
                    }
                } finally {
                    cancel?.unregister(eventCall)
                }
            } catch (e: Exception) {
                if (cancel?.isCancelled == true) { finish(null, "cancelled"); return }
                out(TraeUpstream.errorFrame("${cfg.label}事件流异常: ${e.javaClass.simpleName}: ${e.message}", "intl_events_exception"))
                finish(null, "intl_events:exception")
            }
        } finally {
            if (createdSid != null && !sessionOk) {
                val sid = createdSid!!
                forgetSession(key, sid)
                val deleted = deleteSession(sid, traeToken, cfg)
                android.util.Log.i(TAG, "${cfg.label}清理未完成会话 ${sid.take(12)}… -> ${if (deleted) "成功" else "失败"}")
            }
            gate.release()
        }
    }

    // ------------------------------------------------------------------
    // 按账号排队 / 失败清理
    // ------------------------------------------------------------------

    private const val QUEUE_LIMIT = 2
    private const val QUEUE_WAIT_MS = 60_000L
    private const val QUEUE_POLL_MS = 200L
    private const val RETRY_991502_GAP_MS = 1_500L
    private const val RETRY_991502_MAX = 2

    private enum class AcquireResult { OK, CANCELLED, TIMEOUT }

    /** 同一账号（按 host + uid 区分）共享 remote/v1 并发名额。 */
    private val queueGates = ConcurrentHashMap<String, Semaphore>()

    private fun accountKey(cfg: Cfg, uid: String): String = "${cfg.host}\u0000$uid"

    /** 拿不到名额时分片等待并检查取消/超时；不阻塞客户端断开。 */
    private fun acquireQueueSlot(gate: Semaphore, cancel: CancelSignal?, deadlineNanos: Long): AcquireResult {
        while (true) {
            if (cancel?.isCancelled == true) return AcquireResult.CANCELLED
            val remainNanos = deadlineNanos - System.nanoTime()
            if (remainNanos <= 0) return AcquireResult.TIMEOUT
            val sliceMs = minOf(QUEUE_POLL_MS,
                TimeUnit.NANOSECONDS.toMillis(remainNanos).coerceAtLeast(1))
            try {
                if (gate.tryAcquire(sliceMs, TimeUnit.MILLISECONDS)) return AcquireResult.OK
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return AcquireResult.CANCELLED
            }
        }
    }

    /** 上游账号并发已满：991502 在建会话前拒绝，不产生僵尸会话，可短暂重试。 */
    internal fun isParallelLimitError(errorBody: String): Boolean =
        errorBody.contains("991502") || errorBody.contains("solo_agent_parallel_limit")

    private fun forgetSession(key: String, sid: String) {
        if (key.isNotEmpty() && sessions[key] == sid) sessions.remove(key)
    }

    /** 失败/取消后清掉已创建的会话；短超时、失败只记日志，不阻塞名额释放太久。 */
    private fun deleteSession(sid: String, token: String, cfg: Cfg): Boolean {
        val call = cleanupClient.newCall(
            headers("${cfg.host}$EP_SESSIONS/$sid", token, cfg).delete().build()
        )
        return try {
            call.execute().use { r -> r.isSuccessful || r.code == 404 }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "${cfg.label}清理会话异常: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    /**
     * 建会话结果；失败时 [sessionId] 存 HTTP 状态码字符串、[messageId] 为 [NO_SESSION]、
     * [errorBody] 为上游响应体（供日志定位 409 等原因）。
     */
    private data class CreateResult(
        val sessionId: String,
        val messageId: String,
        val errorBody: String = "",
    )

    /**
     * 建会话。成功返回 `(sid, mid)`；失败返回 `(HTTP码字符串, NO_SESSION, 响应体)`。
     * `toolSetting` 是未实测的尽力字段：带了它被拒 → 摘掉重试一次（保证聊天本身不受影响）。
     *
     * 同一账号的建会话 POST 串行执行：并发 POST 会撞上游的账号级互斥
     * （409/991210 operation_in_progress），且被拒的那次仍会在上游留下 status=1 僵尸会话。
     */
    private fun createSession(
        body: String,
        toolSetting: String?,
        token: String,
        uid: String,
        cfg: Cfg,
        cancel: CancelSignal?,
    ): CreateResult {
        val lock = createLocks.computeIfAbsent(accountKey(cfg, uid)) { Any() }
        synchronized(lock) {
            val first = tryCreate("${cfg.host}$EP_SESSIONS", token, body, toolSetting, cfg, cancel)
            if (first.messageId != NO_SESSION || toolSetting == null || cancel?.isCancelled == true) return first
            if (!retryWithoutTools(first.sessionId, first.errorBody)) return first
            return tryCreate("${cfg.host}$EP_SESSIONS", token, body, null, cfg, cancel)
        }
    }

    /** 按账号串行化建会话用的锁表（key = host + uid，不含 token）。 */
    private val createLocks = ConcurrentHashMap<String, Any>()

    /**
     * 带 tools 建会话失败后，是否值得摘掉 tools 再试一次。
     * 409/429（991210 超限/并发冲突、991502 并发上限）是确定性拒绝：重试不会成功，
     * 反而会再撞一次上游、甚至再留一个僵尸会话，所以直接返回。
     */
    internal fun retryWithoutTools(status: String, errorBody: String): Boolean {
        if (status == "409" || status == "429") return false
        if (errorBody.contains("991210") || isParallelLimitError(errorBody)) return false
        return true
    }

    /**
     * 把 query 的 content 压到上游 20000 字符硬上限以内（按 UTF-16 长度 19800 截断，
     * 比上游的 Unicode 码点口径更保守）。保留头部（system 指令 / 原始任务）与
     * 尾部（最近对话 / 当前问题），中段省略并插入说明，避免切坏代理对。
     */
    internal fun capQuery(text: String): String {
        if (text.length <= QUERY_MAX_CHARS) return text
        val budget = QUERY_MAX_CHARS - QUERY_TRIM_NOTE.length
        val tailLen = (budget * 0.55).toInt()
        var headEnd = budget - tailLen
        if (headEnd > 0 && Character.isHighSurrogate(text[headEnd - 1])) headEnd--
        var tailStart = text.length - tailLen
        if (tailStart < text.length && Character.isLowSurrogate(text[tailStart])) tailStart++
        return text.substring(0, headEnd) + QUERY_TRIM_NOTE + text.substring(tailStart)
    }

    private const val QUERY_MAX_CHARS = 19800
    private const val QUERY_TRIM_NOTE = "\n\n[... 对话中段已省略：内容超过 Trae 上游 20000 字符上限 ...]\n\n"

    private fun tryCreate(
        url: String,
        token: String,
        body: String,
        toolSetting: String?,
        cfg: Cfg,
        cancel: CancelSignal?,
    ): CreateResult {
        val payload = if (toolSetting == null) body
                      else JSONObject(body).put("tool_plus_setting", toolSetting).toString()
        val call = client.newCall(postJson(url, token, payload, cfg))
        cancel?.register(call)
        try {
            call.execute().use { it ->
                val t = it.body?.string().orEmpty()
                if (!it.isSuccessful) return CreateResult(it.code.toString(), NO_SESSION, t)
                val data = JSONObject(t).optJSONObject("data")
                return CreateResult(
                    data?.optString("chat_session_id", "").orEmpty(),
                    data?.optString("message_id", "").orEmpty(),
                )
            }
        } finally {
            cancel?.unregister(call)
        }
    }

    /** [createSession] 失败的哨兵值（正常 mid 是一个非空 id，不会是它）。 */
    private const val NO_SESSION = "\u0000NO_SESSION"

    /**
     * 构造建会话请求体（字段形状严格照浏览器抓包，改动前先回看类注释）。
     *
     * ⚠️⚠️ **`content` 必须留空数组**（实测，2026-09-23，别再试）：
     * 把历史消息塞进 `content`（`[{type:text,data:{content}}]`）后，建会话仍返回 200/status 2，
     * 但事件流只回一个 `status_changed new_status=6` 就结束，**模型完全不生成**（无 plan_item）。
     * 改回空数组立刻恢复正常。所以**上下文只能靠复用 `chat_session_id`**，不能靠回传 messages。
     */
    private fun createBody(userText: String, model: String, uid: String, sessionId: String, cfg: Cfg = INTL): String {
        // query 是 **JSON 字符串**（不是对象）：[{"type":"text","data":{"content":"..."}}]
        val query = JSONArray().put(
            JSONObject().put("type", "text")
                .put("data", JSONObject().put("content", userText))
        ).toString()
        val common = JSONObject()
            .put("language", "zh-cn")
            .put("app_language", cfg.appLanguage)
            .put("quality", "stable")
            .put("app_version", cfg.appVersion)
            .put("biz_user_id", uid)
            .put("user_unique_id", uid)
            .put("scope", cfg.scope)
            .put("tenant", "marscode")
            .put("solo_chat_mode", "work")
            .put("user_identity", "Free")
            .put("is_freshman", "0")
            .put("is_privacy_mode", 0)
            .put("privacy_mode", "off")
            .toString()
        val im = JSONObject()
            .put("chat_session_id", sessionId)    // 续聊时复用，空串=新建
            .put("content", JSONArray())          // ⚠️ 必须留空，见本函数注释
            .put("query", query)
            .put("model_name", model)             // 空串=服务端按 model_selection_strategy 自动选
            .put("agent_id", cfg.agentType)
            .put("agent_type", cfg.agentType)
            .put("model_selection_strategy", "auto")
            .put("common_params", common)
        return JSONObject()
            .put("mode", "work")
            .put("environment_id", "default")
            .put("initial_message", im)
            .put("env", "remote")
            .put("auto_create_project", false)
            .put("origin", "web")
            .toString()
    }

    // ------------------------------------------------------------------
    // 事件流 → OpenAI SSE
    // ------------------------------------------------------------------

    private fun streamEvents(
        src: okio.BufferedSource,
        out: (String) -> Unit,
        onResult: (JSONObject?, String?) -> Unit,
    ) {
        val id = "chatcmpl-${System.currentTimeMillis()}"
        var settled = false
        var sawDone = false
        var lastUsage: JSONObject? = null
        /** 本次流出现过 tool_calls → done 的 finish_reason 要归一为 "tool_calls"（同国内服，见 TraeUpstream）。 */
        var sawToolCall = false

        fun settle(usage: JSONObject?, err: String?) {
            if (!settled) { settled = true; onResult(usage, err) }
        }
        fun chunk(delta: JSONObject, finish: String?) {
            val choice = JSONObject().put("index", 0).put("delta", delta)
            if (finish != null) choice.put("finish_reason", finish)
            val c = JSONObject()
                .put("id", id).put("object", "chat.completion.chunk")
                .put("created", System.currentTimeMillis() / 1000)
                .put("model", "")
                .put("choices", JSONArray().put(choice))
            out("data: ${c.toString()}\n\n")
        }

        var eventName = ""
        var dataBuf = StringBuilder()
        // plan_item 的 thought / reasoning_content 是**累积快照**：每帧给"到目前为止的全文"。
        // 这里记住上一次的全文，只把**新增后缀**下发给客户端（OpenAI 是增量语义）。
        // 用「新值以上次值开头」作为判定，是的就取差值，否则整段当新增（内容被重写时兜底）。
        var lastThought = ""
        var lastReasoning = ""
        while (true) {
            val line = src.readUtf8Line() ?: break
            when {
                line.isEmpty() -> {          // 事件边界
                    if (eventName.isNotEmpty()) {
                        val r = handleEvent(eventName, dataBuf.toString())
                        if (r != null) {
                            when (r.kind) {
                                Kind.OUTPUT -> {
                                    val dc = deltaOf(lastThought, r.content)
                                    val dr = deltaOf(lastReasoning, r.reasoning)
                                    lastThought = r.content
                                    lastReasoning = r.reasoning
                                    val d = JSONObject()
                                    if (dc.isNotEmpty()) d.put("content", dc)
                                    if (dr.isNotEmpty()) d.put("reasoning_content", dr)
                                    // 工具调用：上游**不给参数增量**（实测 id 每帧变、params 恒 null），
                                    // 所以只在**见过之后**整段下发一次完整 tool_calls —— 客户端拿到就能执行。
                                    // ⚠️ 这是猜的形状（未实测到真实工具调用），失败也不影响纯聊天。
                                    if (r.toolName.isNotEmpty() && !sawToolCall) {
                                        sawToolCall = true
                                        d.put("tool_calls", JSONArray().put(toolCall(r.toolName, r.toolArgs)))
                                        d.put("content", "")   // OpenAI 要求带 tool_calls 的帧 content 为空串
                                    }
                                    if (d.length() > 0) chunk(d, null)
                                }
                                Kind.USAGE -> lastUsage = r.usage
                                Kind.DONE -> {
                                    chunk(JSONObject(), if (sawToolCall) "tool_calls" else "stop")
                                    out("data: [DONE]\n\n")
                                    sawDone = true
                                    // 上游 done 之后**不关流**：实测固定再空等 5s 才 EOF，而 done 之后
                                    // 再无事件（实测 0 个）、done 本身也不带 usage（usage 在更早的
                                    // token_usage 事件里）。所以拿到 usage 就立刻收尾，省掉这 5 秒；
                                    // 万一 usage 迟到（未观察到）则继续读到 EOF 兜底，不丢 token 数。
                                    if (lastUsage != null) { settle(lastUsage, null); return }
                                }
                                Kind.ERROR -> {
                                    out(TraeUpstream.errorFrame(r.errorText))
                                    sawDone = true
                                    settle(null, "intl:${r.errorText.take(60)}")
                                }
                                Kind.IGNORE -> {}
                            }
                        }
                    }
                    eventName = ""; dataBuf = StringBuilder()
                }
                line.startsWith("event:") -> eventName = line.removePrefix("event:").trim()
                line.startsWith("data:") -> dataBuf.append(line.removePrefix("data:"))
                // 其余行（id: / 注释 / 重试）忽略
            }
        }
        // 走到这里只有两种情况：上游没发 done（异常收尾），或 done 时 usage 还没到（兜底读完）。
        if (!sawDone) { chunk(JSONObject(), "stop"); out("data: [DONE]\n\n") }
        settle(lastUsage, null)
    }

    private enum class Kind { OUTPUT, USAGE, DONE, ERROR, IGNORE }

    /** 云端 harness 内部工具名（实测 CN 流里出现）：不下发给 OpenAI 客户端，见 handleEvent。 */
    private val HARNESS_TOOLS = setOf("EnvironmentSetup", "finish")

    private class Parsed(
        val kind: Kind,
        val content: String = "",
        val reasoning: String = "",
        val usage: JSONObject? = null,
        val errorText: String = "",
        val toolName: String = "",
        val toolArgs: String = "",
    )

    /**
     * 解析单个事件。只有 plan_item 承载正文；其余（status_changed/metadata/timing 等）忽略。
     *
     * plan_item 形状（实测）：
     *   {"id","task_id","thought":"<累积全文>","reasoning_content":"<累积全文>","timing":{...},
     *    "tool_call_info":{"id":"...","name":"","params":null,"result":{}}}
     * ⚠️ 取出的 `thought`/`reasoning_content` 是**累积快照**，diff 成增量的工作在 [streamEvents] 里做。
     * ⚠️ 实测 `tool_call_info.name` 一直是空串、`params` 恒为 null —— 真实工具调用没被观察到，
     * 所以 [toolCall] 只是**尽力而为**的映射（见那里的注释）。
     */
    private fun handleEvent(name: String, data: String): Parsed? {
        if (data.isBlank()) return null
        val raw = try { JSONObject(data) } catch (_: Exception) { return null }
        return when (name) {
            "plan_item" -> {
                // 与国内服同理：optString 会把 JSON null 变成字面量 "null"，必须用类型安全取法
                val thought = (raw.opt("thought") as? String).orEmpty()
                val reasoning = (raw.opt("reasoning_content") as? String).orEmpty()
                val info = raw.optJSONObject("tool_call_info")
                var toolName = (info?.opt("name") as? String).orEmpty().trim()
                val toolArgs = (info?.opt("params") as? String)
                    ?: info?.opt("params")?.takeIf { it != JSONObject.NULL }?.toString()
                    ?: "{}"
                // 新协议自带云端工作区 harness 工具（EnvironmentSetup/finish 等），不是客户端
                // 工具：透传成 tool_calls 会让 OpenAI 客户端去执行不存在的工具。finish 的
                // params.summary 是最终回复兜底（thought 为空时用，实测 CN 有值）。
                var content = thought
                if (toolName in HARNESS_TOOLS) {
                    if (toolName == "finish" && content.isEmpty()) {
                        content = (info?.optJSONObject("params")?.opt("summary") as? String).orEmpty()
                    }
                    toolName = ""
                }
                // 有工具名就一定要下发，哪怕 thought/reasoning 都是空
                if (content.isEmpty() && reasoning.isEmpty() && toolName.isEmpty()) Parsed(Kind.IGNORE)
                else Parsed(Kind.OUTPUT, content = content, reasoning = reasoning,
                            toolName = toolName, toolArgs = toolArgs)
            }
            "token_usage" -> Parsed(Kind.USAGE, usage = raw)
            "done" -> Parsed(Kind.DONE, usage = raw.optJSONObject("usage"))
            "error" -> {
                val msg = (raw.opt("message") as? String)
                    ?: (raw.opt("error") as? String)
                    ?: raw.toString().take(200)
                Parsed(Kind.ERROR, errorText = msg)
            }
            else -> Parsed(Kind.IGNORE)
        }
    }

    /** 拼一个 OpenAI 形状的 tool_call 分片（完整下发，不做增量）。 */
    private fun toolCall(name: String, args: String): JSONObject = JSONObject()
        .put("index", 0)
        .put("id", "call_${System.currentTimeMillis()}")
        .put("type", "function")
        .put("function", JSONObject().put("name", name).put("arguments", args))

    private fun jsonQuote(s: String): String = JSONObject.quote(s)
    /**
     * 累积快照 → 增量差值。这是国际服转换里**最容易错**的一处：
     * 上游 `plan_item.thought` 每帧给全文，OpenAI 客户端按增量拼接，
     * 直接透传会导致内容重复（实测：`"1"` 之后是 `"1,2,3,4,"`，拼出来成 `11,2,3,4,`）。
     *
     * 自检 [selfCheck] 把它钉住。
     */
    internal fun deltaOf(prev: String, now: String): String = when {
        now.isEmpty() -> ""
        now == prev -> ""
        now.startsWith(prev) -> now.substring(prev.length)
        else -> now   // 非累积增长（重写/回退/换了一轮）：整段下发，宁可多也不丢
    }

    /**
     * 自检 [deltaOf] 的关键边界（`MainActivity.onCreate` 调用，失败即崩溃，属预期行为）。
     * 用实测到的真实序列做样本。
     */
    fun selfCheck() {
        // 实测序列："1" → "1,2,3,4,"，第二帧相对第一帧只应下发 ",2,3,4,"
        check(deltaOf("1", "1,2,3,4,") == ",2,3,4,") { "自检失败：累积快照未正确 diff" }
        // 首帧（上次为空）应整段下发
        check(deltaOf("", "你好") == "你好") { "自检失败：首帧应整段下发" }
        // 完全相同 → 不下发（上游会重发同一帧）
        check(deltaOf("abc", "abc") == "") { "自检失败：重复帧不应下发" }
        // 空值 → 不下发（reasoning_content 常为空串）
        check(deltaOf("abc", "") == "") { "自检失败：空值不应下发" }
        // 非累积增长（内容被重写）→ 整段下发，不能丢
        check(deltaOf("abc", "xyz") == "xyz") { "自检失败：非累积增长应整段下发" }
        // 中文多字节：必须按字符而不是字节 diff
        check(deltaOf("你好", "你好世界") == "世界") { "自检失败：中文应按字符 diff" }

        // ---- promptOf / flattenContent ----
        val msgs = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "你是助手"))
            .put(JSONObject().put("role", "user").put("content", "我叫小明"))
            .put(JSONObject().put("role", "assistant").put("content", "你好小明"))
            .put(JSONObject().put("role", "user").put("content", "我叫什么"))
        check(promptOf(JSONObject().put("messages", msgs)) == "我叫什么") {
            "自检失败：query 只应是最後一条 user 消息"
        }
        // 只有 assistant/tool（没有 user）→ 空串，[chatStream] 会直接报错而不去建会话
        check(promptOf(JSONObject().put("messages", JSONArray()
            .put(JSONObject().put("role", "assistant").put("content", "x")))).isEmpty()) {
            "自检失败：没有 user 消息时应返回空串"
        }
        // 多段 content：只拼 text 段
        val multi = JSONObject().put("role", "user").put("content", JSONArray()
            .put(JSONObject().put("type", "text").put("text", "看图"))
            .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "x"))))
        check(flattenContent(multi) == "看图") { "自检失败：多段 content 只应取 text 段" }

        // ---- ⚠️ content 必须留空：历史进 content 会让上游完全不生成（实测踩过） ----
        val bodyObj = JSONObject(createBody("你好", "", "u1", ""))
        check(bodyObj.getJSONObject("initial_message").getJSONArray("content").length() == 0) {
            "自检失败：initial_message.content 必须留空数组（非空会让上游不生成回复）"
        }

        // ---- 会话复用 key：同对话稳定，换对话/换系统提示必须变 ----
        val k1 = sessionKey(JSONObject().put("messages", msgs))
        check(k1.isNotEmpty()) { "自检失败：会话 key 不应为空" }
        val msgs2 = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "你是助手"))
            .put(JSONObject().put("role", "user").put("content", "换个话题"))
        check(k1 != sessionKey(JSONObject().put("messages", msgs2))) {
            "自检失败：不同对话必须映射到不同会话 key（否则会串台）"
        }
        val msgs3 = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "你是翻译"))
            .put(JSONObject().put("role", "user").put("content", "我叫小明"))
        check(k1 != sessionKey(JSONObject().put("messages", msgs3))) {
            "自检失败：换系统提示必须映射到不同会话 key"
        }
        // 同一对话的下一轮（追加 assistant + 新 user）key 必须**不变**，否则无法续聊
        val nextTurn = JSONArray()
        for (i in 0 until msgs.length()) nextTurn.put(JSONObject(msgs.get(i).toString()))
        nextTurn.put(JSONObject().put("role", "assistant").put("content", "你叫小明"))
        nextTurn.put(JSONObject().put("role", "user").put("content", "再说一次"))
        check(k1 == sessionKey(JSONObject().put("messages", nextTurn))) {
            "自检失败：同一对话的下一轮必须复用同一个会话 key（否则多轮上下文失效）"
        }

        // 无 user 消息 → 空 key（[chatStream] 会直接报错，不会去建会话）
        check(sessionKey(JSONObject().put("messages", JSONArray()
            .put(JSONObject().put("role", "system").put("content", "x")))).isEmpty()) {
            "自检失败：没有 user 消息时应返回空 key"
        }

        // ---- 工具调用形状：OpenAI 客户端靠 name 判断做什么 ----
        val tc = toolCall("finish", "{\"summary\":\"好的\"}")
        check(tc.optString("type") == "function") { "自检失败：tool_call.type 必须是 function" }
        check(tc.getJSONObject("function").optString("name") == "finish") { "自检失败：tool_call 名字错" }
        check(tc.has("index") && tc.has("id")) { "自检失败：tool_call 必须带 index 与 id" }

        // ---- CN 历史拍平：单条 user 原样透传；多条带角色标记且最后一条 user 在末尾 ----
        val single = JSONObject().put("messages", JSONArray()
            .put(JSONObject().put("role", "user").put("content", "你好")))
        check(conversationText(single) == "你好") { "自检失败：单条 user 应原样透传不加包装" }
        val hist = JSONObject().put("messages", JSONArray()
            .put(JSONObject().put("role", "system").put("content", "你是翻译"))
            .put(JSONObject().put("role", "user").put("content", "我叫小明"))
            .put(JSONObject().put("role", "assistant").put("content", "你好小明"))
            .put(JSONObject().put("role", "user").put("content", "我叫什么")))
        val ht = conversationText(hist)
        check(ht.contains("system: 你是翻译") && ht.contains("user: 我叫小明") &&
            ht.endsWith("user: 我叫什么")) { "自检失败：历史拍平应带角色标记且当前问题在末尾" }
        check(conversationText(JSONObject()).isEmpty()) { "自检失败：无 messages 应返回空串" }

        // ---- harness 内部工具不透传；finish 的 summary 兜底正文 ----
        val fin = handleEvent("plan_item",
            """{"thought":"","reasoning_content":"","tool_call_info":{"name":"finish","params":{"summary":"在线"}}}""")
        check(fin != null && fin.kind == Kind.OUTPUT && fin.content == "在线" && fin.toolName.isEmpty()) {
            "自检失败：finish 应转成兜底正文而不是 tool_call"
        }
        val env = handleEvent("plan_item",
            """{"thought":"","reasoning_content":"","tool_call_info":{"name":"EnvironmentSetup","params":{}}}""")
        check(env == null || env.kind == Kind.IGNORE) { "自检失败：EnvironmentSetup 不应下发" }

        // ---- 区域配置：CN 拍平历史、INTL 不拍平；host 不串 ----
        check(CN.embedHistory && !INTL.embedHistory) { "自检失败：历史拍平开关区域配错" }
        check(CN.host != INTL.host && CN.userRegion == "CN") { "自检失败：CN/INTL host 或 region 配错" }
        check(CN.label == "国内服 remote/v1" && INTL.label == "国际服") {
            "自检失败：建会话报错文案的区域名配错"
        }
        check(sessionKey(single, CN) != sessionKey(single, INTL)) { "自检失败：会话 key 必须按区域隔离" }

        // ---- done 提前收尾（省掉上游 done 后固定 5s 的空等）----
        // 正常路径：token_usage 先到 → done 时必须**立刻停**，done 之后的事件不能再下发。
        val sse = "event: token_usage\ndata: {\"prompt_tokens\":10,\"completion_tokens\":2,\"total_tokens\":12}\n\n" +
            "event: plan_item\ndata: {\"thought\":\"在线\",\"reasoning_content\":\"\"}\n\n" +
            "event: done\ndata: {\"status\":\"completed\"}\n\n" +
            "event: plan_item\ndata: {\"thought\":\"不该出现\",\"reasoning_content\":\"\"}\n\n"
        val got = StringBuilder()
        var gotUsage: JSONObject? = null
        streamEvents(okio.Buffer().writeUtf8(sse), { got.append(it) }, { u, _ -> gotUsage = u })
        check(gotUsage?.optInt("total_tokens", 0) == 12) { "自检失败：done 收尾应带回 token_usage" }
        check(got.contains("在线") && got.contains("[DONE]")) { "自检失败：done 之前的内容应已下发" }
        check(!got.contains("不该出现")) { "自检失败：done 之后的事件不应再下发（提前收尾失效）" }

        // 兜底路径：done 时 usage 还没到 → 不能停，继续读到 EOF 把 usage 收回来。
        val late = "event: done\ndata: {\"status\":\"completed\"}\n\n" +
            "event: token_usage\ndata: {\"total_tokens\":7}\n\n"
        var lateUsage: JSONObject? = null
        streamEvents(okio.Buffer().writeUtf8(late), { }, { u, _ -> lateUsage = u })
        check(lateUsage?.optInt("total_tokens", 0) == 7) { "自检失败：usage 迟到时应继续读完并兜底上报" }

        // ---- query 20000 字符硬上限（超限上游回 409/991210 并留僵尸会话）----
        check(capQuery("你好") == "你好") { "自检失败：未超限的 query 不应改动" }
        val exactlyMax = "甲".repeat(QUERY_MAX_CHARS)
        check(capQuery(exactlyMax) == exactlyMax) { "自检失败：恰好 $QUERY_MAX_CHARS 字符不应裁剪" }
        val tooLong = "头".repeat(1000) + "中".repeat(20000) + "尾".repeat(1000) + "最后的问题"
        val capped = capQuery(tooLong)
        check(capped.length <= QUERY_MAX_CHARS) { "自检失败：capQuery 后长度仍超过上限: ${capped.length}" }
        check(capped.startsWith("头头") && capped.endsWith("最后的问题")) { "自检失败：capQuery 应保留头尾" }
        check(capped.contains(QUERY_TRIM_NOTE)) { "自检失败：capQuery 应插入裁剪说明" }
        val emoji = "😀".repeat(QUERY_MAX_CHARS)
        val cappedEmoji = capQuery(emoji)
        check(cappedEmoji.length <= QUERY_MAX_CHARS) { "自检失败：emoji 裁剪后超限" }
        // 全串必须成对出现代理项（不能切坏 emoji）
        var i = 0
        var lone = false
        while (i < cappedEmoji.length) {
            val c = cappedEmoji[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= cappedEmoji.length || !Character.isLowSurrogate(cappedEmoji[i + 1])) { lone = true; break }
                i += 2
            } else if (Character.isLowSurrogate(c)) { lone = true; break }
            else i++
        }
        check(!lone) { "自检失败：capQuery 切坏了代理对" }
        // 409/429 是确定性拒绝，不能摘 tools 再撞一次
        check(!retryWithoutTools("409", """{"code":991210,"message":"operation_in_progress"}""")) {
            "自检失败：409/991210 不应再重试"
        }
        check(!retryWithoutTools("429", """{"code":991502,"error":{"reason":"solo_agent_parallel_limit"}}""")) {
            "自检失败：429/991502 不应再重试"
        }
        check(retryWithoutTools("400", "invalid tool_plus_setting")) { "自检失败：工具字段错误应允许摘掉重试" }

        // ---- remote/v1 并发闸门 / 991502 判定 ----
        val gate = Semaphore(QUEUE_LIMIT, true)
        check(gate.tryAcquire() && gate.tryAcquire()) { "自检失败：队列上限应允许 $QUEUE_LIMIT 个名额" }
        check(!gate.tryAcquire()) { "自检失败：超过上限的第 3 个名额不应直接拿到" }
        gate.release()
        check(gate.tryAcquire()) { "自检失败：释放名额后应能立即拿到" }
        gate.release(); gate.release()

        check(isParallelLimitError("""{"code":991502,"error":{"reason":"solo_agent_parallel_limit"}}""")) {
            "自检失败：应识别 991502 并发上限"
        }
        check(!isParallelLimitError("""{"code":991210,"message":"operation_in_progress"}""")) {
            "自检失败：991210 不是并发上限，不应归入 991502 重试"
        }
        // 已经取消的等待应立即返回 CANCELLED，不占着线程等满
        val busy = Semaphore(1, true)
        check(busy.tryAcquire()) { "自检失败：自检信号量初始化失败" }
        val cancelled = CancelSignal().also { it.cancel() }
        check(acquireQueueSlot(busy, cancelled, System.nanoTime() + TimeUnit.SECONDS.toNanos(1)) ==
            AcquireResult.CANCELLED) { "自检失败：取消后排队应立即返回 CANCELLED" }
        // 名额满了且未取消 → 到点返回 TIMEOUT
        check(acquireQueueSlot(busy, null, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(50)) ==
            AcquireResult.TIMEOUT) { "自检失败：排队超时应返回 TIMEOUT" }
        busy.release()

        check(accountKey(CN, "u1") != accountKey(INTL, "u1") &&
            accountKey(CN, "u1") != accountKey(CN, "u2")) {
            "自检失败：账号排队 key 必须按 host + uid 隔离"
        }
    }
}
