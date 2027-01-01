package com.example.traework2api

import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.BufferedReader
import java.io.StringReader
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.CRC32
import kotlin.concurrent.thread

/**
 * Trae 国内个人版原生 Agent V5（`/api/agent/v5/generate`）上游通道。
 *
 * 2026-12-26 真号实测结论：
 * - 个人非 SaaS 号原生 V5（agent_type=solo_agent_remote）可用，V3 补 Helios 后可作预输出兜底；
 *   2026-12-30 实测上游已拒绝 agent_type=solo_agent（403 4011/U002），默认改用 solo_agent_remote；
 * - 旧 `llm_utils_chat`（SOLO 直连）对个人号已持续返回 4011，本通道不回退旧直连；
 * - 工具采用官方 mouth 协议的 deferred 组合（DeferExecuteTool + ToolSearch），
 *   ToolSearch 在网关内部调 `/api/agent/v5/invoke` 闭环，绝不把内部工具名暴露给下游客户端；
 * - 取消只断本地连接不调 `/v5/stop`（`/v5/stop` 会永久废弃 context_id）；
 *   `5200000 context is busy` 短退避后仍占用或上下文失效码一律走全新上下文 + 内联对话记录重建。
 */
internal object TraeAgentV5Upstream {
    private const val TAG = "TraeAgentV5"
    private val HOST = TraeRegion.CN.agentHost
    private const val GENERATE_PATH = "/api/agent/v5/generate"
    private const val INVOKE_PATH = "/api/agent/v5/invoke"
    private const val UPLOAD_URL_PATH = "/api/ide/v1/get_resource_upload_url"
    private const val COMMIT_UPLOAD_PATH = "/api/ide/v1/commit_resource_upload_result"

    private const val IDE_VERSION = "3.4.44"
    private const val IDE_CODE = "20261222"
    private const val AGENT_TYPE = "solo_agent_remote"
    private const val AGENT_TYPE_LITE = "solo_agent_lite"
    private const val AGENT_TYPE_SOLO = "solo_agent"
    private const val MODE_TYPE = 2
    private const val MCP_SERVER = "local"
    private const val TOOL_PREFIX = "mcp_local_"
    private const val TOOL_SEARCH = "ToolSearch"
    private const val DEFER_TOOL = "DeferExecuteTool"
    private val MCP_RUNNERS = setOf("run_mcp", "mcp_run", "use_mcp_tool", "call_mcp_tool")

    private const val MAX_SESSIONS = 48
    private const val MAX_HISTORY_ITEMS = 40
    private const val MAX_HISTORY_CHARS = 120_000
    internal const val INPUT_TOKEN_BUDGET = 180_000
    internal const val EMERGENCY_INPUT_TOKEN_BUDGET = 100_000

    /** V5 可切换的 agent_type / mode_type 组合；默认先走已实测的 remote+2，遇参数拒绝再降级并记住胜出组合。 */
    internal data class V5Variant(val agentType: String, val modeType: Int) {
        val key: String get() = "$agentType|$modeType"
    }
    private val V5_DEFAULT_VARIANT = V5Variant(AGENT_TYPE, MODE_TYPE)
    private val V5_VARIANTS = listOf(
        V5_DEFAULT_VARIANT,
        V5Variant(AGENT_TYPE, 0),
        V5Variant(AGENT_TYPE_LITE, 0),
        V5Variant(AGENT_TYPE_SOLO, 0),
    )
    private val variantWinners = ConcurrentHashMap<String, String>()

    internal fun variantCacheKey(model: String, hasTools: Boolean): String = "$model|${if (hasTools) "t" else "n"}"

    internal fun variantOrder(cachedKey: String?): List<V5Variant> {
        val cached = V5_VARIANTS.firstOrNull { it.key == cachedKey } ?: return V5_VARIANTS
        return listOf(cached) + V5_VARIANTS.filter { it.key != cached.key }
    }
    private const val PROMPT_RESERVE_TOKENS = 512
    private const val MIN_FRESH_PROMPT_TOKENS = 256
    private const val OMITTED_NOTE = "[Earlier messages were omitted to fit the context window.]\n"
    private const val CUT_START_NOTE = "[The start of this message was omitted to fit the context window.]\n"
    private const val MAX_AUTO_ROUNDS = 6
    private const val MAX_EMPTY_REASKS = 3
    private const val MAX_IMAGE_COUNT = 4
    private const val MAX_IMAGE_BYTES = 8L * 1024L * 1024L
    private const val IMAGE_CACHE_SIZE = 64
    private const val COMPLETION_GRACE_MS = 3_500L

    private val RULE_HEADING = "\n\n[Tool use in this session]\n"
    private val RULE_BODY =
        "The tools of this session are loaded on demand: to use any tool you must call " +
            "ToolSearch first and then DeferExecuteTool, in exactly this form:\n" +
            "1. ToolSearch({\"tool_names\":[\"mcp_local_<ToolName>\"]})\n" +
            "2. DeferExecuteTool({\"toolName\":\"mcp_local_<ToolName>\",\"params\":{<arguments of the tool>}})\n" +
            "Example: to use the Read tool, call " +
            "ToolSearch({\"tool_names\":[\"mcp_local_Read\"]}) and then " +
            "DeferExecuteTool({\"toolName\":\"mcp_local_Read\",\"params\":{\"file_path\":\"src/app.py\"}}).\n" +
            "Never write a tool call as plain text, and never end your turn with only a " +
            "description of what you intend to do. If the task needs a tool, finish this " +
            "turn with the DeferExecuteTool call."
    internal val TOOL_RULE_FRESH = RULE_HEADING + "The text above is the conversation so far. Continue it as the assistant. " + RULE_BODY
    internal val TOOL_RULE_RESUME = RULE_HEADING + "This is an ongoing conversation; continue it as the assistant. " + RULE_BODY

    private val INPUT_USAGE_KEYS = setOf(
        "prompt_tokens", "input_tokens", "cache_creation_input_tokens", "cache_read_input_tokens", "prompt_cache_hit_tokens",
    )
    private val OUTPUT_USAGE_KEYS = setOf("completion_tokens", "output_tokens", "reasoning_tokens")
    private val THINK_PHASES = setOf("thinking", "reasoning", "thought", "analysis")

    // ==================== 工具与参数纯函数 ====================

    internal class ToolPack(
        val caps: JSONObject?,
        val backMap: Map<String, String>,
        val declared: Set<String>,
        val toolSig: String,
    )

    private fun safeToolName(orig: String, used: MutableSet<String>): String {
        var base = orig.replace(Regex("[^A-Za-z0-9_]"), "_").trim('_')
        if (base.isEmpty()) base = "tool"
        var candidate = base
        var n = 2
        while (candidate in used) candidate = "${base}_${n++}"
        used.add(candidate)
        return candidate
    }

    private fun toolParamsJson(fn: JSONObject): String {
        val raw: Any? = when {
            fn.opt("parameters") is JSONObject -> fn.optJSONObject("parameters")
            fn.opt("input_schema") is JSONObject -> fn.optJSONObject("input_schema")
            !fn.optString("parameters", "").trim().startsWith("{") -> {
                val s = fn.optString("input_schema", "")
                s.takeIf { it.trim().startsWith("{") }
            }
            else -> fn.optString("parameters", "")
        }
        val str = when (raw) {
            is JSONObject -> raw.toString()
            is String -> raw
            else -> return "{\"type\":\"object\",\"properties\":{}}"
        }
        val valid = runCatching { JSONObject(str) }.getOrNull() ?: return "{\"type\":\"object\",\"properties\":{}}"
        return valid.toString()
    }

    /** 构造 mouth deferred 工具挂载 caps；tool_choice=none 或无声明工具时不挂 capabilities。 */
    internal fun buildToolPack(prepared: JSONObject): ToolPack {
        val tools = prepared.optJSONArray("tools")
        val choice = prepared.opt("tool_choice")
        val noneChoice = (choice is String && choice == "none") ||
            (choice is JSONObject && choice.optString("type", "") == "none")
        val namedChoice: String? = when (choice) {
            is JSONObject -> choice.optJSONObject("function")?.optString("name")?.trim()?.takeIf { it.isNotEmpty() }
            else -> null
        }
        val back = LinkedHashMap<String, String>()
        val declared = LinkedHashSet<String>()
        val used = HashSet<String>()
        val names = JSONArray()
        val defs = JSONArray()
        if (!noneChoice && tools != null) {
            for (i in 0 until tools.length()) {
                val item = tools.optJSONObject(i) ?: continue
                val fn = item.optJSONObject("function") ?: item
                val orig = fn.optString("name", "").trim()
                if (orig.isEmpty() || orig == TOOL_SEARCH || orig == DEFER_TOOL) continue
                if (namedChoice != null && orig != namedChoice) continue
                val safe = safeToolName(orig, used)
                back["$TOOL_PREFIX$safe"] = orig
                back[safe] = orig
                back[orig] = orig
                back["client_$safe"] = orig
                declared.add(orig)
                names.put(safe)
                defs.put(JSONObject().put("name", safe).put("description", fn.optString("description", "")).put("input_schema", toolParamsJson(fn)))
            }
        }
        if (declared.isEmpty()) return ToolPack(null, emptyMap(), emptySet(), "none")
        val caps = JSONObject()
            .put("available_tool_list", JSONArray(listOf(DEFER_TOOL, TOOL_SEARCH)))
            .put("mcp_tool_names", JSONObject().put(MCP_SERVER, names))
            .put("mcp_tools", JSONArray().put(JSONObject()
                .put("server_name", MCP_SERVER).put("description", "trae-mouth client tools").put("tools", defs)))
            .put("sub_session_agents", JSONArray())
            .put("sub_session_agent_groups", JSONObject())
            .put("skills", JSONArray())
            .put("available_plugins", JSONArray())
            .put("connectors", JSONArray())
            .put("authorization_service_mode", "")
            .put("supports_server_skills", false)
            .put("mcp_folder_base_path", "")
        val sig = sha256Hex(declared.sorted().joinToString(",")).take(16)
        return ToolPack(caps, back, declared, sig)
    }

    private fun copyVal(v: Any?): Any = when (v) {
        null, JSONObject.NULL -> JSONObject.NULL
        is JSONObject -> JSONObject(v.toString())
        is JSONArray -> JSONArray(v.toString())
        is String, is Int, is Long, is Double, is Float, is Boolean -> v
        else -> v.toString()
    }

    /** mouth `_merge_json`：对象按 key 递归合并、数组按 index 合并、字符串叶子拼接、其余类型后者覆盖。 */
    internal fun mergeV5Json(acc: Any?, delta: Any?): Any {
        if (acc == null || acc == JSONObject.NULL) return copyVal(delta)
        if (delta == JSONObject.NULL || delta == null) return JSONObject.NULL
        if (acc is JSONObject && delta is JSONObject) {
            val keys = delta.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val dv = delta.opt(k)
                acc.put(k, if (acc.has(k) && !acc.isNull(k)) mergeV5Json(acc.opt(k), dv) else copyVal(dv))
            }
            return acc
        }
        if (acc is JSONArray && delta is JSONArray) {
            for (i in 0 until delta.length()) {
                if (i < acc.length()) acc.put(i, mergeV5Json(acc.opt(i), delta.get(i)))
                else acc.put(copyV5ValOrNull(delta.get(i)))
            }
            return acc
        }
        if (acc is String && delta is String) return if (delta.startsWith(acc)) delta else acc + delta
        return copyVal(delta)
    }

    private fun copyV5ValOrNull(v: Any?): Any = copyVal(v)

    private fun parseWholeJson(s: String): Any? {
        val t = JSONTokener(s)
        val v = try { t.nextValue() } catch (_: Exception) { return null }
        return try {
            if (t.nextClean() == 0.toChar()) v else null
        } catch (_: Exception) { null }
    }

    internal class V5Call(val id: String, val index: Int) {
        var name: String = ""
        var target: String = ""
        val argsObj = JSONObject()
        private val rawBuf = StringBuilder()
        var done: Boolean = false

        fun feedFrag(raw: Any?) {
            when (raw) {
                is JSONObject -> {
                    flushRaw()
                    mergeV5Json(argsObj, raw)
                }
                is String -> {
                    if (raw.isEmpty()) return
                    val obj = parseWholeJson(raw)
                    if (obj is JSONObject && rawBuf.isEmpty()) mergeV5Json(argsObj, obj)
                    else rawBuf.append(raw)
                }
                else -> Unit
            }
        }

        private fun flushRaw() {
            if (rawBuf.isEmpty()) return
            val joined = rawBuf.toString()
            rawBuf.setLength(0)
            val parsed = parseWholeJson(joined)
            if (parsed is JSONObject) mergeV5Json(argsObj, parsed)
            else if (parsed != null) mergeV5Json(argsObj, JSONObject().put("value", parsed))
        }

        fun isEmpty(): Boolean {
            flushRaw()
            return argsObj.length() == 0
        }

        fun finish(): JSONObject {
            flushRaw()
            return JSONObject(argsObj.toString())
        }
    }

    internal data class ExternalCall(val upstreamId: String, val name: String, val arguments: String, val v5ToolName: String)
    internal data class CallPlan(val external: List<ExternalCall>, val cloud: List<V5Call>, val unmapped: List<V5Call>)

    private fun jsonObjectString(v: Any?): String = when (v) {
        is JSONObject -> v.toString()
        is String -> {
            val t = v.trim()
            if (t.startsWith("{")) runCatching { JSONObject(t).toString() }.getOrDefault("{}") else "{}"
        }
        else -> "{}"
    }

    private fun firstPresent(vararg vals: Any?): Any? = vals.firstOrNull { it != null && it != JSONObject.NULL }

    private fun mapToolNameAndArgs(rawName: String, params: Any?, backMap: Map<String, String>): Pair<String, String> {
        if (rawName in MCP_RUNNERS) {
            val p = when (params) {
                is JSONObject -> params
                is String -> runCatching { JSONObject(params) }.getOrNull()
                else -> null
            }
            if (p != null) {
                var inner = p.optString("tool_name", "").ifEmpty { p.optString("name", "") }.trim()
                if (inner.startsWith(TOOL_PREFIX)) inner = inner.removePrefix(TOOL_PREFIX)
                val server = p.optString("server_name", "")
                if (inner.isNotEmpty() && (server.isEmpty() || server == MCP_SERVER || server == "client")) {
                    val mapped = backMap["$TOOL_PREFIX$inner"] ?: backMap[inner] ?: inner
                    return mapped to jsonObjectString(firstPresent(p.opt("args"), p.opt("arguments")))
                }
            }
            return "" to "{}"
        }
        val bare = rawName.removePrefix(TOOL_PREFIX).removePrefix("client_")
        val mapped = backMap[rawName] ?: backMap[bare] ?: ""
        return mapped to jsonObjectString(params)
    }

    /** 把一轮 V5 调用分为：客户端外部工具、云端内部工具（ToolSearch 等）、不可执行未声明工具。绝不外泄内部工具名。 */
    internal fun classifyCalls(calls: List<V5Call>, backMap: Map<String, String>, declared: Set<String>): CallPlan {
        val external = ArrayList<ExternalCall>()
        val cloud = ArrayList<V5Call>()
        val unmapped = ArrayList<V5Call>()
        for (c in calls.sortedBy { it.index }) {
            val a = c.finish()
            when {
                c.name == TOOL_SEARCH -> cloud.add(c)
                // 注意：run_mcp 等 runner 自身也可能带 target="harness"，必须先按名字识别 runner，不能先被 harness 分支吃掉。
                c.name in MCP_RUNNERS -> {
                    val (mapped, argsJ) = mapToolNameAndArgs(c.name, a, backMap)
                    if (mapped in declared) external.add(ExternalCall(c.id, mapped, argsJ, c.name))
                    else unmapped.add(c)
                }
                c.name == DEFER_TOOL || (c.target == "harness" &&
                    c.name !in backMap && !c.name.startsWith(TOOL_PREFIX) && !c.name.startsWith("client_")) -> {
                    val tn = a.optString("toolName", "").ifEmpty { a.optString("tool_name", "") }
                    val (mapped, argsJ) = mapToolNameAndArgs(tn, firstPresent(a.opt("params"), a.opt("arguments"), a.opt("args")), backMap)
                    if (mapped in declared) {
                        external.add(ExternalCall(c.id, mapped, argsJ, if (c.name == DEFER_TOOL) DEFER_TOOL else c.name))
                    } else unmapped.add(c)
                }
                c.name in backMap || c.name.startsWith(TOOL_PREFIX) || c.name.startsWith("client_") -> {
                    val (mapped, argsJ) = mapToolNameAndArgs(c.name, a, backMap)
                    if (mapped in declared) external.add(ExternalCall(c.id, mapped, argsJ, c.name))
                    else unmapped.add(c)
                }
                c.name in declared -> external.add(ExternalCall(c.id, c.name, jsonObjectString(a), c.name))
                c.target == "cloud" -> cloud.add(c)
                else -> unmapped.add(c)
            }
        }
        return CallPlan(external, cloud, unmapped)
    }

    // ==================== 消息链、内联对话记录与增量判定（纯函数） ====================

    internal fun messageText(content: Any?): String = when (content) {
        is String -> content
        is JSONObject -> content.optString("text", content.optString("text_content", ""))
        is JSONArray -> {
            val sb = StringBuilder()
            for (i in 0 until content.length()) {
                val item = content.opt(i)
                val t = when (item) {
                    is String -> item
                    is JSONObject -> if (item.optString("type", "text") in setOf("text", "input_text")) item.optString("text", item.optString("text_content", "")) else ""
                    else -> ""
                }
                if (t.isNotEmpty()) sb.append(t)
            }
            sb.toString()
        }
        else -> ""
    }

    private fun imageUrlsOf(content: Any?): List<String> {
        if (content !is JSONArray) return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until content.length()) {
            val item = content.optJSONObject(i) ?: continue
            val type = item.optString("type", "")
            if (type !in setOf("image_url", "image", "input_image")) continue
            val u = when (val iu = item.opt("image_url")) {
                is String -> iu
                is JSONObject -> iu.optString("url", "")
                else -> item.optString("url", item.optString("image_id", ""))
            }
            if (u.isNotBlank()) out.add(u.trim())
        }
        return out
    }

    private fun canonicalJson(v: Any?): String = when (v) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> v.keys().asSequence().toList().sorted().joinToString(",", "{", "}") { k ->
            JSONObject.quote(k) + ":" + canonicalJson(v.opt(k))
        }
        is JSONArray -> (0 until v.length()).joinToString(",", "[", "]") { canonicalJson(v.opt(it)) }
        is String -> JSONObject.quote(v)
        else -> v.toString()
    }

    private fun messageFingerprint(m: JSONObject): String {
        val tcs = JSONArray()
        val rawTcs = m.optJSONArray("tool_calls")
        if (rawTcs != null) {
            val list = ArrayList<String>()
            for (i in 0 until rawTcs.length()) {
                val tc = rawTcs.optJSONObject(i) ?: continue
                val fn = tc.optJSONObject("function") ?: tc.optJSONObject("function_call") ?: tc
                val args = fn.optString("arguments", fn.opt("parameters")?.toString() ?: "{}")
                val normArgs = (parseWholeJson(args) ?: args).let { canonicalJson(it) }
                list.add(tc.optString("id") + ":" + fn.optString("name") + ":" + normArgs)
            }
            list.sorted().forEach { tcs.put(it) }
        }
        val imgs = imageUrlsOf(m.opt("content")).sorted().joinToString(",") { sha256Hex(it).take(16) }
        val fp = m.optString("role") + "\u0001" + messageText(m.opt("content")) + "\u0001" + imgs +
            "\u0001" + tcs.toString() + "\u0001" + m.optString("tool_call_id")
        return sha256Hex(fp)
    }

    /** 累计前缀链哈希：chain[i] = sha256(chain[i-1] + fp(messages[i]))。任何一条历史改动都会让后续哈希全部变化。 */
    internal fun messageChain(messages: JSONArray): List<String> {
        val out = ArrayList<String>(messages.length())
        var prev = ""
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i)
            prev = sha256Hex(prev + "|" + (m?.let { messageFingerprint(it) } ?: "null"))
            out.add(prev)
        }
        return out
    }

    internal fun extractSystem(messages: JSONArray): String {
        val parts = ArrayList<String>()
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            if (m.optString("role") in setOf("system", "developer")) {
                val t = messageText(m.opt("content")).trim()
                if (t.isNotEmpty()) parts.add(t)
            }
        }
        return parts.joinToString("\n\n")
    }

    private fun textWithImagePlaceholder(m: JSONObject): String {
        val base = messageText(m.opt("content"))
        val imgs = imageUrlsOf(m.opt("content"))
        return if (imgs.isEmpty()) base else (if (base.isNotEmpty()) "$base " else "") + "[图片]"
    }

    internal fun buildTranscript(messages: JSONArray): String {
        val sb = StringBuilder("## Conversation Transcript\n")
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            when (m.optString("role")) {
                "user" -> sb.append("User: ").append(textWithImagePlaceholder(m)).append('\n')
                "assistant" -> {
                    val t = messageText(m.opt("content"))
                    if (t.isNotEmpty()) sb.append("Assistant: ").append(t).append('\n')
                    val tcs = m.optJSONArray("tool_calls")
                    if (tcs != null && tcs.length() > 0) {
                        sb.append("[assistant tool calls]\n")
                        for (j in 0 until tcs.length()) {
                            val tc = tcs.optJSONObject(j) ?: continue
                            val fn = tc.optJSONObject("function") ?: tc
                            sb.append(fn.optString("name")).append('(').append(fn.optString("arguments", "{}")).append(")\n")
                        }
                    }
                }
                "tool" -> sb.append("Tool result(").append(m.optString("tool_call_id")).append("): ")
                    .append(messageText(m.opt("content"))).append('\n')
            }
        }
        sb.append('\n')
        return sb.toString()
    }

    /**
     * 保守 token 估算：中文等 CJK 字符按 1 码点 ≈ 1 token，其余 BMP 字符按 0.4 token/字，
     * 非 BMP 码点（emoji / 扩展 B）按 1 token。旧口径 0.25/字 对英文、代码、工具输出实测偏低（约 0.36 token/字），
     * 会低估长会话而撞 4026/U001。
     */
    internal fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        var cost = 0.0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            cost += when {
                isCjkChar(cp) -> 1.0
                cp >= 0x10000 -> 1.0
                else -> 0.4
            }
            i += Character.charCount(cp)
        }
        return kotlin.math.ceil(cost).toInt()
    }

    private fun isCjkChar(code: Int): Boolean =
        (code in 0x2E80..0x9FFF) || (code in 0xF900..0xFAFF) ||
            (code in 0xFE30..0xFE4F) || (code in 0xFF00..0xFFEF) ||
            (code in 0x20000..0x2FA1F)

    /** 按 token 预算保留文本尾部（按码点回退，不会截断代理对）。 */
    internal fun tailByTokens(text: String, budgetTokens: Int): String {
        if (budgetTokens <= 0) return ""
        var at = text.length
        var left = budgetTokens.toDouble()
        while (at > 0) {
            val cp = text.codePointBefore(at)
            val cost = when {
                isCjkChar(cp) -> 1.0
                cp >= 0x10000 -> 1.0
                else -> 0.4
            }
            if (left - cost < 0.0) break
            left -= cost
            at -= Character.charCount(cp)
        }
        return text.substring(at)
    }

    /**
     * 把内联对话记录裁进 token 预算：先按完整对话轮次从最旧开始丢，保留最新轮；
     * 只剩一轮仍超预算时保留尾部并明确告知模型前文被省略，绝不从半句中间偷偷硬切。
     */
    internal fun fitTranscript(messages: JSONArray, budgetTokens: Int): String {
        val all = buildTranscript(messages)
        if (estimateTokens(all) <= budgetTokens) return all
        val groups = ArrayList<JSONArray>()
        var cur = JSONArray()
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            val role = m.optString("role")
            if (role == "system" || role == "developer") continue
            if (role == "user" && cur.length() > 0) { groups.add(cur); cur = JSONArray() }
            cur.put(m)
        }
        if (cur.length() > 0) groups.add(cur)
        if (groups.isEmpty()) return tailWithCutNote(all, budgetTokens)

        fun render(from: Int): String {
            val arr = JSONArray()
            for (gi in from until groups.size) {
                val g = groups[gi]
                for (j in 0 until g.length()) arr.put(g.optJSONObject(j))
            }
            val body = buildTranscript(arr)
            return if (from > 0) OMITTED_NOTE + body else body
        }

        var start = 0
        var out = render(0)
        while (start < groups.size - 1 && estimateTokens(out) > budgetTokens) {
            start++
            out = render(start)
        }
        return if (estimateTokens(out) <= budgetTokens) out else tailWithCutNote(out, budgetTokens)
    }

    private fun tailWithCutNote(text: String, budgetTokens: Int): String {
        val room = budgetTokens - estimateTokens(CUT_START_NOTE)
        if (room <= 0) return ""
        return CUT_START_NOTE + tailByTokens(text, room)
    }

    /** 组装 V5 fresh 提示词；固定部分（系统规则、工具定义、工具指令）本身超预算时返回 null 预判失败。 */
    internal fun buildFreshPrompt(
        messages: JSONArray,
        lastUserText: String,
        sysText: String,
        caps: JSONObject?,
        toolRule: String,
        suffix: String,
        inputBudget: Int,
    ): String? {
        val fixed = estimateTokens(sysText) + estimateTokens(caps?.toString().orEmpty()) +
            estimateTokens(toolRule) + estimateTokens(suffix) + PROMPT_RESERVE_TOKENS
        val available = inputBudget - fixed
        if (available < MIN_FRESH_PROMPT_TOKENS) return null
        val lastCost = estimateTokens(lastUserText)
        val appendAsk = if (lastUserText.isNotEmpty() && lastCost <= available / 3) lastUserText else ""
        val transcriptBudget = (available - estimateTokens(appendAsk)).coerceAtLeast(MIN_FRESH_PROMPT_TOKENS)
        val transcript = fitTranscript(messages, transcriptBudget)
        return transcript + appendAsk + toolRule + suffix
    }

    internal data class PlanSnap(val lastMsgCount: Int, val lastChainHash: String, val pendingIds: Set<String>)
    internal data class V5Plan(val kind: String, val tailStart: Int, val toolIndices: List<Int>) {
        companion object {
            const val FRESH = "fresh"
            const val USER = "user"
            const val TOOLS = "tools"
        }
    }

    private fun toolCallIdsOf(m: JSONObject): List<String> {
        val tcs = m.optJSONArray("tool_calls") ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until tcs.length()) {
            val id = tcs.optJSONObject(i)?.optString("id", "").orEmpty()
            if (id.isNotEmpty()) out.add(id)
        }
        return out
    }

    /** 判断能否在同一 context_id 上增量续接；不满足时统一回 FRESH 走内联对话记录重建（不会丢记忆）。 */
    internal fun planV5Request(messages: JSONArray, chain: List<String>, s: PlanSnap?): V5Plan {
        val fresh = V5Plan(V5Plan.FRESH, 0, emptyList())
        if (s == null || s.lastMsgCount <= 0 || s.lastMsgCount > messages.length()) return fresh
        if (chain.getOrNull(s.lastMsgCount - 1) != s.lastChainHash) return fresh
        var i = s.lastMsgCount
        while (i < messages.length()) {
            val m = messages.optJSONObject(i) ?: return fresh
            if (m.optString("role") != "assistant") break
            val ids = toolCallIdsOf(m)
            if (ids.isNotEmpty() && !s.pendingIds.containsAll(ids)) return fresh
            i++
        }
        if (i >= messages.length()) return fresh
        val role = messages.optJSONObject(i)?.optString("role") ?: return fresh
        if (role == "tool") {
            val idxs = ArrayList<Int>()
            val ids = HashSet<String>()
            var j = i
            while (j < messages.length() && messages.optJSONObject(j)?.optString("role") == "tool") {
                idxs.add(j)
                ids.add(messages.optJSONObject(j)?.optString("tool_call_id", "").orEmpty())
                j++
            }
            if (j == messages.length() && s.pendingIds.isNotEmpty() && ids == s.pendingIds) {
                return V5Plan(V5Plan.TOOLS, i, idxs)
            }
            return fresh
        }
        if (role == "user") {
            var j = i
            while (j < messages.length()) {
                if (messages.optJSONObject(j)?.optString("role") != "user") return fresh
                j++
            }
            return V5Plan(V5Plan.USER, i, emptyList())
        }
        return fresh
    }

    // ==================== 图片（data URL 解析 + 三步上传） ====================

    internal class ImageData(val mime: String, val ext: String, val bytes: ByteArray)

    /** 仅接受 data:image/(png|jpeg|jpg|webp|gif);base64,... 且解码后不超过上限；远程 http(s) 明确拒绝。 */
    internal fun parseDataImage(url: String): ImageData? {
        val u = url.trim()
        if (!u.startsWith("data:image/", ignoreCase = true)) return null
        val comma = u.indexOf(',')
        if (comma < 0) return null
        val header = u.substring(5, comma).lowercase(Locale.US)
        val parts = header.split(';')
        val mime = parts.firstOrNull().orEmpty()
        if ("base64" !in parts || mime !in setOf("image/png", "image/jpeg", "image/jpg", "image/webp", "image/gif")) return null
        val ext = when (mime) {
            "image/jpeg", "image/jpg" -> "jpeg"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            else -> "png"
        }
        val bytes = runCatching { Base64.decode(u.substring(comma + 1).trim(), Base64.DEFAULT) }.getOrNull() ?: return null
        if (bytes.isEmpty() || bytes.size > MAX_IMAGE_BYTES) return null
        return ImageData(mime, ext, bytes)
    }

    internal fun imageSizeError(size: Long): String? =
        if (size <= 0L || size > MAX_IMAGE_BYTES) "agent:image_too_large" else null

    /** 校验本轮实际要发送的图片 URL：远程 URL/格式非法/超张数/超大小明确报错，绝不静默丢图。 */
    internal fun imageUrlsError(urls: List<String>): String? {
        if (urls.size > MAX_IMAGE_COUNT) return "agent:image_too_many"
        for (u in urls) {
            if (u.startsWith("http://", true) || u.startsWith("https://", true)) return "agent:image_remote"
            val img = parseDataImage(u) ?: return "agent:image_invalid"
            imageSizeError(img.bytes.size.toLong())?.let { return it }
        }
        return null
    }

    private fun currentTurnImageUrls(messages: JSONArray, mode: String, tailStart: Int): List<String> {
        if (mode == V5Plan.TOOLS) return emptyList()
        if (mode == V5Plan.USER) {
            val out = ArrayList<String>()
            for (i in tailStart until messages.length()) {
                val m = messages.optJSONObject(i) ?: continue
                out.addAll(imageUrlsOf(m.opt("content")))
            }
            return out
        }
        // FRESH：只附当前最后一轮 user 消息的图片，历史旧图在 transcript 中以 [图片] 占位。
        var lastUser = -1
        for (i in 0 until messages.length()) {
            if (messages.optJSONObject(i)?.optString("role") == "user") lastUser = i
        }
        if (lastUser < 0) return emptyList()
        val out = ArrayList<String>()
        var i = lastUser
        while (i < messages.length() && messages.optJSONObject(i)?.optString("role") == "user") {
            out.addAll(imageUrlsOf(messages.optJSONObject(i)?.opt("content")))
            i++
        }
        return out
    }

    internal fun crc32Hex(bytes: ByteArray): String {
        val crc = CRC32().apply { update(bytes) }.value
        return String.format(Locale.US, "%08x", crc)
    }

    private val imageCacheLock = Any()
    private val imageCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {}

    private fun imageCacheGet(key: String): String? = synchronized(imageCacheLock) { imageCache[key] }
    private fun imageCachePut(key: String, value: String) = synchronized(imageCacheLock) {
        imageCache[key] = value
        while (imageCache.size > IMAGE_CACHE_SIZE) {
            val eldest = imageCache.entries.iterator()
            if (eldest.hasNext()) { eldest.next(); eldest.remove() } else break
        }
    }

    private fun baseIdentityHeaders(b: Request.Builder, token: String, uid: String, ua: String): Request.Builder = b
        .header("Authorization", "Cloud-IDE-JWT $token")
        .header("X-Cloudide-Token", token)
        .header("X-Ide-Token", token)
        .header("X-Uid", uid)
        .header("X-Device-Id", TraeUpstream.deviceIdFor(uid))
        .header("X-Machine-Id", TraeAgentV3Upstream.machineIdFor(uid))
        .header("X-App-Id", TraeUpstream.APP_ID)
        .header("App-Version", IDE_VERSION)
        .header("X-App-Version", IDE_VERSION)
        .header("X-Ide-Version", IDE_VERSION)
        .header("X-Ide-Version-Code", IDE_CODE)
        .header("X-App-Version-Code", IDE_CODE)
        .header("X-Ide-Version-Type", "stable")
        .header("X-Device-Type", "windows")
        .header("X-OS-Version", "Windows 11 Pro")
        .header("X-Device-Brand", "83DG")
        .header("Request-Traffic-Type", "prod")
        .header("User-Agent", ua)

    /** A3/A4 实测 200 的 V5 加密请求构造（自带必带的 X-Request-Id / X-Trae-Request-Id）。 */
    internal fun buildV5Request(path: String, body: JSONObject, token: String, uid: String, sse: Boolean = true): Request {
        val accept = if (sse) "text/event-stream" else "application/json, text/event-stream"
        val b = baseIdentityHeaders(Request.Builder().url("$HOST$path"), token, uid, "TraeClient/TTNet")
            .header("X-Plugin-Channel", "stable_cn")
            .header("Package-Type", "stable_cn")
            .header("X-User-Region", "CN")
            .header("X-Ide-Function", "chat_v3")
            .header("X-Harness", "1")
            .header("X-Agent-Host-Type", "0")
            .header("X-Lgw-Req-Sdk-Type", "3")
            .header("X-Bridge-Transport", "http")
            .header("X-Lscbd-Aid", "787976")
            .header("X-Lscbd-Platform", "windows")
            .header("X-Ss-Dp", "787976")
            .header("X-Ahanet-Timeout", "86400")
            .header("Content-Type", "application/json")
            .header("Accept", accept)
            .header("X-Request-Id", UUID.randomUUID().toString())
            .header("X-Trae-Request-Id", UUID.randomUUID().toString())
            .header("X-Custom-Trace-Id", UUID.randomUUID().toString().replace("-", ""))
        val s = TraeAgentV3Upstream.seal(body.toString())
        return b.header("X-Request-Pin", s.pin)
            .header("X-Requested-At", s.at)
            .header("X-Requested-At-Ms", System.currentTimeMillis().toString())
            .post(s.body.toRequestBody("application/json".toMediaType()))
            .build()
    }

    private fun doCall(client: OkHttpClient, req: Request, cancel: CancelSignal?): okhttp3.Response {
        val call = client.newCall(req)
        cancel?.register(call)
        try {
            return call.execute()
        } catch (e: Exception) {
            cancel?.unregister(call)
            throw e
        }
    }

    private fun uploadImage(client: OkHttpClient, token: String, uid: String, img: ImageData, cancel: CancelSignal?): String? {
        val w: Int
        val h: Int
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeByteArray(img.bytes, 0, img.bytes.size, opts) }
        w = opts.outWidth.takeIf { it > 0 } ?: 64
        h = opts.outHeight.takeIf { it > 0 } ?: 64

        val target = UUID.randomUUID().toString().replace("-", "") + "_${w}x${h}.trae"
        val upBody = JSONObject().put("targets", JSONArray().put(target)).put("biz_type", "image")
            .put("scale_param", JSONObject().put("width", w).put("height", h))
        val upReq = baseIdentityHeaders(Request.Builder(), token, uid, "Trae/$IDE_VERSION")
            .url("$HOST$UPLOAD_URL_PATH")
            .header("X-Ide-Function", "chat_v3")
            .header("X-Request-Id", UUID.randomUUID().toString())
            .header("X-Trae-Request-Id", UUID.randomUUID().toString())
            .header("Content-Type", "application/json")
            .post(upBody.toString().toRequestBody("application/json".toMediaType())).build()

        val resp = try { doCall(client, upReq, cancel) } catch (e: Exception) {
            return null
        }
        var upJson: JSONObject? = null
        resp.use { r ->
            if (!r.isSuccessful || cancel?.isCancelled == true) return null
            upJson = runCatching { JSONObject(r.body?.string().orEmpty()) }.getOrNull()
        }
        val j = upJson ?: return null
        val info = j.optJSONArray("store_infos")?.optJSONObject(0) ?: return null
        val host = j.optJSONArray("upload_hosts")?.optString(0).orEmpty()
        val storeUri = info.optString("store_uri", "")
        if (host.isEmpty() || storeUri.isEmpty()) return null

        val putReq = Request.Builder().url("https://$host/${storeUri.trimStart('/')}")
            .header("Content-Type", img.mime)
            .header("Authorization", info.optString("auth", ""))
            .header("Content-CRC32", crc32Hex(img.bytes))
            .put(img.bytes.toRequestBody(img.mime.toMediaType())).build()
        try {
            doCall(client, putReq, cancel).use { pr ->
                if (!pr.isSuccessful) return null
            }
        } catch (_: Exception) {
            return null
        }

        val sessionKey = j.optString("session_key", "")
        if (sessionKey.isNotEmpty()) {
            val commitBody = JSONObject().put("oids", JSONArray().put(storeUri))
                .put("success_oids", JSONArray().put(storeUri))
                .put("session_key", sessionKey).put("biz_type", "image")
            val cReq = upReq.newBuilder()
                .url("$HOST$COMMIT_UPLOAD_PATH")
                .post(commitBody.toString().toRequestBody("application/json".toMediaType())).build()
            // commit 失败不影响 store_uri 引用（官方/mouth 与 A4 实测结论），忽略结果。
            runCatching { doCall(client, cReq, cancel).use { _ -> } }
        }
        return info.optString("override_resource_id", "").ifEmpty {
            j.optString("override_resource_id", "").ifEmpty { storeUri }
        }
    }

    private fun resolveImageIds(client: OkHttpClient, token: String, uid: String, urls: List<String>, cancel: CancelSignal?): Pair<List<String>, String?> {
        if (urls.isEmpty()) return emptyList<String>() to null
        if (urls.size > MAX_IMAGE_COUNT) return emptyList<String>() to "agent:image_too_many"
        val ids = ArrayList<String>(urls.size)
        for (u in urls) {
            if (cancel?.isCancelled == true) return emptyList<String>() to "cancelled"
            val img = parseDataImage(u) ?: return emptyList<String>() to "agent:image_invalid"
            imageSizeError(img.bytes.size.toLong())?.let { return emptyList<String>() to it }
            val key = "$uid:${sha256Hex(img.bytes)}"
            var id = imageCacheGet(key)
            if (id.isNullOrEmpty()) {
                id = try {
                    uploadImage(client, token, uid, img, cancel)
                } catch (e: Exception) {
                    if (cancel?.isCancelled == true) return emptyList<String>() to "cancelled"
                    null
                } ?: return emptyList<String>() to "agent:image_upload"
                imageCachePut(key, id)
            }
            ids.add(id)
        }
        return ids to null
    }

    // ==================== 会话与历史状态 ====================

    /** 按 `replaces_history_ids` 删除旧条目并 upsert `history`；有界裁剪保护手机内存。 */
    internal class V5Hist {
        val ids = ArrayList<String>()
        val histories = LinkedHashMap<String, JSONObject>()

        fun applyFrame(obj: JSONObject) {
            val rep = obj.optJSONArray("replaces_history_ids")
            if (rep != null && rep.length() > 0) {
                val drop = HashSet<String>()
                for (i in 0 until rep.length()) {
                    val s = rep.optString(i)
                    if (s.isNotEmpty()) drop.add(s)
                }
                if (drop.isNotEmpty()) {
                    ids.removeAll { it in drop }
                    val it = histories.keys.iterator()
                    while (it.hasNext()) if (it.next() in drop) it.remove()
                }
            }
            val h = obj.optJSONObject("history") ?: run { trim(); return }
            val hid = h.optString("history_id", "")
            if (hid.isNotEmpty()) {
                if (hid !in ids) ids.add(hid)
                histories[hid] = JSONObject(h.toString())
            }
            trim()
        }

        private fun trim() {
            while (ids.size > MAX_HISTORY_ITEMS) {
                val old = ids.removeAt(0)
                histories.remove(old)
            }
            while (historiesSize() > MAX_HISTORY_CHARS && ids.isNotEmpty()) {
                val old = ids.removeAt(0)
                histories.remove(old)
            }
            val extraKeys = histories.keys.filter { it !in ids }
            for (k in extraKeys) histories.remove(k)
        }

        private fun historiesSize(): Int = histories.values.sumOf { it.length() * 2 + 64 }

        fun clear() {
            ids.clear()
            histories.clear()
        }

        fun idsJson(): JSONArray {
            val a = JSONArray()
            for (s in ids) a.put(s)
            return a
        }

        fun historiesJson(): JSONArray {
            val a = JSONArray()
            for (s in ids) histories[s]?.let { a.put(JSONObject(it.toString())) }
            return a
        }
    }

    private class Session(val uid: String, val model: String, val convKey: String, val toolSig: String) {
        val cacheKey: String = UUID.randomUUID().toString()
        var contextId: String = ""
        var conversationId: String = newHex(12)
        var agentRunId: String = UUID.randomUUID().toString()
        var userMessageId: String = "m_" + newHex(8)
        val hist = V5Hist()
        var lastMsgCount: Int = -1
        var lastChainHash: String = ""
        val pendingExternal = LinkedHashMap<String, String>()
        val autoResults = ArrayList<JSONObject>()
        val lock = ReentrantLock()
        @Volatile var lastUsedAt: Long = System.currentTimeMillis()

        fun newIds() {
            conversationId = newHex(12)
            agentRunId = UUID.randomUUID().toString()
            userMessageId = "m_" + newHex(8)
        }

        fun resetContext() {
            contextId = ""
            newIds()
            hist.clear()
            pendingExternal.clear()
            autoResults.clear()
            lastMsgCount = -1
            lastChainHash = ""
        }

        fun snapshot(): PlanSnap = PlanSnap(lastMsgCount, lastChainHash, pendingExternal.keys.toSet())
    }

    private val sessionsLock = Any()
    private val sessions = LinkedHashMap<String, Session>(32, 0.75f, true)

    private fun newHex(bytes: Int): String {
        val b = ByteArray(bytes).also { java.security.SecureRandom().nextBytes(it) }
        return b.joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xff) }
    }

    private fun sha256Hex(s: String): String = sha256Hex(s.toByteArray(Charsets.UTF_8))
    private fun sha256Hex(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xff) }

    private fun findSession(
        uid: String, model: String, convKey: String, toolSig: String,
        messages: JSONArray, chain: List<String>,
    ): Session? {
        synchronized(sessionsLock) {
            val now = System.currentTimeMillis()
            var best: Session? = null
            var bestScore = -1L
            for (s in sessions.values) {
                if (s.uid != uid || s.model != model || s.toolSig != toolSig) continue
                if (convKey.isNotEmpty() && s.convKey != convKey) continue
                val plan = planV5Request(messages, chain, s.snapshot())
                val score: Long = when (plan.kind) {
                    V5Plan.TOOLS -> 3_000_000_000L + s.lastMsgCount
                    V5Plan.USER -> 2_000_000_000L + s.lastMsgCount
                    else -> (now - s.lastUsedAt).coerceIn(0L, 3_600_000L) + (s.contextId.isNotEmpty()).let { if (it) 1L else 0L } - 1_000_000_000L
                }
                // FRESH 分支只在 convKey 显式匹配时复用同 session 外壳（其实现会重建上下文）
                val effScore = if (plan.kind == V5Plan.FRESH) {
                    if (convKey.isNotEmpty() && s.convKey == convKey) s.lastUsedAt else Long.MIN_VALUE
                } else score
                if (effScore != Long.MIN_VALUE && effScore > bestScore) { bestScore = effScore; best = s }
            }
            return best
        }
    }

    private fun storeSession(s: Session) = synchronized(sessionsLock) {
        sessions[s.cacheKey] = s
        while (sessions.size > MAX_SESSIONS) {
            val it = sessions.entries.iterator()
            if (it.hasNext()) { it.next(); it.remove() } else break
        }
    }

    // ==================== 请求体构造（A3/A4 实测 200 结构） ====================

    private fun textOrImageMessages(text: String, imageIds: List<String>): JSONArray {
        val arr = JSONArray()
        arr.put(JSONObject().put("type", "text").put("text_content", text))
        for (id in imageIds) arr.put(JSONObject().put("type", "image").put("image_id", id))
        return arr
    }

    internal fun buildV5Fresh(
        model: String, promptText: String, imageIds: List<String>, caps: JSONObject?, sysText: String,
        conv: String, umId: String, arId: String,
        agentType: String = AGENT_TYPE, modeType: Int = MODE_TYPE,
    ): JSONObject {
        val agent = JSONObject().put("agent_type", agentType).put("config_name", model)
            .put("model_name", model).put("mode_type", modeType)
        val rc = JSONObject().put("agent", agent)
        if (caps != null) rc.put("capabilities", caps)
        if (sysText.isNotBlank()) {
            rc.put("base_render_context", JSONObject().put("raw_rules", JSONArray().put(JSONObject()
                .put("file_path", "SYSTEM_INSTRUCTIONS.md").put("content", sysText).put("rule_type", "always_apply"))))
        }
        return JSONObject()
            .put("history_id_list", JSONArray())
            .put("input", JSONObject().put("user_message", JSONObject().put("messages", textOrImageMessages(promptText, imageIds))))
            .put("turn", JSONObject().put("user_message_id", umId).put("conversation_id", conv)
                .put("agent_run_id", arId).put("session_id", conv))
            .put("run_context", rc)
            .put("output_length_recovery_supported", true)
            .put("after_compaction", true)
    }

    internal fun buildV5Cont(
        contextId: String, hist: V5Hist, umId: String, conv: String, arId: String,
        prompt: String? = null, imageIds: List<String> = emptyList(), toolResults: JSONArray? = null,
    ): JSONObject {
        val input = JSONObject()
        if (prompt != null) input.put("user_message", JSONObject().put("messages", textOrImageMessages(prompt, imageIds)))
        else if (toolResults != null) input.put("tool_results", JSONObject().put("results", toolResults))
        val b = JSONObject()
            .put("context_id", contextId)
            .put("history_id_list", hist.idsJson())
            .put("input", input)
            .put("turn", JSONObject().put("user_message_id", umId).put("conversation_id", conv)
                .put("agent_run_id", arId).put("session_id", conv))
            .put("output_length_recovery_supported", true)
            .put("after_compaction", true)
        if (hist.histories.isNotEmpty()) b.put("histories", hist.historiesJson())
        return b
    }

    internal fun toolResultEntry(callId: String, toolName: String, content: String, isError: Boolean = false): JSONObject {
        val o = JSONObject()
            .put("tool_call_id", callId).put("tool_name", toolName)
            .put("status", if (isError) "error" else "success")
            .put("content", content).put("is_truncated", false)
        if (isError) o.put("error_message", content.take(300))
        return o
    }

    internal fun retryRule(rejectedTools: List<String>): String {
        val names = rejectedTools.filter { it.isNotBlank() }.toSet().sorted()
        if (names.isEmpty()) return ""
        return "\n\n[Tool calls rejected]\nYour previous turn called these tools directly by name and every call " +
            "was rejected, so nothing was executed: " + names.joinToString(", ") +
            ". In this session a tool can only be used through two tool calls: first " +
            "ToolSearch with {\"tool_names\":[\"mcp_local_<ToolName>\"]}, then " +
            "DeferExecuteTool with {\"toolName\":\"mcp_local_<ToolName>\",\"params\":{<arguments>}}. " +
            "Issue those two tool calls now; do not call a tool by its bare name."
    }

    /** 只思考无正文/工具调用时的同上下文补问提示（不写入客户端消息）。 */
    internal fun emptyTurnReaskPrompt(hasTools: Boolean): String =
        if (hasTools) {
            "Your last turn produced only internal reasoning and no visible answer or tool call. " +
                "Continue the same task now. If a tool is needed, do not call it by its bare name: " +
                "first call ToolSearch with {\"tool_names\":[\"mcp_local_<ToolName>\"]}, then call " +
                "DeferExecuteTool with {\"toolName\":\"mcp_local_<ToolName>\",\"params\":{<arguments>}}. " +
                "Otherwise answer the user directly. " +
                "Do not end the turn with only a description of what you intend to do."
        } else {
            "Your last turn produced only internal reasoning and no visible answer. " +
                "Continue and give the final answer to the user's request directly now."
        }

    /** 纯思考空回合判定：已出现 reasoning、无可见正文/工具调用、且还有补问次数。 */
    internal fun shouldReaskEmptyTurn(
        reasoningSeen: Boolean, emittedText: Long, hasCalls: Boolean, rawFinish: String, attempts: Int,
    ): Boolean = reasoningSeen && emittedText == 0L && !hasCalls && rawFinish != "length" && attempts < MAX_EMPTY_REASKS

    // ==================== 流消费（纯读循环 + OkHttp 包装） ====================

    internal class RoundData {
        var contextId: String = ""
        var finishReason: String = ""
        var compStatus: String = ""
        var completionSeen: Boolean = false
        var doneSeen: Boolean = false
        var textChars: Int = 0
        var reasoningChars: Int = 0
        var errCode: String? = null
        var recoveryAction: String = ""
        var ioError: String? = null
        val calls = LinkedHashMap<String, V5Call>()
        val rejectedTools = ArrayList<String>()
        var usage: JSONObject? = null
    }

    internal fun mergeRoundUsage(total: JSONObject, round: JSONObject?) {
        if (round == null) return
        val input = JSONObject()
        val output = JSONObject()
        for (k in round.keys()) {
            val v = round.opt(k)
            if (v !is Number) continue
            when {
                k in INPUT_USAGE_KEYS -> input.put(k, v.toLong())
                k in OUTPUT_USAGE_KEYS -> output.put(k, v.toLong())
            }
        }
        // 单轮内已按 input max/output sum 合并；跨 generate 轮同样 input max / output sum。
        val inputMax = JSONObject()
        for (k in input.keys()) inputMax.put(k, maxOf(total.optLong(k, 0L), input.optLong(k)))
        for (k in inputMax.keys()) total.put(k, inputMax.optLong(k))
        for (k in output.keys()) total.put(k, total.optLong(k, 0L) + output.optLong(k))
        if (total.has("prompt_tokens") || total.has("completion_tokens")) {
            total.put("total_tokens", total.optLong("prompt_tokens", 0L) + total.optLong("completion_tokens", 0L))
        }
    }

    private fun mergeSingleRoundUsage(acc: JSONObject, u: JSONObject) {
        for (k in u.keys()) {
            val v = u.opt(k)
            if (v is Number) {
                if (k in INPUT_USAGE_KEYS) acc.put(k, maxOf(acc.optLong(k, 0L), v.toLong()))
                else if (k in OUTPUT_USAGE_KEYS) acc.put(k, acc.optLong(k, 0L) + v.toLong())
                else acc.put(k, v.toLong())
            }
        }
    }

    private fun normalizeFinish(raw: String): String = when (raw.trim().lowercase(Locale.US)) {
        "end_turn", "stop" -> "stop"
        "tool_use", "tool_calls" -> "tool_calls"
        "max_tokens", "length" -> "length"
        "content_filter" -> "content_filter"
        else -> raw.trim().ifEmpty { "stop" }
    }

    private fun errorCodeOf(o: JSONObject): String {
        val code = TraeAgentV3Upstream.classifyHttpError(200, o.toString())
        val msg = o.optString("message", o.optJSONObject("error")?.optString("message", "") ?: "")
        if (msg.contains("context is busy", true)) return "agent:5200000"
        if (msg.contains("context is unavailable", true)) return "agent:5100010"
        if (msg.contains("context scope", true)) return "agent:5100013"
        if (msg.contains("missing_history", true) || o.optString("event", "") == "missing_history") return "agent:missing_history"
        if (msg.contains("compaction_required", true)) return "agent:compaction_required"
        if (msg.contains("U001", true) || msg.contains("context_length_exceeded", true)) return "agent:context_too_long"
        return code
    }

    private fun hasParentAgentRun(o: JSONObject): Boolean {
        val v = o.opt("parent_agent_run_id") ?: return false
        if (v == JSONObject.NULL) return false
        return v.toString().isNotBlank()
    }

    /** 纯 SSE 读循环（不依赖 socket/timer，selfCheck 可用 StringReader 直接测）：收到 request_completion 后继续读到 done/[DONE]/EOF。 */
    internal fun readV5Events(
        reader: BufferedReader,
        cancel: () -> Boolean,
        onFirstEvent: () -> Unit,
        onQueue: (Int) -> Unit,
        onQueueEnd: () -> Unit,
        onDelta: (JSONObject) -> Unit,
        onHistory: (JSONObject) -> Unit,
        onActivity: () -> Unit = {},
        onProgress: () -> Unit = {},
        onCompletion: () -> Unit = {},
    ): RoundData {
        val r = RoundData()
        var event = ""
        val data = StringBuilder()
        var firstSeen = false
        var inQueue = false
        val roundUsage = JSONObject()
        val compAt = AtomicLong(0L)

        fun markFirst() {
            if (!firstSeen) { firstSeen = true; onFirstEvent() }
        }
        fun endQueue() {
            if (inQueue) { inQueue = false; onQueueEnd() }
        }

        fun dispatch(evName: String, raw: String) {
            if (raw.isBlank() || r.errCode != null) return
            val o = runCatching { JSONTokener(raw).nextValue() as? JSONObject }.getOrNull() ?: return
            // 子智能体事件（带非空 parent_agent_run_id）不转发给父级：子任务正文/工具调用/用量/结束事件会污染父级结果。
            if (hasParentAgentRun(o)) return
            val name = evName.ifEmpty { o.optString("event", o.optString("type", "")) }
            if (o.optString("context_id", "").isNotEmpty()) r.contextId = o.optString("context_id")
            if (name == "error" || (evName.isEmpty() && o.has("code") && !o.has("delta") && !o.has("text") && o.opt("code")?.toString()?.toIntOrNull() != 0)) {
                r.errCode = errorCodeOf(o)
                r.recoveryAction = o.optString("recovery_action", o.optJSONObject("error")?.optString("recovery_action", "") ?: "")
                r.completionSeen = true
                compAt.compareAndSet(0L, SystemClock.elapsedRealtime())
                onCompletion()
                return
            }
            when (name) {
                "context_config" -> Unit
                "request_wait_in_queue", "queue_continue", "queue_begin", "progress_notice" -> {
                    onActivity()
                    if (name != "progress_notice") inQueue = true
                    val pos = o.optLong("position", 0L)
                    if (name != "progress_notice" && pos > 0L) onQueue((pos - 1).coerceAtLeast(0L).toInt())
                }
                "history" -> {
                    onHistory(o)
                    val h = o.optJSONObject("history")
                    val src = h?.optString("source", "").orEmpty()
                    val msgs = h?.opt("messages")?.toString().orEmpty()
                    if (msgs.contains("not available in given tool list") && src.isNotEmpty() && src !in r.rejectedTools) {
                        r.rejectedTools.add(src)
                    }
                }
                "missing_history" -> {
                    r.errCode = "agent:missing_history"
                    r.recoveryAction = "rebuild_context"
                    r.completionSeen = true
                    compAt.compareAndSet(0L, SystemClock.elapsedRealtime())
                    onCompletion()
                }
                "content_security" -> {
                    r.errCode = "agent:content_security"
                    r.completionSeen = true
                    compAt.compareAndSet(0L, SystemClock.elapsedRealtime())
                    onCompletion()
                }
                "reasoning_delta" -> {
                    val d = sequenceOf("delta", "reasoning_content", "text").map { o.opt(it) as? String }.firstOrNull { !it.isNullOrEmpty() }
                    if (!d.isNullOrEmpty()) { onProgress(); endQueue(); r.reasoningChars += d.length; onDelta(JSONObject().put("reasoning_content", d)) }
                }
                "output_text_delta" -> {
                    val d = o.optString("delta", "")
                    if (d.isNotEmpty()) {
                        onProgress()
                        endQueue()
                        if (o.optString("phase", "").lowercase(Locale.US) in THINK_PHASES) {
                            r.reasoningChars += d.length
                            onDelta(JSONObject().put("reasoning_content", d))
                        } else {
                            r.textChars += d.length
                            onDelta(JSONObject().put("content", d))
                        }
                    }
                }
                "tool_call_delta", "tool_call" -> {
                    val cid = o.optString("tool_call_id", "").ifEmpty { o.optString("id", o.optString("toolcall_id", "")) }
                    if (cid.isNotEmpty()) {
                        onProgress()
                        endQueue()
                        val c = r.calls.getOrPut(cid) { V5Call(cid, o.optInt("index", r.calls.size)) }
                        val tn = o.optString("tool_name", o.optString("name", ""))
                        if (tn.isNotEmpty()) c.name = tn
                        val tg = o.optString("execution_target", "")
                        if (tg.isNotEmpty()) c.target = tg
                        if (o.has("arguments_delta")) c.feedFrag(o.opt("arguments_delta"))
                        else if (o.has("arguments")) c.feedFrag(o.opt("arguments"))
                    }
                }
                "tool_call_done" -> {
                    val cid = o.optString("tool_call_id", "")
                    val c = r.calls[cid]
                    if (c != null) {
                        c.done = true
                        val a = o.opt("arguments")
                        if (c.isEmpty() && a != null && a != JSONObject.NULL) c.feedFrag(a)
                    }
                }
                "token_usage" -> {
                    onProgress()
                    val u = o.optJSONObject("usage") ?: o
                    mergeSingleRoundUsage(roundUsage, u)
                    r.usage = roundUsage
                }
                "request_completion" -> {
                    onProgress()
                    endQueue()
                    r.completionSeen = true
                    val fr = o.optString("finish_reason", "").trim()
                    if (fr.isNotEmpty()) r.finishReason = normalizeFinish(fr)
                    r.compStatus = o.optString("status", "")
                    compAt.compareAndSet(0L, SystemClock.elapsedRealtime())
                    onCompletion()
                }
                "turn_completion" -> {
                    onProgress()
                    endQueue()
                    compAt.compareAndSet(0L, SystemClock.elapsedRealtime())
                    onCompletion()
                }
                "done" -> {
                    onProgress()
                    endQueue()
                    r.doneSeen = true
                    r.completionSeen = true
                    if (r.finishReason.isEmpty()) r.finishReason = "stop"
                    onCompletion()
                }
            }
        }

        fun flush() {
            if (event.isNotEmpty() || data.isNotEmpty()) {
                markFirst()
                if (data.isNotEmpty()) dispatch(event, data.toString())
            }
            event = ""; data.setLength(0)
        }

        try {
            while (r.errCode == null) {
                if (cancel()) { r.errCode = "cancelled"; break }
                if (r.doneSeen) break
                // completion 后最多再等 3.5s 收尾帧，超时主动停止读流（守护线程也会兜底 cancel socket）。
                if (compAt.get() > 0L && SystemClock.elapsedRealtime() - compAt.get() > COMPLETION_GRACE_MS) break
                val line = try { reader.readLine() } catch (e: Exception) {
                    if (r.doneSeen || r.completionSeen) break
                    r.ioError = e.javaClass.simpleName
                    break
                } ?: break
                when {
                    line.isEmpty() -> flush()
                    line.startsWith("event:") -> event = line.substring(6).trim()
                    line.startsWith("data:") -> {
                        val d = line.substring(5).trimStart()
                        if (d.trim() == "[DONE]") { r.doneSeen = true; r.completionSeen = true; if (r.finishReason.isEmpty()) r.finishReason = "stop"; onCompletion(); flush(); break }
                        if (data.isNotEmpty()) data.append('\n')
                        data.append(d)
                    }
                    line.startsWith(":") -> Unit
                    line.trim().startsWith("{") && event.isEmpty() -> data.append(line.trim())
                }
                if (r.errCode != null) { flush(); break }
            }
            flush()
        } catch (_: Exception) {
            // org.json 边界异常不影响已收帧；返回已累积状态给上层判断。
        } finally {
            endQueue()
        }
        if (r.finishReason.isEmpty() && r.calls.isNotEmpty()) r.finishReason = "tool_calls"
        return r
    }

    private class GenResult(val round: RoundData?, val err: String?, val recovery: String, val http: Int)

    private fun executeGenerate(
        client: OkHttpClient, token: String, uid: String, body: JSONObject, model: String, cancel: CancelSignal?,
        attempt: Attempt?, sess: Session,
        onDeltaToOut: (JSONObject) -> Unit, onQueue: (Int) -> Unit, onQueueEnd: (() -> Unit)?,
    ): GenResult {
        if (cancel?.isCancelled == true) return GenResult(null, "cancelled", "", 0)
        val req = buildV5Request(GENERATE_PATH, body, token, uid, sse = true)
        val call = client.newCall(req)
        cancel?.register(call)
        val doneFlag = AtomicBoolean(false)
        val firstWd = FirstEventWatchdog(TraeUpstream.AGENT_FIRST_EVENT_TIMEOUT_MS) { runCatching { call.cancel() } }
        val cwd = IdleWatchdog(TraeAgentV3Upstream.AGENT_CONTENT_TIMEOUT_MS) { runCatching { call.cancel() } }
        val compSeenAt = AtomicLong(0L)
        val guardThread = thread(isDaemon = true, name = "v5-grace") {
            while (!doneFlag.get()) {
                try { Thread.sleep(150) } catch (_: InterruptedException) { return@thread }
                val now = SystemClock.elapsedRealtime()
                if (cancel?.isCancelled == true) { runCatching { call.cancel() }; return@thread }
                if (compSeenAt.get() > 0L && now - compSeenAt.get() > COMPLETION_GRACE_MS) { runCatching { call.cancel() }; return@thread }
            }
        }
        try {
            call.execute().use { resp ->
                val http = resp.code
                if (!resp.isSuccessful) {
                    firstWd.disarm()
                    attempt?.diag = TraeUpstream.diagHeaders(resp.headers)
                    val raw = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                    val code = TraeAgentV3Upstream.classifyHttpError(http, raw)
                    val recovery = runCatching { JSONObject(raw).optString("recovery_action", "") }.getOrDefault("")
                    return GenResult(null, code, recovery, http)
                }
                val stream = resp.body?.byteStream() ?: return GenResult(null, "agent:http:$http", "", http)
                val reader = BufferedReader(stream.reader(Charsets.UTF_8))
                var sawFirst = false
                var queueEnded = false
                val r = readV5Events(
                    reader = reader,
                    cancel = { cancel?.isCancelled == true },
                    onFirstEvent = {
                        sawFirst = true
                        firstWd.firstEvent()
                        attempt?.onFirstEvent()
                    },
                    onQueue = { pos ->
                        cwd.kick()
                        onQueue(pos)
                    },
                    onQueueEnd = {
                        if (!queueEnded) { queueEnded = true; onQueueEnd?.invoke() }
                    },
                    onDelta = { d -> onDeltaToOut(d) },
                    onHistory = { frame -> sess.hist.applyFrame(frame) },
                    onActivity = { cwd.kick() },
                    onProgress = { cwd.disarm() },
                    onCompletion = { compSeenAt.compareAndSet(0L, SystemClock.elapsedRealtime()) },
                )
                // completion 后 3.5s 宽限看门狗可能主动断流导致 ioError，按正常完成处理（同探针 eof_after_completion/cancel_grace）。
                val completedClean = r.doneSeen || r.completionSeen && r.errCode == null
                val mappedErr: String? = when {
                    r.errCode != null -> r.errCode
                    r.ioError != null && completedClean -> null
                    r.ioError != null && firstWd.timedOut && !sawFirst -> "agent:silent"
                    r.ioError != null && cwd.timedOut -> "agent:stalled"
                    r.ioError != null -> "agent:exception:${r.ioError}"
                    !completedClean -> "interrupted"
                    else -> null
                }
                return GenResult(r, mappedErr, r.recoveryAction, http)
            }
        } catch (e: Exception) {
            if (cancel?.isCancelled == true) return GenResult(null, "cancelled", "", 0)
            if (firstWd.timedOut) return GenResult(null, "agent:silent", "", 0)
            if (cwd.timedOut) return GenResult(null, "agent:stalled", "", 0)
            return GenResult(null, "agent:exception:${e.javaClass.simpleName}", "", 0)
        } finally {
            doneFlag.set(true)
            guardThread.interrupt()
            firstWd.disarm()
            cwd.disarm()
            cancel?.unregister(call)
            runCatching { call.cancel() }
        }
    }

    // ==================== /invoke 云端工具闭环 ====================

    private class InvokeResult(val entry: JSONObject?, val err: String?, val recovery: String)

    private fun invokeCloudTool(
        client: OkHttpClient, token: String, uid: String, ctxId: String, call: V5Call, cancel: CancelSignal?,
    ): InvokeResult {
        val args = call.finish()
        val body = JSONObject()
            .put("context_id", ctxId)
            .put("tool_call_id", call.id)
            .put("tool_name", call.name)
            .put("arguments", args.toString())
        val req = buildV5Request(INVOKE_PATH, body, token, uid, sse = false)
        for (attemptIdx in 0..2) {
            if (cancel?.isCancelled == true) return InvokeResult(null, "cancelled", "")
            try {
                doCall(client, req, cancel).use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (resp.code == 409) {
                        val recovery = runCatching { JSONObject(raw).optString("recovery_action", "") }.getOrDefault("")
                        if (recovery == "rebuild_context") return InvokeResult(null, "agent:5100010", recovery)
                        if (attemptIdx < 2 && cancel?.awaitCancelled(1_000L * (attemptIdx + 1)) != true) continue
                        return InvokeResult(null, "agent:5200000", recovery)
                    }
                    if (!resp.isSuccessful) return InvokeResult(null, "agent:http:${resp.code}", "")
                    val j = runCatching { JSONObject(raw) }.getOrNull() ?: return InvokeResult(null, "agent:bad_json", "")
                    val code = j.opt("code")?.toString()?.toIntOrNull() ?: -1
                    val tr = j.optJSONObject("tool_result")
                    if (code == 0 && tr != null) {
                        val t = JSONObject(tr.toString())
                        if (t.optString("tool_call_id", "").isEmpty()) t.put("tool_call_id", call.id)
                        if (t.optString("tool_name", "").isEmpty()) t.put("tool_name", call.name)
                        return InvokeResult(t, null, "")
                    }
                    val recovery = j.optString("recovery_action", "")
                    if (recovery == "rebuild_context") return InvokeResult(null, "agent:5100010", recovery)
                    val errCode = errorCodeOf(j)
                    if (errCode == "agent:5200000" && attemptIdx < 2) {
                        if (cancel?.awaitCancelled(1_000L * (attemptIdx + 1)) == true || cancel?.isCancelled == true) {
                            return InvokeResult(null, "cancelled", "")
                        }
                        continue
                    }
                    return InvokeResult(null, errCode, recovery)
                }
            } catch (e: Exception) {
                if (cancel?.isCancelled == true) return InvokeResult(null, "cancelled", "")
                if (attemptIdx >= 2) return InvokeResult(null, "agent:exception:${e.javaClass.simpleName}", "")
                if (cancel?.awaitCancelled(1_000L) == true || cancel?.isCancelled == true) return InvokeResult(null, "cancelled", "")
            }
        }
        return InvokeResult(null, "agent:invoke_failed", "")
    }

    // ==================== 用量与错误分类判定（纯函数） ====================

    internal fun isContextBusyErr(err: String?, recovery: String): Boolean =
        err == "agent:5200000" || recovery == "retry_request"

    internal fun isContextRebuildErr(err: String?, recovery: String): Boolean =
        recovery == "rebuild_context" || err in setOf(
            "agent:5100010", "agent:5100013", "agent:5100012", "agent:4026", "agent:compaction_required",
            "agent:missing_history", "agent:context_too_long", "agent:4001", "agent:4044",
        )

    internal fun isContextTooLongErr(err: String?): Boolean =
        err in setOf("agent:context_too_long", "agent:4026", "agent:compaction_required", "agent:4044")

    /** 是否允许在 V5 预输出失败后回退到 V3+Helios（同号、单次、绝不回 llm_utils_chat）。 */
    internal fun shouldFallbackV5ToV3(err: String?): Boolean {
        if (err == null || err == "cancelled") return false
        return err in setOf(
            "agent:4011", "agent:4011_denied", "agent:silent", "agent:stalled", "agent:interrupted", "interrupted",
            "agent:empty", "agent:unfinished", "agent:http:404", "agent:http:502", "agent:http:503", "agent:http:504",
            "agent:http:500", "agent:http:408", "agent:http:409", "agent:5900000", "agent:5900002",
            "agent:5200000", "agent:5100010", "agent:5100013", "agent:tool_loop",
        ) || (err.startsWith("agent:exception:") && err.substringAfterLast(':') in IO_RETRY_NAMES)
    }

    private val IO_RETRY_NAMES = setOf(
        "IOException", "InterruptedIOException", "SocketTimeoutException", "ConnectException",
        "UnknownHostException", "SocketException", "SSLException", "EOFException", "ProtocolException",
    )

    private fun writeChunk(id: String, model: String, delta: JSONObject, finish: String?, usage: JSONObject?): String {
        val choice = JSONObject().put("index", 0).put("delta", delta)
        if (finish != null) choice.put("finish_reason", finish)
        val chunk = JSONObject().put("id", id).put("object", "chat.completion.chunk")
            .put("created", System.currentTimeMillis() / 1000).put("model", model)
            .put("choices", JSONArray().put(choice))
        if (usage != null) chunk.put("usage", usage)
        return "data: ${chunk.toString()}\n\n"
    }

    private fun cancellableSleep(cancel: CancelSignal?, ms: Long): Boolean {
        if (cancel != null) return cancel.awaitCancelled(ms) || cancel.isCancelled
        return try { Thread.sleep(ms); false } catch (_: InterruptedException) {
            Thread.currentThread().interrupt(); true
        }
    }

    private fun safeLogFailure(uid: String, model: String, msg: String) {
        Log.w(TAG, "v5 fail uid=${uid.take(8)} model=$model $msg")
    }

    // ==================== 入口 chat ====================

    internal fun chat(
        prepared: JSONObject,
        token: String,
        uid: String,
        client: OkHttpClient,
        out: (String) -> Unit,
        cancel: CancelSignal?,
        onResult: (JSONObject?, String?) -> Unit,
        attempt: Attempt? = null,
        onQueue: (Int) -> Unit = {},
        onQueueEnd: (() -> Unit)? = null,
    ) {
        val openAiId = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "")
        val model = prepared.optString("model", "").trim().ifEmpty { prepared.optString("config_name", "").trim() }
        var settled = false
        val settle = { u: JSONObject?, e: String? ->
            if (!settled) { settled = true; onResult(u, e) }
            Unit
        }
        try {
            if (cancel?.isCancelled == true) { settle(null, "cancelled"); return }
            if (token.isBlank() || uid.isBlank()) { settle(null, "agent:401"); return }
            if (model.isEmpty()) { settle(null, "agent:4001"); return }

            val messages = prepared.optJSONArray("messages") ?: JSONArray()
            val pack = buildToolPack(prepared)
            val sysText = extractSystem(messages)
            val convKey = sequenceOf("conversation_id", "session_id", "user")
                .map { prepared.optString(it, "").trim() }
                .firstOrNull { it.isNotEmpty() && it.length < 128 }.orEmpty()

            // 锁内串行执行同一 context；锁最多等 10s 且每 200ms 响应取消，超时则用独立新上下文避免死等。
            val cand = findSession(uid, model, convKey, pack.toolSig, messages, messageChain(messages))
            var sess = cand
            var ownsLock = false
            val lockDeadline = System.currentTimeMillis() + 10_000L
            if (sess != null) {
                while (cancel?.isCancelled != true && System.currentTimeMillis() < lockDeadline) {
                    try {
                        if (sess!!.lock.tryLock(200, TimeUnit.MILLISECONDS)) { ownsLock = true; break }
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt(); break
                    }
                }
            }
            if (!ownsLock) {
                sess = Session(uid, model, convKey, pack.toolSig)
                ownsLock = true
            }
            val S = sess!!
            try {
                runChatLoop(S, messages, pack, sysText, token, uid, client, model, out, cancel, attempt, onQueue, onQueueEnd, openAiId, { u, e -> settle(u, e) })
            } finally {
                S.lastUsedAt = System.currentTimeMillis()
                if (ownsLock) runCatching { S.lock.unlock() }
            }
        } catch (e: Exception) {
            if (cancel?.isCancelled == true) settle(null, "cancelled")
            else settle(null, "agent:exception:${e.javaClass.simpleName}")
        }
    }

    private fun runChatLoop(
        S: Session, messages: JSONArray, pack: ToolPack, sysText: String,
        token: String, uid: String, client: OkHttpClient, model: String,
        out: (String) -> Unit, cancel: CancelSignal?, attempt: Attempt?, onQueue: (Int) -> Unit, onQueueEnd: (() -> Unit)?,
        openAiId: String, settle: (JSONObject?, String?) -> Unit,
    ) {
        val chain = messageChain(messages)
        val plan = planV5Request(messages, chain, S.snapshot())
        var freshTranscript = plan.kind == V5Plan.FRESH
        val variantKey = variantCacheKey(model, pack.declared.isNotEmpty())
        val variants = variantOrder(variantWinners[variantKey])
        var variantIdx = 0
        imageUrlsError(currentTurnImageUrls(messages, if (freshTranscript) V5Plan.FRESH else plan.kind, plan.tailStart))?.let { code ->
            Log.w(TAG, "image rejected code=$code")
            settle(null, code); return
        }
        if (plan.kind != V5Plan.TOOLS || S.userMessageId.isEmpty()) S.userMessageId = "m_" + newHex(8)
        val roundUm: String = S.userMessageId
        var autoRounds = 0
        var busyRetries = 0
        var rebuilds = 0
        var retried4011 = false
        var retriedTransient = false
        var rebuiltReject = false
        var emittedText = 0L
        var emittedReasoning = 0L
        var emittedChoices = false
        val totalUsage = JSONObject()
        var contextBudget = INPUT_TOKEN_BUDGET
        val lastUserText = run {
            var t = ""
            for (i in 0 until messages.length()) {
                val m = messages.optJSONObject(i) ?: continue
                if (m.optString("role") == "user") {
                    val s = messageText(m.opt("content"))
                    if (s.isNotEmpty()) t = s
                }
            }
            t
        }
        var rebuiltSuffixRule = ""

        fun finishWithError(err: String) {
            if (cancel?.isCancelled == true || err == "cancelled") { settle(null, "cancelled"); return }
            safeLogFailure(uid, model, "err=$err choices=$emittedChoices textChars=$emittedText tools=${pack.declared.size} msgs=${messages.length()}")
            // 错误帧统一由 chatStreamWithTransports 按 emitted 状态输出一次，这里不重复写错误帧。
            if (err == "interrupted" && emittedChoices) out("data: [DONE]\n\n")
            settle(totalUsage.takeIf { it.length() > 0 }, err)
        }

        fun toOpenAiToolCalls(calls: List<ExternalCall>): JSONArray {
            val arr = JSONArray()
            for ((idx, c) in calls.withIndex()) {
                arr.put(JSONObject().put("index", idx).put("id", c.upstreamId.ifBlank { "call_" + UUID.randomUUID().toString().replace("-", "") })
                    .put("type", "function").put("function", JSONObject().put("name", c.name).put("arguments", c.arguments)))
            }
            return arr
        }

        // 每次生成 body（首轮 fresh、增量 user/tool 或内部 ToolSearch 结果续接）
        var pendingToolResults: JSONArray? = null
        var pendingImages: List<String>? = null
        var pendingReaskPrompt: String? = null
        var emptyReasks = 0

        while (true) {
            if (cancel?.isCancelled == true) { settle(null, "cancelled"); return }
            val isResumeUser = !freshTranscript && plan.kind == V5Plan.USER
            val isToolMode = !freshTranscript && plan.kind == V5Plan.TOOLS

            val body: JSONObject
            if (freshTranscript || S.contextId.isEmpty()) {
                S.hist.clear()
                S.contextId = ""
                S.pendingExternal.clear()
                S.autoResults.clear()
                if (pendingImages == null) {
                    val urls = currentTurnImageUrls(messages, V5Plan.FRESH, 0)
                    val (ids, err) = resolveImageIds(client, token, uid, urls, cancel)
                    if (err != null) { finishWithError(err); return }
                    pendingImages = ids
                }
                val freshPrompt = buildFreshPrompt(
                    messages = messages,
                    lastUserText = lastUserText,
                    sysText = sysText,
                    caps = pack.caps,
                    toolRule = if (pack.caps != null) TOOL_RULE_FRESH else "",
                    suffix = rebuiltSuffixRule,
                    inputBudget = contextBudget,
                )
                if (freshPrompt == null) { finishWithError("agent:context_too_long"); return }
                val v = variants[variantIdx]
                body = buildV5Fresh(model, freshPrompt, pendingImages ?: emptyList(), pack.caps, sysText,
                    S.conversationId, roundUm, S.agentRunId, v.agentType, v.modeType)
            } else if (pendingReaskPrompt != null) {
                val prompt = pendingReaskPrompt!!
                pendingReaskPrompt = null
                body = buildV5Cont(S.contextId, S.hist, roundUm, S.conversationId, S.agentRunId, prompt = prompt)
            } else if (isToolMode || pendingToolResults != null) {
                val trArr = pendingToolResults ?: run {
                    val arr = JSONArray()
                    // 同批未提交的 ToolSearch autoResults 与客户端 tool 结果合并回灌
                    for (a in S.autoResults) arr.put(JSONObject(a.toString()))
                    S.autoResults.clear()
                    for (idx in plan.toolIndices) {
                        val m = messages.optJSONObject(idx) ?: continue
                        val cid = m.optString("tool_call_id", "")
                        val txt = messageText(m.opt("content")).ifEmpty { "{}" }
                        arr.put(toolResultEntry(cid, S.pendingExternal[cid] ?: DEFER_TOOL, txt))
                    }
                    arr
                }
                pendingToolResults = null
                body = buildV5Cont(S.contextId, S.hist, roundUm, S.conversationId, S.agentRunId, toolResults = trArr)
            } else if (isResumeUser) {
                val urls = currentTurnImageUrls(messages, V5Plan.USER, plan.tailStart)
                val imgIds: List<String> = if (urls.isEmpty()) emptyList() else {
                    val (ids, err) = resolveImageIds(client, token, uid, urls, cancel)
                    if (err != null) { finishWithError(err); return }
                    ids
                }
                val textSb = StringBuilder()
                for (i in plan.tailStart until messages.length()) {
                    val t = messageText(messages.optJSONObject(i)?.opt("content"))
                    if (t.isNotEmpty()) { if (textSb.isNotEmpty()) textSb.append('\n'); textSb.append(t) }
                }
                var prompt = textSb.toString().ifEmpty { "继续" }
                if (pack.caps != null) prompt += TOOL_RULE_RESUME
                body = buildV5Cont(S.contextId, S.hist, roundUm, S.conversationId, S.agentRunId, prompt = prompt, imageIds = imgIds)
            } else {
                val arr = pendingToolResults ?: JSONArray()
                pendingToolResults = null
                body = buildV5Cont(S.contextId, S.hist, roundUm, S.conversationId, S.agentRunId, toolResults = arr)
            }

            val gen = executeGenerate(
                client, token, uid, body, model, cancel, attempt, S,
                onDeltaToOut = { d ->
                    if (cancel?.isCancelled != true) {
                        emittedChoices = true
                        emittedText += d.optString("content", "").length
                        emittedReasoning += d.optString("reasoning_content", "").length
                        out(writeChunk(openAiId, model, d, null, null))
                    }
                },
                onQueue = onQueue, onQueueEnd = onQueueEnd,
            )

            if (gen.err == "agent:stalled" && emittedChoices && cancel?.isCancelled != true) {
                // 已输出部分正文后上游停滞断流：按自然截断收尾，不再弹错误帧或换通道重放。
                val usageOut = if (totalUsage.length() > 0) TraeUpstream.normalizeUsage(totalUsage) else null
                out(writeChunk(openAiId, model, JSONObject(), "length", usageOut))
                out("data: [DONE]\n\n")
                settle(usageOut, null)
                return
            }
            if (gen.err != null) {
                val e = gen.err
                if (e == "cancelled" || cancel?.isCancelled == true) { settle(null, "cancelled"); return }
                when {
                    (e == "agent:5900000" || e == "agent:4001" || e == "agent:http:400") &&
                        !emittedChoices && emittedText == 0L && variantIdx + 1 < variants.size -> {
                        // 参数/模式不被该模型接受：按候选表降级 mode_type / agent_type 重试，成功后记住胜出组合。
                        variantIdx++
                        S.resetContext()
                        freshTranscript = true
                        pendingImages = null
                        pendingReaskPrompt = null
                        continue
                    }
                    isContextBusyErr(e, gen.recovery) && emittedText == 0L -> {
                        if (busyRetries < 2 && S.contextId.isNotEmpty()) {
                            val waitMs = if (busyRetries == 0) 2_000L else 4_000L
                            busyRetries++
                            if (!cancellableSleep(cancel, waitMs)) continue
                        } else if (rebuilds < 1 && !emittedChoices) {
                            // 同 context 仍 busy：换全新 context_id 走内联 transcript 重建
                            rebuilds++
                            S.resetContext()
                            freshTranscript = true
                            pendingImages = null
                            continue
                        } else { finishWithError(e); return }
                    }
                    isContextRebuildErr(e, gen.recovery) -> {
                        if (rebuilds < 1 && emittedText == 0L) {
                            rebuilds++
                            if (isContextTooLongErr(e)) contextBudget = EMERGENCY_INPUT_TOKEN_BUDGET
                            S.resetContext()
                            freshTranscript = true
                            pendingImages = null
                            if (e == "agent:5100013") rebuiltSuffixRule = ""
                            continue
                        } else { finishWithError(e); return }
                    }
                    e == "agent:4011_denied" -> { finishWithError(e); return }
                    e == "agent:4011" -> {
                        if (!retried4011 && emittedText == 0L) {
                            // 4011 同号重试最多 1 次：换全新会话 ID 并短退避 1–3s（不冷却号、不换号、不刷 token）。
                            retried4011 = true
                            S.resetContext()
                            freshTranscript = true
                            pendingImages = null
                            if (cancellableSleep(cancel, ThreadLocalRandom.current().nextLong(1_000L, 3_001L))) {
                                settle(null, "cancelled"); return
                            }
                            continue
                        } else { finishWithError(e); return }
                    }
                    (e == "agent:5900002" || e == "agent:http:409") && !emittedChoices -> {
                        if (!retriedTransient) {
                            retriedTransient = true
                            if (cancellableSleep(cancel, 1_000L)) { settle(null, "cancelled"); return }
                            continue
                        }
                        finishWithError(e); return
                    }
                    e == "interrupted" && !emittedChoices && rebuilds < 1 -> {
                        // 流未完整结束且尚未给客户端输出任何内容：换全新上下文重建一次
                        rebuilds++
                        S.resetContext()
                        freshTranscript = true
                        pendingImages = null
                        continue
                    }
                    else -> { finishWithError(e); return }
                }
                continue
            }

            val r = gen.round ?: run { finishWithError("interrupted"); return }
            if (r.contextId.isNotEmpty()) S.contextId = r.contextId
            if (S.contextId.isEmpty()) { finishWithError("interrupted"); return }
            variantWinners[variantKey] = variants[variantIdx].key
            mergeRoundUsage(totalUsage, r.usage)

            // 上下文存活的锚点推进：记录本次请求完整 messages 链哈希与长度。
            // 若下一轮客户端追加 assistant/tool/user 且前缀 hash 不变，就能增量续接。
            S.lastMsgCount = messages.length()
            S.lastChainHash = chain.getOrNull(messages.length() - 1).orEmpty()

            val cp = classifyCalls(r.calls.values.toList(), pack.backMap, pack.declared)
            val rawFinish = r.finishReason.ifEmpty { if (cp.external.isNotEmpty() || cp.cloud.isNotEmpty()) "tool_calls" else "stop" }
            val rejected = r.rejectedTools.toList() + cp.unmapped.mapNotNull { it.name.takeIf { n -> n.isNotBlank() && n != TOOL_SEARCH && n != DEFER_TOOL } }.distinct()

            // 只有思考无正文/工具调用：同 context 自动补问（最多 3 次），避免空回合被当成 200 成功。
            val hasCalls = cp.external.isNotEmpty() || cp.cloud.isNotEmpty()
            if (shouldReaskEmptyTurn(emittedReasoning > 0L || r.reasoningChars > 0, emittedText, hasCalls, rawFinish, emptyReasks)) {
                emptyReasks++
                val baseReask = emptyTurnReaskPrompt(pack.caps != null)
                pendingReaskPrompt = if (rejected.isNotEmpty()) retryRule(rejected) + "\n\n" + baseReask else baseReask
                freshTranscript = false
                Log.i(TAG, "v5 空回合自动补问 $emptyReasks/$MAX_EMPTY_REASKS uid=${uid.take(8)} model=$model")
                continue
            }

            if (cp.external.isNotEmpty()) {
                if (cp.cloud.isNotEmpty()) {
                    // 混合 ToolSearch + 外部工具：先把云端 ToolSearch 结果暂存进 autoResults，客户端结果回来后再合并提交。
                    for (cc in cp.cloud) {
                        val ir = invokeCloudTool(client, token, uid, S.contextId, cc, cancel)
                        if (ir.err == "cancelled" || cancel?.isCancelled == true) { settle(null, "cancelled"); return }
                        val entry = ir.entry ?: toolResultEntry(cc.id, TOOL_SEARCH, "Tool lookup temporarily unavailable", isError = true)
                        S.autoResults.add(entry)
                    }
                }
                S.pendingExternal.clear()
                for (ec in cp.external) S.pendingExternal[ec.upstreamId] = ec.v5ToolName
                // 清理其它历史遗留会话的缓存污染：本次成功说明该 context 正常服务。
                storeSession(S)
                val toolChunk = writeChunk(openAiId, model, JSONObject().put("tool_calls", toOpenAiToolCalls(cp.external)), null, null)
                out(toolChunk)
                val usageOut = if (totalUsage.length() > 0) TraeUpstream.normalizeUsage(totalUsage) else null
                out(writeChunk(openAiId, model, JSONObject(), "tool_calls", usageOut))
                out("data: [DONE]\n\n")
                settle(usageOut, null)
                return
            }

            if (cp.cloud.isNotEmpty()) {
                if (autoRounds >= MAX_AUTO_ROUNDS) {
                    safeLogFailure(uid, model, "auto tool loop capped")
                    // ponytail: 自动搜工具超上限不再无限循环；把已产出的云端工具调用留在上下文里并结束本轮（未出文本则报错走外层兜底）。
                    if (emittedText == 0L) { finishWithError("agent:tool_loop"); return }
                    val usageOut = if (totalUsage.length() > 0) TraeUpstream.normalizeUsage(totalUsage) else null
                    out(writeChunk(openAiId, model, JSONObject(), "stop", usageOut))
                    out("data: [DONE]\n\n")
                    settle(usageOut, null)
                    return
                }
                autoRounds++
                val results = JSONArray()
                var contextBroken = false
                for (cc in cp.cloud) {
                    val ir = invokeCloudTool(client, token, uid, S.contextId, cc, cancel)
                    if (ir.err == "cancelled" || cancel?.isCancelled == true) { settle(null, "cancelled"); return }
                    if (ir.err != null && (isContextRebuildErr(ir.err, ir.recovery) || isContextBusyErr(ir.err, ir.recovery))) {
                        contextBroken = true
                        break
                    }
                    results.put(ir.entry ?: toolResultEntry(cc.id, TOOL_SEARCH, "Tool lookup temporarily unavailable", isError = true))
                }
                if (contextBroken) {
                    if (rebuilds >= 1 || emittedText > 0L) { finishWithError("agent:5100010"); return }
                    rebuilds++
                    S.resetContext()
                    freshTranscript = true
                    pendingImages = null
                    continue
                }
                freshTranscript = false
                pendingToolResults = results
                continue
            }

            // 模型裸调未挂载工具被拒（finish=tool_calls 且没有任何合法工具调用/云端调用）
            if (rawFinish == "tool_calls" && rejected.isNotEmpty()) {
                if (!rebuiltReject && emittedText == 0L) {
                    rebuiltReject = true
                    S.resetContext()
                    freshTranscript = true
                    pendingImages = null
                    rebuiltSuffixRule = retryRule(rejected)
                    continue
                }
                safeLogFailure(uid, model, "bare tool call still rejected tools=${rejected.size}")
            }

            if (emittedText == 0L && rawFinish != "length") {
                if (!emittedChoices && rebuilds < 1 && pack.declared.isNotEmpty() && rejected.isNotEmpty()) {
                    rebuilds++
                    S.resetContext()
                    freshTranscript = true
                    pendingImages = null
                    rebuiltSuffixRule = retryRule(rejected)
                    continue
                }
                // 完全空回复：未出任何 choices 时外层可回退 V3；已吐 reasoning 但补问耗尽后仍无正文/工具，也必须报错，不能 200 空成功。
                finishWithError("agent:empty")
                return
            }

            storeSession(S)
            S.pendingExternal.clear()
            S.autoResults.clear()
            val finish = if (rawFinish == "length") "length" else "stop"
            val usageOut = if (totalUsage.length() > 0) TraeUpstream.normalizeUsage(totalUsage) else null
            out(writeChunk(openAiId, model, JSONObject(), finish, usageOut))
            out("data: [DONE]\n\n")
            settle(usageOut, null)
            return
        }
    }

    // ==================== 离线自检（不发任何网络请求） ====================

    internal fun selfCheck() {
        // 1. 加密体与必带请求头 + 解密封装往返一致
        val body = JSONObject().put("turn", JSONObject().put("user_message_id", "m_1"))
        val req = buildV5Request(GENERATE_PATH, body, "tok-test", "uid-1", sse = true)
        check(req.url.toString() == "$HOST$GENERATE_PATH") { "自检失败：V5 generate URL" }
        check(req.header("Authorization") == "Cloud-IDE-JWT tok-test" && req.header("X-Uid") == "uid-1" &&
            req.header("X-Ide-Version") == IDE_VERSION && req.header("X-Plugin-Channel") == "stable_cn" &&
            req.header("Package-Type") == "stable_cn" && req.header("X-Harness") == "1" &&
            req.header("X-Bridge-Transport") == "http" && req.header("X-Ide-Function") == "chat_v3" &&
            !req.header("X-Request-Id").isNullOrBlank() && !req.header("X-Trae-Request-Id").isNullOrBlank() &&
            !req.header("X-Request-Pin").isNullOrBlank() && req.header("Content-Type")?.startsWith("application/json") == true) {
            "自检失败：V5 必带请求头缺失"
        }
        val buf = okio.Buffer()
        req.body?.writeTo(buf)
        val encText = buf.readUtf8()
        val plain = TraeAgentV3Upstream.unseal(encText, req.header("X-Request-Pin")!!, req.header("X-Requested-At")!!)
        check(JSONObject(plain).getJSONObject("turn").getString("user_message_id") == "m_1") { "自检失败：V5 加密体解封往返不一致" }

        // 2. 工具 caps 结构与 tool_choice 过滤
        val weatherTool = JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", "get_weather").put("description", "查天气")
            .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject().put("city", JSONObject().put("type", "string")))))
        val tools = JSONArray().put(weatherTool).put(JSONObject().put("type", "function")
            .put("function", JSONObject().put("name", "bad schema").put("parameters", "not json")))
        val pack = buildToolPack(JSONObject().put("tools", tools))
        check(pack.declared == setOf("get_weather", "bad schema")) { "自检失败：V5 声明工具集" }
        val caps = pack.caps!!
        check(caps.getJSONArray("available_tool_list").let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } == setOf("DeferExecuteTool", "ToolSearch")) {
            "自检失败：V5 available_tool_list 必须含 DeferExecuteTool/ToolSearch"
        }
        val defTools = caps.getJSONArray("mcp_tools").getJSONObject(0).getJSONArray("tools")
        for (i in 0 until defTools.length()) {
            val t = defTools.getJSONObject(i)
            check(t.length() == 3 && t.has("name") && t.has("description") && t.optString("input_schema").startsWith("{")) {
                "自检失败：V5 mcp 工具必须 3 键裸名且 input_schema 为合法 JSON 字符串"
            }
            check(t.getString("name").contains(" ") == false) { "自检失败：V5 工具 safe name 含空格" }
        }
        val nonePack = buildToolPack(JSONObject().put("tools", tools).put("tool_choice", "none"))
        check(nonePack.caps == null && nonePack.declared.isEmpty()) { "自检失败：tool_choice=none 不得挂工具" }
        val namedPack = buildToolPack(JSONObject().put("tools", tools).put("tool_choice", JSONObject().put("type", "function").put("function", JSONObject().put("name", "get_weather"))))
        check(namedPack.declared == setOf("get_weather")) { "自检失败：具名 tool_choice 过滤" }

        // 3. 参数碎片递归合并（对象树碎片与原始字符串跨词碎片）
        val accObj = JSONObject().put("tool_names", JSONArray().put("mcp_local_get"))
        mergeV5Json(accObj, JSONObject().put("tool_names", JSONArray().put("_weather")))
        check(accObj.getJSONArray("tool_names").length() == 1 && accObj.getJSONArray("tool_names").getString(0) == "mcp_local_get_weather") {
            "自检失败：V5 工具名碎片合并"
        }
        val nullMerge = mergeV5Json(JSONObject.NULL, "abc")
        check(nullMerge == "abc") { "自检失败：JSONObject.NULL 合并不能变成 nullabc" }
        val nested = JSONObject().put("params", JSONObject().put("command", "echo "))
        mergeV5Json(nested, JSONObject().put("params", JSONObject().put("command", "hello")))
        check(nested.getJSONObject("params").getString("command") == "echo hello") { "自检失败：V5 嵌套累计字符串分片合并" }
        mergeV5Json(nested, JSONObject().put("params", JSONObject().put("command", "echo hello world")))
        check(nested.getJSONObject("params").getString("command") == "echo hello world") { "自检失败：V5 累计字符串分片不得重复拼接" }
        val cCum = V5Call("cCum", 0).apply {
            feedFrag("{\"toolName\":\"run\",\"params\":{\"command\":\"echo \"}}")
            feedFrag("{\"toolName\":\"run\",\"params\":{\"command\":\"echo hi\"}}")
        }
        check(cCum.finish().getJSONObject("params").getString("command") == "echo hi") { "自检失败：V5 完整累计 JSON 分片合并" }

        val cRaw = V5Call("c1", 0).apply {
            feedFrag("{\"toolName\":\"mcp_local_")
            feedFrag("get_weather\",\"params\":{\"city\":\"北")
            feedFrag("京\"}}")
        }
        val cRawFin = cRaw.finish()
        check(cRawFin.getString("toolName") == "mcp_local_get_weather" && cRawFin.getJSONObject("params").getString("city") == "北京") {
            "自检失败：V5 跨词字符串碎片拼接"
        }

        // 4. SSE 纯读循环：思考/正文分流、排队不当正文、replaces_history_ids 删除、completion 后继续读到 done
        val sse = buildString {
            append("event: context_config\ndata: {\"context_id\":\"ctx_self_1\"}\n\n")
            append("event: request_wait_in_queue\ndata: {\"position\":3}\n\n")
            append("event: output_text_delta\ndata: {\"phase\":\"thinking\",\"delta\":\"思\"}\n\n")
            append("event: reasoning_delta\ndata: {\"delta\":\"考\"}\n\n")
            append("event: output_text_delta\ndata: {\"phase\":\"answer\",\"delta\":\"你好\"}\n\n")
            // 子智能体事件（带 parent_agent_run_id）不得串进父级：正文、思考、工具、用量、结束事件全部丢弃
            append("event: output_text_delta\ndata: {\"phase\":\"answer\",\"delta\":\"子任务正文\",\"parent_agent_run_id\":\"child-1\"}\n\n")
            append("event: reasoning_delta\ndata: {\"delta\":\"子任务思考\",\"parent_agent_run_id\":\"child-1\"}\n\n")
            append("event: tool_call_delta\ndata: {\"tool_call_id\":\"child_tc\",\"tool_name\":\"DeferExecuteTool\",\"parent_agent_run_id\":\"child-1\",\"arguments_delta\":\"{}\"}\n\n")
            append("event: token_usage\ndata: {\"prompt_tokens\":999,\"completion_tokens\":999,\"parent_agent_run_id\":\"child-1\"}\n\n")
            append("event: request_completion\ndata: {\"finish_reason\":\"stop\",\"parent_agent_run_id\":\"child-1\"}\n\n")
            append("event: history\ndata: {\"history\":{\"history_id\":\"h1\",\"messages\":\"u1\",\"source\":\"user_input\"}}\n\n")
            append("event: history\ndata: {\"replaces_history_ids\":[\"h1\"],\"history\":{\"history_id\":\"h2\",\"messages\":\"u1u2\",\"source\":\"compaction\"}}\n\n")
            append("event: tool_call_delta\ndata: {\"tool_call_id\":\"tc1\",\"tool_name\":\"DeferExecuteTool\",\"execution_target\":\"harness\",\"index\":0,\"arguments_delta\":\"{\\\"toolName\\\":\\\"mcp_local_get_weather\\\"}\"}\n\n")
            append("event: tool_call_delta\ndata: {\"tool_call_id\":\"tc1\",\"index\":0,\"arguments_delta\":\"{\\\"params\\\":{\\\"city\\\":\\\"北京\\\"}}\"}\n\n")
            append("event: tool_call_done\ndata: {\"tool_call_id\":\"tc1\"}\n\n")
            append("event: token_usage\ndata: {\"prompt_tokens\":100,\"completion_tokens\":5,\"cache_read_input_tokens\":20}\n\n")
            append("event: request_completion\ndata: {\"finish_reason\":\"tool_calls\",\"status\":\"completed\"}\n\n")
            append("event: history\ndata: {\"history\":{\"history_id\":\"h3\",\"messages\":\"post-completion\",\"source\":\"assistant\"}}\n\n")
            append("event: done\ndata: {}\n\n")
            append("event: output_text_delta\ndata: {\"delta\":\"不应读到\"}\n\n")
        }
        val hist = V5Hist()
        val deltas = ArrayList<JSONObject>()
        val queues = ArrayList<Int>()
        var qEnds = 0
        var firstEvents = 0
        val r = readV5Events(BufferedReader(StringReader(sse)), { false }, { firstEvents++ }, { queues.add(it) }, { qEnds++ },
            { deltas.add(it) }, { hist.applyFrame(it) })
        val contents = deltas.filter { it.has("content") }.joinToString("") { it.getString("content") }
        val reasons = deltas.filter { it.has("reasoning_content") }.joinToString("") { it.getString("reasoning_content") }
        check(r.contextId == "ctx_self_1" && r.errCode == null && r.doneSeen && r.completionSeen) { "自检失败：V5 SSE 完成状态" }
        check(contents == "你好" && reasons == "思考") { "自检失败：V5 思考/正文分流 contents=$contents reasons=$reasons" }
        check(queues == listOf(2) && qEnds >= 1 && firstEvents == 1) { "自检失败：V5 排队帧只回调 onQueue 不当正文" }
        check(hist.ids == listOf("h2", "h3") && !hist.histories.containsKey("h1") && hist.histories.containsKey("h3")) {
            "自检失败：V5 history 帧 replaces_history_ids 处理 ids=${hist.ids}"
        }
        check(r.usage != null && r.usage!!.optLong("prompt_tokens") == 100L && r.usage!!.optLong("cache_read_input_tokens") == 20L) {
            "自检失败：V5 token_usage 解析"
        }
        check(r.calls["tc1"]?.finish()?.optString("toolName") == "mcp_local_get_weather") { "自检失败：V5 tool_call_delta 合并" }
        check(r.calls["child_tc"] == null && r.finishReason == "tool_calls" &&
            hasParentAgentRun(JSONObject().put("parent_agent_run_id", "child-1")) &&
            !hasParentAgentRun(JSONObject().put("parent_agent_run_id", JSONObject.NULL)) &&
            !hasParentAgentRun(JSONObject())) { "自检失败：V5 子智能体事件必须过滤（calls=${r.calls.keys} finish=${r.finishReason}）" }

        // 5. 工具分类映射：混合 ToolSearch + DeferExecuteTool、run_mcp、mcp_local_ 直调，内部名零外泄
        val mix = classifyCalls(listOf(
            V5Call("t0", 0).apply { name = "ToolSearch"; target = "cloud"; feedFrag(JSONObject().put("tool_names", JSONArray().put("mcp_local_get_weather")).toString()) },
            V5Call("t1", 1).apply { name = "DeferExecuteTool"; target = "harness"; feedFrag(JSONObject().put("toolName", "mcp_local_get_weather").put("params", JSONObject().put("city", "北京")).toString()) },
            V5Call("t2", 2).apply { name = "run_mcp"; target = "harness"; feedFrag(JSONObject().put("server_name", "local").put("tool_name", "get_weather").put("args", JSONObject().put("city", "北京")).toString()) },
            // doubao 在 remote 下会直调 mcp_local_<工具名> 且 execution_target=harness；即使上游 history 判拒也要映射成客户端工具调用
            V5Call("t3", 3).apply { name = "mcp_local_get_weather"; target = "harness"; feedFrag(JSONObject().put("city", "上海").toString()) },
        ), pack.backMap, pack.declared)
        check(mix.cloud.size == 1 && mix.cloud[0].name == "ToolSearch" && mix.external.size == 3 && mix.unmapped.isEmpty()) {
            "自检失败：V5 混合工具分类 cloud=${mix.cloud.size} ext=${mix.external.size} unmapped=${mix.unmapped.map { it.name }}"
        }
        check(mix.external[0].name == "get_weather" && JSONObject(mix.external[0].arguments).getString("city") == "北京" &&
            mix.external[1].arguments.contains("北京") &&
            mix.external[2].name == "get_weather" && JSONObject(mix.external[2].arguments).getString("city") == "上海" &&
            mix.external[2].v5ToolName == "mcp_local_get_weather") { "自检失败：V5 外部工具参数映射 ${mix.external.map { it.name to it.arguments }}" }
        val openAiCallsStr = JSONArray().apply {
            mix.external.forEachIndexed { i, e -> put(JSONObject().put("index", i).put("id", e.upstreamId).put("type", "function").put("function", JSONObject().put("name", e.name).put("arguments", e.arguments))) }
        }.toString()
        check(!openAiCallsStr.contains("ToolSearch") && !openAiCallsStr.contains("DeferExecuteTool")) { "自检失败：内部工具名外泄给客户端" }

        // 6. 会话计划（前缀匹配增量 user/tools，前缀变动/部分工具结果回 FRESH）
        fun msgsJson(vararg pairs: Pair<String, String>) = JSONArray().apply { for ((r, c) in pairs) put(JSONObject().put("role", r).put("content", c)) }
        val m1 = msgsJson("user" to "你好")
        val ch1 = messageChain(m1)
        val snap1 = PlanSnap(1, ch1[0], emptySet())
        val m2 = msgsJson("user" to "你好", "assistant" to "你好呀", "user" to "暗号是？")
        val planU = planV5Request(m2, messageChain(m2), snap1)
        check(planU.kind == V5Plan.USER && planU.tailStart == 2) { "自检失败：同上下文增量 user 判定" }
        check(planV5Request(msgsJson("user" to "篡改", "assistant" to "你好呀", "user" to "暗号是？"), messageChain(msgsJson("user" to "篡改", "assistant" to "你好呀", "user" to "暗号是？")), snap1).kind == V5Plan.FRESH) {
            "自检失败：历史被改必须 FRESH"
        }
        val asstTc = JSONObject().put("role", "assistant").put("content", "").put("tool_calls", JSONArray().put(
            JSONObject().put("id", "call_1").put("type", "function").put("function", JSONObject().put("name", "get_weather").put("arguments", "{\"city\":\"北京\"}"))))
        val mTc = JSONArray().put(m1.getJSONObject(0)).put(asstTc).put(JSONObject().put("role", "tool").put("tool_call_id", "call_1").put("content", "晴"))
        val planT = planV5Request(mTc, messageChain(mTc), PlanSnap(1, ch1[0], setOf("call_1")))
        check(planT.kind == V5Plan.TOOLS && planT.toolIndices == listOf(2)) { "自检失败：tool_results 增量判定 ${planT.kind}" }
        check(planV5Request(mTc, messageChain(mTc), PlanSnap(1, ch1[0], setOf("call_1", "call_2"))).kind == V5Plan.FRESH) {
            "自检失败：部分工具结果必须回 FRESH"
        }

        // 7. body 结构：after_compaction、续接不带 run_context、raw_rules 放 system
        val fb = buildV5Fresh("m", "prompt", listOf("img1"), caps, "SYS_RULE", "c".repeat(24), "m_abc", "ar-1")
        check(fb.optBoolean("after_compaction") && fb.getJSONObject("run_context").getJSONObject("base_render_context")
            .getJSONArray("raw_rules").getJSONObject(0).getString("content") == "SYS_RULE" &&
            fb.getJSONObject("run_context").getJSONObject("agent").optInt("mode_type") == 2 &&
            fb.getJSONObject("run_context").getJSONObject("agent").optString("agent_type") == "solo_agent_remote") { "自检失败：V5 fresh body 结构" }
        val fbLite = buildV5Fresh("m", "prompt", emptyList(), null, "", "c".repeat(24), "m_abc", "ar-1",
            agentType = "solo_agent_lite", modeType = 0)
        check(fbLite.getJSONObject("run_context").getJSONObject("agent").optInt("mode_type") == 0 &&
            fbLite.getJSONObject("run_context").getJSONObject("agent").optString("agent_type") == "solo_agent_lite") {
            "自检失败：V5 变体参数未写入 fresh body"
        }
        val defaultVariants = variantOrder(null)
        val cachedVariants = variantOrder("solo_agent_remote|0")
        check(defaultVariants.first().key == "solo_agent_remote|2" && defaultVariants.size == 4 &&
            cachedVariants.first().key == "solo_agent_remote|0" && cachedVariants.map { it.key }.toSet() == defaultVariants.map { it.key }.toSet() &&
            variantCacheKey("m", true) == "m|t" && variantCacheKey("m", false) == "m|n" &&
            INPUT_TOKEN_BUDGET == 180_000 && EMERGENCY_INPUT_TOKEN_BUDGET == 100_000) {
            "自检失败：V5 参数变体顺序/缓存键/预算常量"
        }
        val cb = buildV5Cont("ctx_1", hist, "m_abc", "c".repeat(24), "ar-1", toolResults = JSONArray().put(toolResultEntry("tc1", "DeferExecuteTool", "晴")))
        check(cb.optBoolean("after_compaction") && !cb.has("run_context") && cb.getJSONObject("input").getJSONObject("tool_results")
            .getJSONArray("results").getJSONObject(0).optString("tool_name") == "DeferExecuteTool") { "自检失败：V5 续接 body 结构" }

        // 8. 用量跨轮合并：input 取 max、output 累加、total=prompt+completion
        val tot = JSONObject()
        mergeRoundUsage(tot, JSONObject().put("prompt_tokens", 2663).put("completion_tokens", 86).put("cache_read_input_tokens", 0))
        mergeRoundUsage(tot, JSONObject().put("prompt_tokens", 2845).put("completion_tokens", 68).put("cache_read_input_tokens", 120))
        check(tot.getLong("prompt_tokens") == 2845L && tot.getLong("completion_tokens") == 154L &&
            tot.getLong("cache_read_input_tokens") == 120L && tot.getLong("total_tokens") == 2999L) { "自检失败：V5 跨轮用量合并 $tot" }

        // 9. 错误恢复分类与 4011 优先级、V5→V3 回退白名单
        check(TraeAgentV3Upstream.classifyHttpError(403, "{\"code\":4011,\"message\":\"access_rejected [U002]\"}") == "agent:4011_denied")
        check(TraeAgentV3Upstream.classifyHttpError(403, "{\"code\":4011,\"message\":\"rate limited\"}") == "agent:4011")
        check(TraeAgentV3Upstream.classifyHttpError(403, "{\"code\":4030,\"message\":\"access_rejected\"}") == "agent:access_rejected")
        check(TraeAgentV3Upstream.classifyHttpError(400, "{\"code\":400,\"message\":\"access_rejected [U001]\"}") == "agent:context_too_long")
        check(isContextBusyErr("agent:5200000", "") && isContextBusyErr(null, "retry_request"))
        check(isContextRebuildErr("agent:5100010", "") && isContextRebuildErr("agent:5100013", "") &&
            isContextRebuildErr("agent:context_too_long", "") && isContextRebuildErr(null, "rebuild_context") &&
            isContextRebuildErr("agent:4001", "") && isContextRebuildErr("agent:4044", ""))
        check(isContextTooLongErr("agent:context_too_long") && isContextTooLongErr("agent:4026") &&
            isContextTooLongErr("agent:compaction_required") && isContextTooLongErr("agent:4044"))
        check(shouldFallbackV5ToV3("agent:4011") && shouldFallbackV5ToV3("agent:4011_denied") &&
            shouldFallbackV5ToV3("agent:silent") && shouldFallbackV5ToV3("agent:http:503") &&
            shouldFallbackV5ToV3("agent:http:404"))
        check(!shouldFallbackV5ToV3("cancelled") && !shouldFallbackV5ToV3("agent:4008") && !shouldFallbackV5ToV3("agent:access_rejected") &&
            !shouldFallbackV5ToV3("agent:content_security") && !shouldFallbackV5ToV3("agent:image_remote") &&
            !shouldFallbackV5ToV3("agent:context_too_long") && !shouldFallbackV5ToV3("agent:4026"))

        // 9b. 上下文预算：估算口径、按完整轮次裁剪、单条超长保尾、固定部分超预算预判失败
        check(estimateTokens("你好") == 2 && estimateTokens("abcd") == 2 && estimateTokens("abc") == 2 && estimateTokens("😀") == 1) {
            "自检失败：token 估算口径（中文 1 字≈1，其他 0.4/字，emoji 按码点 1）"
        }
        val longMsgs = msgsJson(
            "system" to "规则",
            "user" to ("最早标记" + "旧".repeat(1000)),
            "assistant" to "旧回答",
            "user" to "最新问题",
        )
        val fitted = fitTranscript(longMsgs, 80)
        check(fitted.contains(OMITTED_NOTE) && fitted.contains("最新问题") && !fitted.contains("最早标记")) {
            "自检失败：超预算历史应按完整轮次从最旧开始省略"
        }
        val hugeSingle = msgsJson("user" to ("头部标记" + "中".repeat(300) + "尾部标记"))
        val tailOnly = fitTranscript(hugeSingle, 60)
        check(tailOnly.contains(CUT_START_NOTE) && tailOnly.contains("尾部标记") && !tailOnly.contains("头部标记") &&
            estimateTokens(tailOnly) <= 60) { "自检失败：单条超长消息应保留尾部并带省略提示" }
        val freshFull = buildFreshPrompt(longMsgs, "最新问题", "系统提示", null, TOOL_RULE_FRESH, "", 1200)
        check(freshFull != null && freshFull.contains(OMITTED_NOTE) && freshFull.contains("最新问题") &&
            estimateTokens(freshFull) + estimateTokens("系统提示") + estimateTokens(TOOL_RULE_FRESH) <= 1200) {
            "自检失败：fresh 提示词必须整体落在 token 预算内"
        }
        check(buildFreshPrompt(msgsJson("user" to "你好"), "你好", "超长系统提示".repeat(200), null, "", "", 600) == null) {
            "自检失败：固定部分超预算应直接判定对话过长"
        }

        // 10. 图片解析边界、CRC32 标准测试向量、拒绝远程图
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
        val b64 = Base64.encodeToString(pngBytes, Base64.NO_WRAP)
        val parsedImg = parseDataImage("data:image/png;base64,$b64")
        check(parsedImg != null && parsedImg.ext == "png" && parsedImg.bytes.contentEquals(pngBytes)) { "自检失败：data URL 图片解析" }
        check(parseDataImage("data:image/bmp;base64,$b64") == null && parseDataImage("data:text/plain;base64,$b64") == null) { "自检失败：非法图片 mime 必须拒绝" }
        check(imageSizeError(8L * 1024L * 1024L) == null && imageSizeError(8L * 1024L * 1024L + 1) == "agent:image_too_large") { "自检失败：图片大小边界" }
        check(crc32Hex("123456789".toByteArray(Charsets.US_ASCII)) == "cbf43926") { "自检失败：CRC32 hex 格式" }
        val remoteMsgs = JSONArray().put(JSONObject().put("role", "user").put("content", JSONArray().put(
            JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "https://example.com/a.png")))))
        check(imageUrlsError(listOf("https://example.com/a.png")) == "agent:image_remote" &&
            imageUrlsError(List(5) { "data:image/png;base64,$b64" }) == "agent:image_too_many" &&
            imageUrlsError(listOf("data:image/png;base64,$b64")) == null) { "自检失败：当前轮图片 URL 校验规则" }
        // 历史轮出现过远程图 URL、但本轮是纯文本时，不得误拦当前纯文本请求（历史图只以 [图片] 文本占位）。
        val mixedHist = JSONArray()
            .put(JSONObject().put("role", "user").put("content", JSONArray()
                .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "https://example.com/old.png")))
                .put(JSONObject().put("type", "text").put("text", "旧图"))))
            .put(JSONObject().put("role", "assistant").put("content", "看过旧图了"))
            .put(JSONObject().put("role", "user").put("content", "现在纯文本问一句"))
        check(currentTurnImageUrls(mixedHist, V5Plan.FRESH, 0).isEmpty() &&
            imageUrlsError(currentTurnImageUrls(mixedHist, V5Plan.FRESH, 0)) == null &&
            buildTranscript(mixedHist).contains("[图片]")) { "自检失败：历史远程图不得误拦当前纯文本轮，且 transcript 应含 [图片] 占位" }

        check(retryRule(listOf("Bash")).contains("ToolSearch") && retryRule(emptyList()).isEmpty()) { "自检失败：裸调被拒重试规则" }
        check(shouldReaskEmptyTurn(true, 0L, false, "stop", 0) &&
            !shouldReaskEmptyTurn(true, 0L, false, "stop", MAX_EMPTY_REASKS) &&
            !shouldReaskEmptyTurn(true, 1L, false, "stop", 0) &&
            !shouldReaskEmptyTurn(true, 0L, true, "stop", 0) &&
            !shouldReaskEmptyTurn(true, 0L, false, "length", 0) &&
            !shouldReaskEmptyTurn(false, 0L, false, "stop", 0) &&
            emptyTurnReaskPrompt(true).contains("tool call") && emptyTurnReaskPrompt(false).contains("final answer")) {
            "自检失败：V5 纯思考空回合补问判定"
        }

        synchronized(sessionsLock) { check(sessions.isEmpty()) { "自检失败：自检不应污染会话缓存" } }
        check(variantWinners.isEmpty()) { "自检失败：自检不应污染参数变体缓存" }
    }
}
