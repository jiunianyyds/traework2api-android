package com.example.traework2api

import android.os.SystemClock
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** CN create_agent_task 通道。只转换协议和流，不在 Android 执行任何工具。 */
internal object TraeAgentV3Upstream {
    internal const val HOST = "https://api5-normal.mchost.guru"
    internal const val PATH = "/api/agent/v3/create_agent_task"
    internal const val CLIENT_VERSION = "3.4.38"
    internal const val CLIENT_CODE = "20261124"
    internal const val PREFERENCE_MS = 3_600_000L
    /** V3 create_agent_task 的 prompt token 预算：上游存在约 128k token 的规模门，留足估算余量取 100k。 */
    internal const val INPUT_TOKEN_BUDGET = 100_000
    /**
     * V3 prompt 的 UTF-8 字节预算（保守值）：旧版把 prompt 在 query/user_input/variables 里
     * 重复内嵌 5 份，实测整包约 515KB 即 403 U002；0.4.91 起只保留 variables.input 一份，
     * 请求体大幅缩小，此预算先维持 112KB 兜底并留待后续真号实测再放宽。
     */
    internal const val PROMPT_BYTE_BUDGET = 112_000
    /** create_agent_task 的 available_tool_list 至少 10 项才过准入（2026-12-26 起），统一补到 16 槽。 */
    internal const val TOOL_SLOT_COUNT = 16
    private const val SLOT_PREFIX = "__trae_client_tool_slot_"
    private const val OMITTED_NOTE = "[Earlier messages were omitted to fit the context window.]\n"
    private const val CUT_START_NOTE = "[The start of this message was omitted to fit the context window.]\n"
    private const val MAX_SALT_KEYS = 512
    private const val BASE_KEY_HEX = "6195f24ca4d430f8a4833de7db8dac37d148a084e7464a351ffa68585c16b955"
    private const val OLD_IMAGE = "[历史图片（早前轮次已发过，本轮未重新附上）]"
    /** 首事件后的空闲截止：排队/心跳事件会重置它，正文/思考/工具/用量/完成事件才解除它。 */
    internal const val AGENT_CONTENT_TIMEOUT_MS = 20_000L
    private val random = SecureRandom()
    private val preference = ConcurrentHashMap<String, Long>()
    /** conversation_id 盐表：key 为不含盐的会话 basis，value 轮换次数（0 或不含即沿用旧 conversation_id）。 */
    private val conversationSalts = ConcurrentHashMap<String, Long>()

    internal data class Flat(val prompt: String, val system: String, val firstUser: String)
    internal data class Tools(val list: JSONArray, val names: JSONObject, val declared: LinkedHashSet<String>)
    internal data class Task(val body: JSONObject, val tools: Tools, val convBasis: String)
    internal data class Sealed(val body: String, val pin: String, val at: String)
    internal data class Outbound(val request: Request, val sealed: Sealed)

    private fun bytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }
    private fun hex(raw: ByteArray): String = raw.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun unhex(raw: String): ByteArray = ByteArray(raw.length / 2) {
        raw.substring(it * 2, it * 2 + 2).toInt(16).toByte()
    }
    private fun sha256(raw: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
    private fun id24(): String = hex(bytes(12))

    internal fun machineIdFor(uid: String): String = hex(sha256("trae-cn-machine\u0000\u0000$uid"))

    internal fun isSaasToken(token: String): Boolean {
        val part = token.split('.').takeIf { it.size >= 2 }?.get(1) ?: return false
        return try {
            val payload = JSONObject(String(Base64.decode(part, Base64.URL_SAFE), Charsets.UTF_8))
            payload.optString("scope", "").equals("saas", true) ||
                payload.optJSONObject("data")?.optString("scope", "")?.equals("saas", true) == true
        } catch (_: Exception) { false }
    }

    internal fun eligible(prepared: JSONObject, token: String, uid: String, region: TraeRegion): Boolean =
        region == TraeRegion.CN && uid.isNotBlank() && !isSaasToken(token) && flatten(prepared.optJSONArray("messages")) != null

    private fun preferenceKey(region: TraeRegion, uid: String, model: String = "") =
        "${region.agentHost}\u0000$uid\u0000$model"

    internal fun preferenceActive(
        region: TraeRegion, uid: String, now: Long = SystemClock.elapsedRealtime(), model: String = "",
    ): Boolean {
        val at = preference[preferenceKey(region, uid, model)] ?: return false
        val age = now - at
        return age >= 0 && age < PREFERENCE_MS
    }

    internal fun markSuccess(
        region: TraeRegion, uid: String, now: Long = SystemClock.elapsedRealtime(), model: String = "",
    ) {
        preference[preferenceKey(region, uid, model)] = now
    }

    internal fun clearPreference(region: TraeRegion, uid: String, model: String = "") {
        preference.remove(preferenceKey(region, uid, model))
    }

    internal fun saltFor(basis: String): Long = conversationSalts[basis] ?: 0L

    /** 换一次会话盐：conversation_id 变成新的稳定值，后续同会话沿用新盐；表满时整体清空（最坏只丢连续性）。 */
    internal fun rotateSalt(basis: String): Long {
        if (conversationSalts.size >= MAX_SALT_KEYS && !conversationSalts.containsKey(basis)) conversationSalts.clear()
        val next = (conversationSalts[basis] ?: 0L) + 1L
        conversationSalts[basis] = next
        return next
    }

    private fun conversationBasis(basis: String, salt: Long): String = if (salt == 0L) basis else "$basis|salt=$salt"

    internal fun seal(
        plain: String,
        salt: ByteArray = bytes(8),
        nonce: ByteArray = bytes(12),
        at: Long = System.currentTimeMillis() / 1000,
    ): Sealed {
        require(salt.size == 8 && nonce.size == 12) { "agent-v3 salt/nonce 长度错误" }
        val key = unhex(BASE_KEY_HEX)
        for (i in 0 until 8) key[i] = (key[i].toInt() xor salt[i].toInt()).toByte()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        val atText = at.toString()
        cipher.updateAAD(atText.toByteArray(Charsets.US_ASCII))
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Sealed(
            Base64.encodeToString(nonce + encrypted, Base64.NO_WRAP),
            hex(salt),
            atText,
        )
    }

    internal fun unseal(body: String, pin: String, at: String): String {
        val salt = unhex(pin)
        require(salt.size == 8) { "agent-v3 pin 长度错误" }
        val key = unhex(BASE_KEY_HEX)
        for (i in 0 until 8) key[i] = (key[i].toInt() xor salt[i].toInt()).toByte()
        val blob = Base64.decode(body, Base64.NO_WRAP)
        require(blob.size >= 28) { "agent-v3 密文太短" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, blob.copyOfRange(0, 12)),
        )
        cipher.updateAAD(at.toByteArray(Charsets.US_ASCII))
        return String(cipher.doFinal(blob.copyOfRange(12, blob.size)), Charsets.UTF_8)
    }

    private fun isImage(part: Any?): Boolean {
        val obj = part as? JSONObject ?: return false
        return obj.optString("type") in listOf("image_url", "image", "input_image") || obj.has("image_url")
    }

    private fun parts(content: Any?): List<Any?> = when (content) {
        null, JSONObject.NULL -> emptyList()
        is JSONArray -> (0 until content.length()).map { content.opt(it) }
        else -> listOf(content)
    }

    private fun said(content: Any?): String = parts(content).mapNotNull { part ->
        when {
            isImage(part) -> OLD_IMAGE
            part is String -> part
            part is JSONObject && (part.optString("type") in listOf("text", "input_text", "output_text") ||
                !part.has("type") && part.has("text")) -> {
                val text = part.opt("text")
                when {
                    text != null && text != JSONObject.NULL -> text.toString()
                    part.has("content") && part.opt("content") != JSONObject.NULL -> part.opt("content")?.toString().orEmpty()
                    else -> ""
                }
            }
            else -> ""
        }
    }.filter { it.isNotEmpty() }.joinToString("\n").trim()

    /** 把 OpenAI messages 压成 V3 的纯文本 prompt；`promptBudget > 0` 时按 token 预算裁剪（默认 0 不裁剪）。 */
    internal fun flatten(messages: JSONArray?, promptBudget: Int = 0): Flat? {
        if (messages == null) return null
        var turn = messages.length()
        while (turn > 0 && messages.optJSONObject(turn - 1)?.optString("role")?.lowercase(Locale.US) == "user") turn--
        for (i in turn until messages.length()) {
            if (parts(messages.optJSONObject(i)?.opt("content")).any(::isImage)) return null
        }
        val names = HashMap<String, String>()
        for (i in 0 until messages.length()) {
            val message = messages.optJSONObject(i) ?: continue
            val calls = message.optJSONArray("tool_calls") ?: continue
            for (j in 0 until calls.length()) {
                val call = calls.optJSONObject(j) ?: continue
                val fn = call.optJSONObject("function") ?: call.optJSONObject("function_call")
                val id = call.optString("id", "")
                val name = fn?.optString("name", "")?.trim().orEmpty()
                if (id.isNotEmpty() && name.isNotEmpty()) names[id] = name
            }
        }
        val blocks = ArrayList<String>()
        val system = ArrayList<String>()
        var firstUser = ""
        var sawUser = false
        for (i in 0 until messages.length()) {
            val message = messages.optJSONObject(i) ?: continue
            val role = message.optString("role", "user").lowercase(Locale.US)
            if (role == "system" || role == "developer") {
                said(message.opt("content")).takeIf { it.isNotEmpty() }?.let(system::add)
                continue
            }
            when (role) {
                "user" -> {
                    val text = said(message.opt("content"))
                    if (!sawUser) { firstUser = text; sawUser = true }
                    blocks.add("User: $text")
                }
                "assistant" -> {
                    val text = said(message.opt("content"))
                    val out = StringBuilder(if (text.isNotEmpty()) "Assistant: $text" else "Assistant:")
                    val calls = message.optJSONArray("tool_calls")
                    if (calls != null) for (j in 0 until calls.length()) {
                        val call = calls.optJSONObject(j) ?: continue
                        val fn = call.optJSONObject("function") ?: call.optJSONObject("function_call")
                        val name = fn?.optString("name")?.trim().orEmpty().ifEmpty { call.optString("name").trim() }
                        val rawArgs = fn?.opt("arguments") ?: fn?.opt("args")
                        val args = when (rawArgs) {
                            null, JSONObject.NULL -> ""
                            is String -> rawArgs
                            else -> rawArgs.toString()
                        }
                        out.append("\n[Assistant called tool $name (call_id=${call.optString("id")}) with arguments: $args]")
                    }
                    blocks.add(out.toString())
                }
                "tool", "function" -> {
                    val id = message.optString("tool_call_id", "")
                    val name = message.optString("name", "").trim().ifEmpty { names[id].orEmpty() }
                    blocks.add("Tool result (call_id=$id${if (name.isEmpty()) "" else ", name=$name"}):\n${said(message.opt("content"))}")
                }
                else -> blocks.add("$role: ${said(message.opt("content"))}")
            }
        }
        if (blocks.isEmpty()) return null
        val systemText = system.joinToString("\n\n")
        val prompt = if (promptBudget > 0) fitPrompt(blocks, systemText, promptBudget) else blocks.joinToString("\n\n")
        return Flat(prompt, systemText, firstUser)
    }

    /**
     * 按 token 与 UTF-8 字节双预算裁剪 transcript：先按 `User:` 轮次边界从最旧整轮丢弃并加省略提示；
     * 最新一轮仍超预算时保留尾部并带省略提示。系统提示计入同一口径。
     */
    private fun fitsPrompt(text: String, budgetTokens: Int, budgetBytes: Int): Boolean =
        text.toByteArray(Charsets.UTF_8).size <= budgetBytes &&
            TraeAgentV5Upstream.estimateTokens(text) <= budgetTokens

    private fun fitPrompt(
        blocks: List<String>, systemText: String, budgetTokens: Int,
        budgetBytes: Int = PROMPT_BYTE_BUDGET,
    ): String {
        val budget = budgetTokens - TraeAgentV5Upstream.estimateTokens(systemText)
        val byteBudget = budgetBytes - systemText.toByteArray(Charsets.UTF_8).size
        if (budget <= 0 || byteBudget <= 0) return ""
        val all = blocks.joinToString("\n\n")
        if (fitsPrompt(all, budget, byteBudget)) return all
        val starts = ArrayList<Int>()
        for (i in blocks.indices) if (blocks[i].startsWith("User: ")) starts.add(i)
        if (starts.isEmpty()) starts.add(0)
        for (gi in starts.indices) {
            val body = blocks.subList(starts[gi], blocks.size).joinToString("\n\n")
            val text = if (gi > 0) OMITTED_NOTE + body else body
            if (fitsPrompt(text, budget, byteBudget)) return text
        }
        val newest = blocks.subList(starts.last(), blocks.size).joinToString("\n\n")
        val roomTokens = budget - TraeAgentV5Upstream.estimateTokens(CUT_START_NOTE)
        val roomBytes = byteBudget - CUT_START_NOTE.toByteArray(Charsets.UTF_8).size
        if (roomTokens <= 0 || roomBytes <= 0) return ""
        return CUT_START_NOTE + tailByLimits(newest, roomTokens, roomBytes)
    }

    /** 保留尾部直到 token 或 UTF-8 字节任一预算将超；按码点回退，不会截断代理对。 */
    private fun tailByLimits(text: String, budgetTokens: Int, budgetBytes: Int): String {
        var at = text.length
        var cost = 0.0
        var bytes = 0
        while (at > 0) {
            val cp = text.codePointBefore(at)
            val c = when {
                cp in 0x2E80..0x9FFF || cp in 0xF900..0xFAFF || cp in 0xFE30..0xFE4F ||
                    cp in 0xFF00..0xFFEF || cp in 0x20000..0x2FA1F || cp >= 0x10000 -> 1.0
                else -> 0.4
            }
            val b = when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            if (cost + c > budgetTokens || bytes + b > budgetBytes) break
            cost += c
            bytes += b
            at -= Character.charCount(cp)
        }
        return text.substring(at)
    }

    private val EMPTY_SCHEMA = "{\"type\":\"object\",\"properties\":{}}"

    internal fun toolsOf(prepared: JSONObject): Tools {
        val empty = Tools(JSONArray(), JSONObject(), linkedSetOf())
        if (prepared.optString("tool_choice").equals("none", true)) return empty
        val source = prepared.optJSONArray("tools") ?: return empty
        val choice = when (val raw = prepared.opt("tool_choice")) {
            is JSONObject -> raw.optJSONObject("function")?.optString("name") ?: raw.optString("name", "")
            is String -> raw.takeUnless { it in listOf("", "auto", "required", "any") }.orEmpty()
            else -> ""
        }
        val declared = linkedSetOf<String>()
        val tools = JSONArray()
        for (i in 0 until source.length()) {
            val item = source.optJSONObject(i) ?: continue
            val fn = item.optJSONObject("function") ?: item
            val name = fn.optString("name", "").trim()
            if (name.isEmpty() || !declared.add(name) || choice.isNotEmpty() && name != choice) {
                if (choice.isNotEmpty() && name != choice) declared.remove(name)
                continue
            }
            val rawSchema = fn.opt("parameters")
            val schema = when (rawSchema) {
                null, JSONObject.NULL -> EMPTY_SCHEMA
                is String -> try {
                    when (JSONTokener(rawSchema).nextValue()) {
                        is JSONObject, is JSONArray -> rawSchema
                        else -> EMPTY_SCHEMA
                    }
                } catch (_: Exception) { EMPTY_SCHEMA }
                else -> rawSchema.toString()
            }
            tools.put(JSONObject()
                .put("name", name)
                .put("full_label", "client_$name")
                .put("description", fn.optString("description", ""))
                .put("input_schema", schema))
        }
        if (tools.length() == 0) return empty
        val list = JSONArray().put(JSONObject()
            .put("server_name", "client")
            .put("defer_loading_server_name", "client")
            .put("tools", tools))
        val names = JSONObject().put("client", JSONArray(declared.toList()))
        return Tools(list, names, declared)
    }

    /**
     * create_agent_task 的 available_tool_list：2026-12-26 起上游要求至少 10 项，
     * 否则 403 `{"code":4011,"message":"access_rejected [U002]"}`。
     * 真实工具按 `client_<name>` 优先填入，不足 16 项用 `__trae_client_tool_slot_N` 占位名补齐
     * （占位名不在 declared 中，响应侧的工具调用按未声明工具丢弃，不会暴露给下游）。
     */
    internal fun availableToolList(tools: Tools): JSONArray {
        val out = JSONArray()
        for (name in tools.declared) out.put("client_$name")
        var i = 0
        while (out.length() < TOOL_SLOT_COUNT) out.put(SLOT_PREFIX + i++)
        return out
    }

    private fun stableUuid(basis: String): String {
        val raw = sha256(basis).copyOf(16)
        raw[6] = ((raw[6].toInt() and 0x0f) or 0x40).toByte()
        raw[8] = ((raw[8].toInt() and 0x3f) or 0x80).toByte()
        val h = hex(raw)
        return "${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20)}"
    }

    private fun day(now: Date): Pair<String, String> {
        val zone = TimeZone.getTimeZone("Asia/Shanghai")
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = zone }.format(now)
        val stamp = SimpleDateFormat("yyyyMMdd 00:00:00, EEEE", Locale.US).apply { timeZone = zone }.format(now)
        return date to stamp
    }

    private fun variables(deviceId: String, model: String, flat: Flat, now: Date): JSONObject {
        val (date, stamp) = day(now)
        return JSONObject()
            .put("agent_name", "Agent").put("agent_type", "solo_agent").put("is_solo_mode", true)
            .put("is_in_chat_mode", false).put("is_in_plan_v2", true).put("finish_tool_name", "finish")
            .put("response_can_be_text", true).put("native_function_call", true).put("is_auto_mode", false)
            .put("powered_by", model).put("date", date).put("current_time", stamp).put("user_timezone", "Asia/Shanghai")
            .put("workspace_folder", "").put("workspace_folders", "").put("workspace_rule", "").put("global_rule", "")
            .put("left_turns", JSONObject.NULL).put("enable_multi_agent_reader", false).put("sub_agents", JSONObject.NULL)
            .put("parent_agent_instruction", JSONObject.NULL).put("user_auto_run_prompt", JSONObject.NULL)
            .put("custom_agent_prompt", if (flat.system.isEmpty()) JSONObject.NULL else flat.system)
            .put("system_type", "Windows").put("locale", "zh-cn").put("language_settings", "zh-cn")
            .put("environment_context", "").put("os_version", "Windows 11 Pro").put("available_commands", JSONObject.NULL)
            .put("actived_environments", "").put("supported_environments", "").put("init_env_enabled", "true")
            .put("has_terminal_info", true).put("max_terminals_count", 5).put("available_terminals_count", 0)
            .put("available_terminals", "<available_terminal>\nNo available terminals. Running command will automatically create a new terminal.\n</available_terminal>")
            .put("terminal_shell_type", "powershell7+").put("memory_info", JSONObject.NULL)
            .put("project_chat_memory_folder", "").put("chat_memory_folder", "").put("project_id_for_chat_memory", "")
            .put("enable_chat_memory_with_history", false).put("enable_todo_list", true).put("empty_todo_list", true)
            .put("current_filename", "").put("brand", "Trae").put("hash_workspace", false).put("hash_code", 0)
            .put("hash_file", 0).put("hash_folder", 0).put("is_command", false).put("identifier", "")
            .put("is_inline_chat", false).put("badge_clickable", true).put("workspace_path", "")
            .put("file_path", JSONObject.NULL).put("is_workspace_folder_changed", false).put("is_worktree", false)
            .put("home_dir", "").put("unique_user_id", deviceId).put("workspace_id", "").put("user_data_dir", "")
            .put("skills_dir", JSONObject.NULL).put("vm_session_base_dir", JSONObject.NULL).put("work_dir", JSONObject.NULL)
            .put("upload_dir", JSONObject.NULL).put("design_libraries_dir", JSONObject.NULL)
            .put("enable_terminal_tool", JSONObject.NULL).put("enable_plan_mode", JSONObject.NULL).put("language", "")
            .put("raw_input", "").put("input", flat.prompt).put("doc_type", "")
            .put("sandbox_mode_enabled", "true").put("sandbox_filesystem_config", "")
            .put("sandbox_network_config", JSONObject.NULL).put("ralph_loop_context", JSONObject.NULL)
            .put("is_scheduled_task", JSONObject.NULL)
    }

    private val TOOL_NAME_SEPARATORS = Regex("[\\s_.-]+")

    private fun plainToolName(name: String): String = name.lowercase(Locale.US).replace(TOOL_NAME_SEPARATORS, "")

    internal fun buildTask(
        prepared: JSONObject,
        token: String,
        uid: String,
        now: Date = Date(),
        randomId: () -> String = ::id24,
        sessionId: String? = null,
    ): Task? {
        val flat = flatten(prepared.optJSONArray("messages"), INPUT_TOKEN_BUDGET) ?: return null
        val model = prepared.optString("config_name", prepared.optString("model"))
        val deviceId = TraeUpstream.deviceIdFor(uid)
        val tools = toolsOf(prepared)
        val prompt = if (tools.declared.isEmpty()) flat.prompt else flat.prompt +
            "\n\nAvailable tools: ${tools.declared.joinToString(", ")}.\n" +
            "Only these can be run in this conversation. Call a listed tool by its listed name, as client_<name>, or through run_mcp with server_name \"client\" and tool_name set to a listed name. Do not call any other tool, even if an earlier turn made one."
        val explicitSession = prepared.optString("session_id", "").trim()
        val first = prepared.optJSONArray("messages")?.optJSONObject(0)?.toString().orEmpty()
        val basis = if (explicitSession.isNotEmpty()) "agent-v3-session|$uid|$explicitSession"
        else "agent-v3-first|$uid|${flat.firstUser.ifEmpty { first }}"
        val rawRules = if (flat.system.isEmpty()) JSONArray() else JSONArray().put(JSONObject()
            .put("file_path", "SYSTEM_INSTRUCTIONS.md").put("content", flat.system).put("rule_type", "always_apply"))
        val body = JSONObject()
            .put("agent_id", JSONObject.NULL).put("tunnel_id", JSONObject.NULL).put("is_custom_model", false)
            .put("provider", "").put("conversation_id", stableUuid(conversationBasis(basis, saltFor(basis)))).put("session_id", sessionId ?: randomId())
            .put("user_id", uid).put("device_id", deviceId).put("ide_version", CLIENT_VERSION)
            .put("plugin_channel", "stable_cn").put("agent_type", "solo_agent").put("function", "solo_agent")
            .put("config_name", model).put("model_name", model).put("config_source", 1).put("agent_version", "v3")
            .put("mode_type", 2).put("is_solo_mode", true).put("session_type", "side_chat")
            .put("permission_profile_id", "auto_approval")
            .put("extra", JSONObject().put("auth_token", token).put("user_scope", "marscode"))
            // prompt 只在 render_context.variables.input 内嵌一份（2026-12-30 社区实测：query/user_input
            // 再重复 4 份会把整包顶过上游体积门 403 U002，star-power0/Trae2api-cn 已同样改单份）。
            .put("query", "")
            .put("user_input", JSONObject().put("id", randomId())
                .put("messages", JSONArray()).put("query", ""))
            .put("history_id_list", JSONArray()).put("missing_history", JSONObject.NULL)
            .put("available_tool_list", availableToolList(tools)).put("mcp_tool_list", tools.list).put("mcp_tool_name", tools.names)
            .put("render_context", JSONObject().put("variables", variables(deviceId, model, flat.copy(prompt = prompt), now).toString())
                .put("references", JSONObject()))
            .put("request_seq", 1).put("queue_id", JSONObject.NULL).put("custom_agent_list", JSONArray())
            .put("custom_subagent_info", JSONObject())
            .put("extra_config", JSONObject()
                .put("disable_parallel_agent", true).put("enable_todo_list", true).put("enable_core_memory", false)
                .put("enable_ask_user_question_tool_user_config", true).put("enable_init_command_user_config", false)
                .put("enable_chat_memory_user_config", false).put("enable_cloud_memory_client_config", false)
                .put("disable_exit_plan_mode_tool", true).put("visible_session_ids", JSONObject.NULL)
                .put("hooks_configured", false))
            .put("skill_list", JSONArray()).put("skill_list_changed", false).put("access_type", 0)
            .put("is_remote_req", false).put("mcp_folder_base_path", "")
            .put("enable_decouple_model_extra_config", true).put("history_message_limit", 600)
            .put("raw_rules", rawRules)
        return Task(body, tools, basis)
    }

    internal fun outbound(
        task: Task,
        token: String,
        uid: String,
        salt: ByteArray = bytes(8),
        nonce: ByteArray = bytes(12),
        at: Long = System.currentTimeMillis() / 1000,
        nowMs: Long = System.currentTimeMillis(),
        trace: String = hex(bytes(16)),
        span: String = hex(bytes(8)),
        requestId: String = UUID.randomUUID().toString(),
        traeRequestId: String = UUID.randomUUID().toString(),
    ): Outbound {
        val sealed = seal(task.body.toString(), salt, nonce, at)
        val brand = URLEncoder.encode(TraeUpstream.DEVICE_BRAND, "UTF-8").replace("+", "%20")
        val request = Request.Builder().url(HOST + PATH)
            .post(sealed.body.toRequestBody("application/json".toMediaType()))
            .header("Content-Type", "application/json").header("Accept", "text/event-stream")
            .header("User-Agent", "TraeClient/TTNet").header("Authorization", "Cloud-IDE-JWT $token")
            .header("X-Cloudide-Token", token).header("X-Ide-Token", token).header("X-Uid", uid)
            .header("X-App-Id", TraeUpstream.APP_ID)
            .header("App-Version", CLIENT_VERSION).header("X-App-Version", CLIENT_VERSION)
            .header("X-Ide-Version", CLIENT_VERSION).header("X-Ide-Version-Code", CLIENT_CODE)
            .header("X-App-Version-Code", CLIENT_CODE).header("X-Ide-Version-Type", "stable")
            .header("X-Plugin-Channel", "stable_cn").header("Package-Type", "stable_cn")
            .header("X-Device-Id", TraeUpstream.deviceIdFor(uid)).header("X-Machine-Id", machineIdFor(uid))
            .header("X-Device-Type", "windows").header("X-Device-Cpu", "Intel")
            .header("X-OS-Version", "Windows 11 Pro").header("X-Device-Brand", brand)
            .header("Request-Traffic-Type", "prod").header("X-User-Region", "CN")
            .header("X-Harness", "1").header("X-Bridge-Transport", "aha").header("X-Agent-Host-Type", "0")
            .header("X-Lgw-Req-Sdk-Type", "3").header("X-Custom-Trace-Id", trace)
            .header("Traceparent", "00-$trace-$span-01").header("X-Flow-Traceparent", "04-$trace-$span-01")
            .header("X-Request-Id", "req_$requestId").header("X-Trae-Request-Id", traeRequestId)
            .header("X-Request-Pin", sealed.pin).header("X-Requested-At", sealed.at)
            .header("X-Helios", "1:$trace:$span").header("X-Medusa", "m${trace.take(16)}")
            .header("X-Requested-At-Ms", nowMs.toString()).build()
        return Outbound(request, sealed)
    }

    /**
     * 把 HTTP 非 2xx 响应体里的上游业务码归类为统一的 `agent:*` 错误码（供 V3 与 V5 共用）。
     * 4011 的 message 带 "access_rejected [U002]" 属于账号×端点准入拒绝，归为 `agent:4011_denied`
     * （V5 不刷同号重试，网关仍保留单次 V3 兜底）；普通 4011 仍归 `agent:4011`。
     * `U001` 是长上下文门槛，归为 `agent:context_too_long`，与账号风控 U002 区分。
     */
    internal fun classifyHttpError(http: Int, raw: String): String {
        val j = runCatching { JSONObject(raw.take(8192)) }.getOrNull()
        val nested = j?.optJSONObject("error")
        val codeVal = if (j != null && j.has("code") && !j.isNull("code")) j.opt("code") else nested?.opt("code")
        val codeText = codeVal?.toString()?.trim().orEmpty()
        val msg = ((j?.optString("message") ?: "") + " " + (nested?.optString("message") ?: "") + " " +
            (nested?.optString("code")?.toString() ?: "") + " " + codeText)
        val codeNum = codeText.toLongOrNull()
        if (codeNum == 4011L) {
            return if (msg.contains("access_rejected", ignoreCase = true) || msg.contains("U002", ignoreCase = true)) {
                "agent:4011_denied"
            } else "agent:4011"
        }
        if (msg.contains("U001", ignoreCase = true) || msg.contains("compaction_required", ignoreCase = true) ||
            msg.contains("context_length_exceeded", ignoreCase = true)) {
            return "agent:context_too_long"
        }
        if (codeNum == 4008L || codeNum == 1008L) return "agent:4008"
        if (codeNum == 1005L) return "agent:1005"
        if (msg.contains("U002", ignoreCase = true) || msg.contains("access_rejected", ignoreCase = true)) {
            return "agent:access_rejected"
        }
        if (codeNum != null) return "agent:$codeNum"
        return "agent:http:$http"
    }

    fun chat(
        prepared: JSONObject,
        token: String,
        uid: String,
        client: OkHttpClient,
        out: (String) -> Unit,
        cancel: CancelSignal?,
        onResult: (JSONObject?, String?) -> Unit,
        attempt: Attempt? = null,
        onQueue: (Int) -> Unit = {},
        onQueueEnd: () -> Unit = {},
    ) {
        var settled = false
        val settle: (JSONObject?, String?) -> Unit = { usage, error ->
            if (!settled) { settled = true; onResult(usage, error) }
        }
        if (cancel?.isCancelled == true) { settle(null, "cancelled"); return }
        var watchdog: FirstEventWatchdog? = null
        var contentWatchdog: IdleWatchdog? = null
        var saltRetried = false
        try {
            while (true) {
                var emittedChoice = false
                val trackedOut: (String) -> Unit = { s ->
                    if (s.contains("\"choices\"")) emittedChoice = true
                    out(s)
                }
                var usage: JSONObject? = null
                var err: String? = null
                val task = buildTask(prepared, token, uid, sessionId = attempt?.sessionId)
                if (task == null) { settle(null, "agent:ineligible"); return }
                val call = client.newCall(outbound(task, token, uid).request)
                cancel?.register(call)
                val wd = FirstEventWatchdog(TraeUpstream.AGENT_FIRST_EVENT_TIMEOUT_MS) { runCatching { call.cancel() } }
                watchdog = wd
                val cwd = IdleWatchdog(AGENT_CONTENT_TIMEOUT_MS) { runCatching { call.cancel() } }
                contentWatchdog = cwd
                try {
                    call.execute().use { response ->
                        if (!response.isSuccessful) {
                            attempt?.diag = TraeUpstream.diagHeaders(response.headers)
                            val errBody = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
                            err = classifyHttpError(response.code, errBody)
                        } else {
                            val reader = BufferedReader(InputStreamReader(response.body!!.byteStream(), Charsets.UTF_8))
                            consume(reader, prepared.optString("model"), task.tools.declared, trackedOut, cancel, { u, e ->
                                usage = u
                                err = mapSilentError(
                                    e, wd.timedOut, attempt?.firstEvent == true,
                                    cancel?.isCancelled == true, "agent:silent",
                                )
                            }, onFirstEvent = {
                                wd.firstEvent()
                                attempt?.onFirstEvent()
                            }, onProgress = {
                                cwd.disarm()
                            }, onActivity = {
                                cwd.kick()
                            }, onQueue = onQueue, onQueueEnd = onQueueEnd)
                        }
                    }
                } finally {
                    wd.disarm()
                    cwd.disarm()
                    cancel?.unregister(call)
                }
                // 普通 4011 且尚未输出任何 choices：换一个 conversation_id 同请求重试一次（防中毒会话一直 4011）。
                // U002 准入拒绝（agent:4011_denied）不重试。
                if (err == "agent:4011" && !saltRetried && !emittedChoice && cancel?.isCancelled != true) {
                    saltRetried = true
                    rotateSalt(task.convBasis)
                    continue
                }
                settle(usage, err)
                return
            }
        } catch (e: Exception) {
            if (contentWatchdog?.timedOut == true) {
                settle(null, "agent:stalled")
            } else {
                settle(null, mapSilentError(
                    "agent:exception:${e.javaClass.simpleName}",
                    watchdog?.timedOut == true, attempt?.firstEvent == true,
                    cancel?.isCancelled == true, "agent:silent",
                ))
            }
        }
    }

    private data class PendingCall(val key: String, var id: String, var name: String, val pieces: ArrayList<Any?>)

    internal fun mergeArgs(pieces: List<Any?>): JSONObject {
        data class Value(var string: String = "", var raw: Any? = null, var isString: Boolean = false)
        val values = LinkedHashMap<String, Value>()
        for (piece in pieces) {
            val obj = when (piece) {
                is JSONObject -> piece
                is String -> try { JSONTokener(piece).nextValue() as? JSONObject } catch (_: Exception) { null }
                else -> null
            } ?: continue
            for (key in obj.keys()) {
                val value = values.getOrPut(key) { Value() }
                val incoming = obj.opt(key)
                if (incoming is String) {
                    if (incoming.isEmpty()) continue
                    value.isString = true
                    value.string = if (value.string.isNotEmpty() && incoming.startsWith(value.string)) incoming
                    else value.string + incoming
                } else value.raw = incoming
            }
        }
        val out = JSONObject()
        for ((key, value) in values) when {
            value.isString -> out.put(key, value.string)
            value.raw != null -> out.put(key, value.raw)
        }
        return out
    }

    private fun errorCode(data: JSONObject): String {
        val nested = data.optJSONObject("error")
        val raw = if (data.has("code") && !data.isNull("code")) data.opt("code") else nested?.opt("code")
        if (raw == null || raw.toString().isBlank() || raw.toString() == "null") return "unknown"
        // 与 HTTP 级分类保持同一口径：流内 4011 + access_rejected [U002] 也归 4011_denied，U001/compaction 归 context_too_long。
        return classifyHttpError(200, data.toString()).removePrefix("agent:")
    }

    private fun stringValue(data: JSONObject, key: String): String = (data.opt(key) as? String)?.trim().orEmpty()

    private fun writeChunk(id: String, model: String, delta: JSONObject, finish: String?, usage: JSONObject?): String {
        val choice = JSONObject().put("index", 0).put("delta", delta)
        if (finish != null) choice.put("finish_reason", finish)
        val chunk = JSONObject().put("id", id).put("object", "chat.completion.chunk")
            .put("created", System.currentTimeMillis() / 1000).put("model", model)
            .put("choices", JSONArray().put(choice))
        if (usage != null) chunk.put("usage", usage)
        return "data: ${chunk.toString()}\n\n"
    }

    private fun optNum(obj: JSONObject?, vararg keys: String): Long? {
        if (obj == null) return null
        for (k in keys) if (obj.has(k) && !obj.isNull(k)) return obj.optLong(k, 0L)
        return null
    }

    private fun turnUsage(merged: JSONObject?, segments: List<JSONObject>): JSONObject? {
        if (merged == null || segments.size < 2) return merged
        val each = ArrayList<JSONObject>()
        for (s in segments) {
            val p = optNum(s, "prompt_tokens", "input_tokens")
            if (each.isNotEmpty() && p != null && p == optNum(each.last(), "prompt_tokens", "input_tokens")) {
                val prev = JSONObject(each.last().toString())
                for (key in s.keys()) prev.put(key, s.opt(key))
                each[each.lastIndex] = prev
            } else each.add(s)
        }
        if (each.size < 2) return merged
        val prompt = optNum(each.first(), "prompt_tokens", "input_tokens") ?: return merged
        var completion = 0L
        var reasoning = 0L
        for (s in each) {
            completion += optNum(s, "completion_tokens", "output_tokens") ?: 0L
            reasoning += optNum(s, "reasoning_tokens") ?: optNum(s.optJSONObject("completion_tokens_details"), "reasoning_tokens") ?: 0L
        }
        val out = JSONObject(each.first().toString())
        out.put("prompt_tokens", prompt)
        out.put("completion_tokens", completion)
        out.put("total_tokens", prompt + completion)
        if (reasoning > 0L) {
            val details = out.optJSONObject("completion_tokens_details") ?: JSONObject()
            details.put("reasoning_tokens", reasoning)
            out.put("completion_tokens_details", details)
        }
        return out
    }

    internal fun consume(
        reader: BufferedReader,
        model: String,
        declared: Set<String>,
        out: (String) -> Unit,
        cancel: CancelSignal? = null,
        onResult: (JSONObject?, String?) -> Unit,
        onFirstEvent: (() -> Unit)? = null,
        onProgress: (() -> Unit)? = null,
        onActivity: (() -> Unit)? = null,
        onQueue: ((Int) -> Unit)? = null,
        onQueueEnd: (() -> Unit)? = null,
    ) {
        val id = "chatcmpl-${System.currentTimeMillis()}"
        val calls = LinkedHashMap<String, PendingCall>()
        val usageSegments = ArrayList<JSONObject>()
        var usage: JSONObject? = null
        var finish = ""
        var done = false
        var text = false
        var wrote = false
        var completed: Boolean? = null
        var settled = false
        var wroteDone = false
        fun settle(u: JSONObject?, e: String?) { if (!settled) { settled = true; onResult(u, e) } }
        fun emit(delta: JSONObject, fin: String? = null, u: JSONObject? = null) {
            if (cancel?.isCancelled == true) return
            out(writeChunk(id, model, delta, fin, u)); wrote = true
        }
        var queueEnded = false
        fun endQueue() {
            if (!queueEnded) {
                queueEnded = true
                onQueueEnd?.invoke()
            }
        }
        fun markProgress() {
            onProgress?.invoke()
            endQueue()
        }
        fun fail(code: String) { endQueue(); settle(null, "agent:$code") }

        fun dispatch(event: String, raw: String) {
            if (raw.isBlank()) return
            val data = try { JSONTokener(raw).nextValue() as? JSONObject } catch (_: Exception) { null }
            if (event == "error") { fail(if (data != null) errorCode(data) else "unknown"); return }
            if (data == null) return
            if (event.isEmpty() && (data.has("code") || data.has("error")) && !data.has("thought") && !data.has("content")) {
                fail(errorCode(data)); return
            }
            when (event) {
                "queue_begin", "progress_notice" -> onActivity?.invoke()
                "request_wait_in_queue" -> {
                    onActivity?.invoke()
                    val pos = data.optLong("position", 0L)
                    if (pos > 0L) onQueue?.invoke((pos - 1).coerceAtLeast(0L).toInt())
                }
                "thought", "output", "message" -> {
                    val reasoning = data.opt("reasoning_content") as? String
                    val response = data.opt("response")
                    val value = if (event == "thought") data.opt("thought")
                    else if (response != null && response != JSONObject.NULL) response else data.opt("content")
                    if (!reasoning.isNullOrEmpty() || (value is String && value.isNotEmpty())) markProgress()
                    if (!reasoning.isNullOrEmpty()) emit(JSONObject().put("reasoning_content", reasoning))
                    if (value is String && value.isNotEmpty()) { text = true; emit(JSONObject().put("content", value)) }
                }
                "tool_call" -> {
                    val callId = listOf("toolcall_id", "tool_call_id", "toolCallId")
                        .firstNotNullOfOrNull { stringValue(data, it).ifEmpty { null } }.orEmpty()
                    val name = stringValue(data, "tool_name").ifEmpty { stringValue(data, "name") }
                    if (callId.isEmpty() && name.isEmpty()) return
                    markProgress()
                    val key = callId.ifEmpty { "name:$name" }
                    val pending = calls.getOrPut(key) { PendingCall(key, callId.ifEmpty { "call_${UUID.randomUUID()}" }, name, ArrayList()) }
                    if (name.isNotEmpty()) pending.name = name
                    val args = when {
                        data.has("arguments") -> data.opt("arguments")
                        data.has("args") -> data.opt("args")
                        else -> null
                    }
                    if (args != null && args != JSONObject.NULL && args != "") pending.pieces.add(args)
                }
                "token_usage" -> {
                    markProgress()
                    val incoming = data.optJSONObject("usage") ?: data
                    val merged = usage ?: JSONObject()
                    for (key in incoming.keys()) merged.put(key, incoming.opt(key))
                    usage = merged
                    if (optNum(incoming, "prompt_tokens", "input_tokens", "completion_tokens", "output_tokens") != null) {
                        usageSegments.add(JSONObject(incoming.toString()))
                    }
                }
                "turn_completion", "done", "chat_done" -> {
                    markProgress()
                    done = true
                    if (data.has("task_completion")) completed = data.optBoolean("task_completion")
                    finish = when (data.optString("finish_reason", data.optString("stop_reason", "")).trim().lowercase(Locale.US)) {
                        "end_turn", "stop" -> "stop"
                        "tool_use", "tool_calls" -> "tool_calls"
                        "max_tokens", "length" -> "length"
                        "content_filter" -> "content_filter"
                        else -> finish
                    }
                }
            }
        }

        var event = ""
        val data = StringBuilder()
        var firstEventSeen = false
        fun markFirstEvent() {
            if (!firstEventSeen) { firstEventSeen = true; onFirstEvent?.invoke() }
        }
        fun flush() {
            if (event.isNotEmpty() || data.isNotEmpty()) markFirstEvent()
            if (data.isNotEmpty()) dispatch(event, data.toString())
            event = ""; data.setLength(0)
        }
        while (!settled) {
            if (cancel?.isCancelled == true) { settle(null, "cancelled"); return }
            val line = reader.readLine() ?: break
            when {
                line.isEmpty() -> flush()
                line.startsWith("event:") -> event = line.removePrefix("event:").trim()
                line.startsWith("data:") -> {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.removePrefix("data:").trimStart())
                }
                line.startsWith(":") -> Unit
                line.trim().startsWith("{") && event.isEmpty() -> data.append(line.trim())
            }
        }
        if (!settled) flush()
        if (settled) return
        if (cancel?.isCancelled == true) { settle(null, "cancelled"); return }
        if (!done) {
            if (wrote && !wroteDone) { out("data: [DONE]\n\n"); wroteDone = true }
            settle(null, "interrupted"); return
        }
        val openAiCalls = JSONArray()
        var index = 0
        for (pending in calls.values) {
            val args = mergeArgs(pending.pieces)
            val innerName: String
            val raw: Any?
            if (pending.name == "run_mcp") {
                if (args.optString("server_name") != "client") continue
                innerName = stringValue(args, "tool_name").ifEmpty { stringValue(args, "name") }
                raw = args.opt("args") ?: args.opt("arguments")
            } else {
                innerName = pending.name
                raw = args
            }
            var inner = innerName
            if (inner !in declared && inner.startsWith("client_") && inner.removePrefix("client_") in declared) {
                inner = inner.removePrefix("client_")
            }
            // ponytail: 只按 client_ 前缀与大小写/分隔符归一后的唯一匹配认工具名，不校验参数 schema；出现误映射时再接 tools 的 input_schema 校验。
            if (inner.isNotEmpty() && inner !in declared) {
                val plain = plainToolName(inner)
                val same = declared.filter { plainToolName(it) == plain }
                if (same.size == 1) inner = same[0]
            }
            if (inner !in declared) continue
            val innerArgs = when (raw) {
                is JSONObject -> raw
                is String -> try { JSONObject(raw) } catch (_: Exception) {
                    if (runCatching { JSONArray(raw) }.isSuccess) JSONObject()
                    else JSONObject().put("arguments", raw)
                }
                else -> JSONObject()
            }
            openAiCalls.put(JSONObject().put("index", index++).put("id", pending.id).put("type", "function")
                .put("function", JSONObject().put("name", inner).put("arguments", innerArgs.toString())))
        }
        if (!text && openAiCalls.length() == 0) {
            fail(if (completed == false) "unfinished" else "empty"); return
        }
        if (openAiCalls.length() > 0) emit(JSONObject().put("tool_calls", openAiCalls))
        val finalFinish = if (openAiCalls.length() > 0 && finish != "length") "tool_calls" else finish.ifEmpty { "stop" }
        val normalized = turnUsage(usage, usageSegments)?.let(TraeUpstream::normalizeUsage)
        if (cancel?.isCancelled == true) { settle(null, "cancelled"); return }
        emit(JSONObject(), finalFinish, normalized)
        if (cancel?.isCancelled == true) { settle(null, "cancelled"); return }
        out("data: [DONE]\n\n"); wroteDone = true
        settle(normalized, null)
    }

    internal fun selfCheck() {
        val salt = ByteArray(8) { it.toByte() }
        val nonce = ByteArray(12) { it.toByte() }
        val sealed = seal("{\"hello\":\"world\"}", salt, nonce, 1_700_000_000L)
        check(sealed.body == "AAECAwQFBgcICQoLxWu/Gu71sow70S4EH04bt4IjhTvVsuLR5pyDqsUVJVsS") { "自检失败：agent-v3 AES 固定向量" }
        check(sealed.pin == "0001020304050607" && unseal(sealed.body, sealed.pin, sealed.at) == "{\"hello\":\"world\"}") {
            "自检失败：agent-v3 pin/解密往返"
        }
        check(runCatching { unseal(sealed.body, sealed.pin, "1700000001") }.isFailure &&
            runCatching { unseal(sealed.body, "0001020304050608", sealed.at) }.isFailure) {
            "自检失败：agent-v3 AAD/pin 篡改必须失败"
        }

        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "be brief"))
            .put(JSONObject().put("role", "developer").put("content", JSONArray()
                .put(JSONObject().put("type", "text").put("text", "and kind"))))
            .put(JSONObject().put("role", "user").put("content", JSONArray()
                .put(JSONObject().put("type", "text").put("text", "look"))
                .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:x")))))
            .put(JSONObject().put("role", "assistant").put("tool_calls", JSONArray().put(JSONObject()
                .put("id", "c1").put("function_call", JSONObject().put("name", "weather").put("arguments", "{\"city\":\"Rome\"}")))))
            .put(JSONObject().put("role", "tool").put("tool_call_id", "c1").put("content", "sunny"))
            .put(JSONObject().put("role", "user").put("content", "again"))
        val flat = flatten(messages)!!
        check(flat.system == "be brief\n\nand kind" && flat.prompt.contains(OLD_IMAGE) &&
            flat.prompt.contains("Assistant called tool weather") && flat.prompt.contains("name=weather") &&
            flat.prompt.endsWith("User: again")) { "自检失败：agent-v3 history flatten" }
        val currentImage = JSONArray().put(JSONObject().put("role", "user").put("content", JSONArray()
            .put(JSONObject().put("type", "input_image"))))
        check(flatten(currentImage) == null && flatten(JSONArray()) == null) { "自检失败：当前图片必须排除 agent-v3" }

        // V3 预算裁剪：按 User: 轮次边界从最旧整轮省略；单条超长保尾；默认（预算 0）不裁剪
        val manyTurns = JSONArray()
            .put(JSONObject().put("role", "user").put("content", "最早标记" + "旧".repeat(200)))
            .put(JSONObject().put("role", "assistant").put("content", "旧回答"))
            .put(JSONObject().put("role", "user").put("content", "最新问题"))
        val trimmedFlat = flatten(manyTurns, 80)!!
        check(trimmedFlat.prompt.contains(OMITTED_NOTE) && trimmedFlat.prompt.contains("最新问题") &&
            !trimmedFlat.prompt.contains("最早标记") &&
            TraeAgentV5Upstream.estimateTokens(trimmedFlat.prompt) <= 80) {
            "自检失败：agent-v3 预算裁剪应从最旧整轮省略"
        }
        val singleHuge = JSONArray().put(JSONObject().put("role", "user")
            .put("content", "头部标记" + "中".repeat(300) + "尾部标记"))
        val tailFlat = flatten(singleHuge, 60)!!
        check(tailFlat.prompt.contains(CUT_START_NOTE) && tailFlat.prompt.contains("尾部标记") &&
            !tailFlat.prompt.contains("头部标记") && TraeAgentV5Upstream.estimateTokens(tailFlat.prompt) <= 60) {
            "自检失败：agent-v3 单条超长必须保尾并带省略提示"
        }
        check(flatten(manyTurns)!!.prompt.contains("最早标记")) { "自检失败：默认预算 0 时 flatten 不得裁剪" }
        // 字节预算：V3 请求体多份内嵌 prompt，实测单份 UTF-8 超过约 128KB（整包约 515KB）会 403 U002
        val byteTrimmed = fitPrompt(listOf("User: 头部标记" + "中".repeat(220) + "尾部标记"), "", INPUT_TOKEN_BUDGET, 300)
        check(byteTrimmed.toByteArray(Charsets.UTF_8).size <= 300 && byteTrimmed.contains(CUT_START_NOTE) &&
            byteTrimmed.contains("尾部标记") && !byteTrimmed.contains("头部标记")) {
            "自检失败：agent-v3 字节预算裁剪必须保尾且不超上限（bytes=${byteTrimmed.toByteArray(Charsets.UTF_8).size}）"
        }
        val byteTurns = listOf("User: 旧字节标记" + "中".repeat(60), "User: 新字节问题")
        val byteTurnFlat = fitPrompt(byteTurns, "", INPUT_TOKEN_BUDGET, 100)
        check(byteTurnFlat.contains(OMITTED_NOTE) && byteTurnFlat.contains("新字节问题") &&
            !byteTurnFlat.contains("旧字节标记") && byteTurnFlat.toByteArray(Charsets.UTF_8).size <= 100) {
            "自检失败：agent-v3 字节预算裁剪应优先整轮省略旧消息"
        }
        val hugeMsg = JSONArray().put(JSONObject().put("role", "user")
            .put("content", "头标" + "中".repeat(50_000) + "尾标"))
        val hugeFlat = flatten(hugeMsg, INPUT_TOKEN_BUDGET)!!
        check(hugeFlat.prompt.toByteArray(Charsets.UTF_8).size <= PROMPT_BYTE_BUDGET &&
            hugeFlat.prompt.contains(CUT_START_NOTE) && hugeFlat.prompt.contains("尾标") &&
            !hugeFlat.prompt.contains("头标")) {
            "自检失败：agent-v3 默认预算必须按字节上限裁剪超长中文（bytes=${hugeFlat.prompt.toByteArray(Charsets.UTF_8).size}）"
        }

        val prepared = JSONObject().put("model", "glm-5-max").put("config_name", "glm-5-max")
            .put("session_id", "client-session").put("messages", messages)
            .put("tools", JSONArray()
                .put(JSONObject().put("function", JSONObject().put("name", "weather").put("description", "the weather")
                    .put("parameters", "{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}")))
                .put(JSONObject().put("function", JSONObject().put("name", "calc").put("parameters", "bad-json"))))
        val ids = ArrayList<String>()
        var nextId = 0
        val task = buildTask(prepared, "jwt", "u-1", Date(0), { "id-${nextId++}".also(ids::add) })!!
        val body = task.body
        check(body.getString("config_name") == "glm-5-max" && body.getString("model_name") == "glm-5-max" &&
            body.getString("function") == "solo_agent" && body.getString("agent_version") == "v3" &&
            body.getString("session_id") == "id-0" && body.getJSONObject("user_input").getString("id") == "id-1") {
            "自检失败：agent-v3 body 基础字段/模型原名/session"
        }
        val slotNames = (0 until body.getJSONArray("available_tool_list").length())
            .map { body.getJSONArray("available_tool_list").getString(it) }
        check(body.getJSONObject("mcp_tool_name").getJSONArray("client").length() == 2 &&
            body.getJSONArray("mcp_tool_list").getJSONObject(0).getString("server_name") == "client" &&
            slotNames.size == TOOL_SLOT_COUNT && slotNames.take(2) == listOf("client_weather", "client_calc") &&
            slotNames.drop(2) == (0 until TOOL_SLOT_COUNT - 2).map { "__trae_client_tool_slot_$it" } &&
            slotNames.toSet().size == TOOL_SLOT_COUNT && body.getJSONArray("raw_rules").length() == 1) {
            "自检失败：agent-v3 MCP map/available_tool_list 16 槽/raw_rules slotNames=$slotNames"
        }
        val toolPrompt = flat.prompt + "\n\nAvailable tools: weather, calc.\n" +
            "Only these can be run in this conversation. Call a listed tool by its listed name, as client_<name>, or through run_mcp with server_name \"client\" and tool_name set to a listed name. Do not call any other tool, even if an earlier turn made one."
        val vars = JSONObject(body.getJSONObject("render_context").getString("variables"))
        check(vars.getString("powered_by") == "glm-5-max" && vars.getString("custom_agent_prompt") == flat.system &&
            vars.getString("input") == toolPrompt && vars.get("raw_input") == "" &&
            body.getString("query") == "" &&
            body.getJSONObject("user_input").getJSONArray("messages").length() == 0 &&
            body.getJSONObject("user_input").getString("query") == "" &&
            vars.getString("unique_user_id") == body.getString("device_id") &&
            vars.getString("date") == "1970-01-01" && vars.getString("current_time") == "19700101 00:00:00, Thursday" &&
            vars.getInt("max_terminals_count") == 5 && vars.has("ralph_loop_context")) {
            "自检失败：agent-v3 prompt 只保留 variables.input 一份，render variables"
        }
        val second = buildTask(prepared, "jwt", "u-1", Date(0), { "id-${nextId++}" })!!
        check(second.body.getString("conversation_id") == body.getString("conversation_id") &&
            second.body.getString("session_id") != body.getString("session_id")) { "自检失败：conversation 稳定/session 新鲜" }
        val fixedSession = buildTask(prepared, "jwt", "u-1", Date(0), { "id-${nextId++}" }, sessionId = "req-session")!!
        check(fixedSession.body.getString("session_id") == "req-session") {
            "自检失败：agent-v3 必须复用请求级 session_id"
        }
        // 换盐：conversation_id 变化且之后保持稳定
        val rotatedSalt = rotateSalt(task.convBasis)
        val third = buildTask(prepared, "jwt", "u-1", Date(0), { "id-${nextId++}" })!!
        val fourth = buildTask(prepared, "jwt", "u-1", Date(0), { "id-${nextId++}" })!!
        check(rotatedSalt == 1L && third.body.getString("conversation_id") != body.getString("conversation_id") &&
            fourth.body.getString("conversation_id") == third.body.getString("conversation_id")) {
            "自检失败：换盐后 conversation_id 必须变化且随后保持稳定"
        }
        val withoutSession = JSONObject(prepared.toString()).apply { remove("session_id") }
        check(buildTask(withoutSession, "jwt", "u-2")!!.body
            .getString("conversation_id") != buildTask(withoutSession, "jwt", "u-1")!!.body
            .getString("conversation_id")) { "自检失败：conversation 必须按 uid 隔离" }
        val none = JSONObject(prepared.toString()).put("tool_choice", "none")
        check(toolsOf(none).declared.isEmpty()) { "自检失败：tool_choice none" }
        val noneSlots = availableToolList(toolsOf(none))
        check(noneSlots.length() == TOOL_SLOT_COUNT &&
            (0 until TOOL_SLOT_COUNT).all { noneSlots.getString(it) == "__trae_client_tool_slot_$it" }) {
            "自检失败：无声明工具时 available_tool_list 也必须补满 16 个占位槽"
        }
        val named = JSONObject(prepared.toString()).put("tool_choice", "calc")
        check(toolsOf(named).declared == linkedSetOf("calc")) { "自检失败：具名 tool_choice" }
        check(JSONObject(buildTask(none, "jwt", "u-1")!!.body.getJSONObject("render_context").getString("variables"))
            .getString("input") == flat.prompt) { "自检失败：无声明工具时不得追加工具提示" }
        check(JSONObject(buildTask(named, "jwt", "u-1")!!.body.getJSONObject("render_context").getString("variables"))
            .getString("input").contains("Available tools: calc.\n")) { "自检失败：具名 tool_choice 只提示允许的工具" }
        check(toolsOf(prepared).list.getJSONObject(0).getJSONArray("tools").getJSONObject(1)
            .getString("input_schema") == EMPTY_SCHEMA) { "自检失败：非法工具 schema 必须回退空对象" }

        val outbound = outbound(task, "jwt", "u-1", salt, nonce, 1_700_000_000L, 1_700_000_000_123L,
            "00112233445566778899aabbccddeeff", "0011223344556677", "request-id", "trae-id")
        val request = outbound.request
        check(request.url.toString() == HOST + PATH && request.header("User-Agent") == "TraeClient/TTNet" &&
            request.header("X-Ide-Version") == CLIENT_VERSION && request.header("X-Ide-Version-Code") == CLIENT_CODE &&
            request.header("X-Plugin-Channel") == "stable_cn" && request.header("X-User-Region") == "CN" &&
            request.header("X-Harness") == "1" && request.header("X-Bridge-Transport") == "aha" &&
            request.header("X-Device-Id") == body.getString("device_id") && request.header("X-Machine-Id") == machineIdFor("u-1") &&
            request.header("Traceparent") == "00-00112233445566778899aabbccddeeff-0011223344556677-01" &&
            request.header("X-Request-Id") == "req_request-id" && request.header("X-Trae-Request-Id") == "trae-id" &&
            request.header("X-Helios") == "1:00112233445566778899aabbccddeeff:0011223344556677" &&
            request.header("X-Medusa") == "m0011223344556677" &&
            classifyHttpError(403, "{\"code\":4011,\"message\":\"access_rejected [U002]\"}") == "agent:4011_denied" &&
            classifyHttpError(403, "{\"code\":4011,\"message\":\"rate limited\"}") == "agent:4011" &&
            classifyHttpError(403, "{\"code\":4030,\"message\":\"access_rejected\"}") == "agent:access_rejected" &&
            classifyHttpError(400, "{\"code\":400,\"message\":\"access_rejected [U001]\"}") == "agent:context_too_long" &&
            classifyHttpError(403, "{\"code\":4008,\"message\":\"insufficient quota\"}") == "agent:4008" &&
            classifyHttpError(503, "") == "agent:http:503" &&
            request.header("X-Requested-At-Ms") == "1700000000123" && unseal(outbound.sealed.body, outbound.sealed.pin, outbound.sealed.at).let {
                JSONObject(it).getString("conversation_id") == body.getString("conversation_id")
            }) { "自检失败：agent-v3 headers/加密请求体" }

        val merged = mergeArgs(listOf("{\"city\":\"Par\"}", "{\"city\":\"Paris\"}", "{\"n\":1}", "{\"n\":2}", "bad"))
        check(merged.getString("city") == "Paris" && merged.getInt("n") == 2) { "自检失败：工具参数快照/分片合并" }

        fun event(name: String, value: JSONObject) = "event: $name\ndata: ${value.toString()}\n\n"
        val toolPieces = JSONObject().put("city", "Par")
        val raw = buildString {
            append(event("task_created", JSONObject().put("task_id", "t")))
            append(event("thought", JSONObject().put("reasoning_content", "think").put("thought", "Hel")))
            append(event("output", JSONObject().put("response", "lo")))
            append(event("tool_call", JSONObject().put("toolcall_id", "call-1").put("tool_name", "run_mcp")
                .put("arguments", JSONObject().put("server_name", "client").put("tool_name", "weather").put("args", toolPieces))))
            append(event("tool_call", JSONObject().put("toolcall_id", "call-1").put("tool_name", "run_mcp")
                .put("arguments", JSONObject().put("server_name", "client").put("tool_name", "weather")
                    .put("args", JSONObject().put("city", "Paris")))))
            append(event("tool_call", JSONObject().put("toolcall_id", "call-2").put("tool_name", "run_mcp")
                .put("arguments", JSONObject().put("server_name", "client").put("tool_name", "calc")
                    .put("args", "{\"expr\":\"1"))))
            append(event("tool_call", JSONObject().put("toolcall_id", "call-2").put("tool_name", "run_mcp")
                .put("arguments", JSONObject().put("server_name", "client").put("tool_name", "calc")
                    .put("args", "+1\"}"))))
            append(event("tool_call", JSONObject().put("toolcall_id", "bad").put("tool_name", "web_search")
                .put("arguments", JSONObject().put("query", "x"))))
            append(event("tool_call", JSONObject().put("toolcall_id", "bad2").put("tool_name", "run_mcp")
                .put("arguments", JSONObject().put("server_name", "client").put("tool_name", "undeclared"))))
            append(event("token_usage", JSONObject().put("prompt_tokens", 3).put("completion_tokens", 1)))
            append(event("token_usage", JSONObject().put("usage", JSONObject().put("total_tokens", 4))))
            append(event("turn_completion", JSONObject().put("task_completion", true).put("finish_reason", "end_turn")))
        }
        val chunks = ArrayList<String>()
        var results = 0
        var finalUsage: JSONObject? = null
        var firstEvents = 0
        consume(raw.reader().buffered(), "glm-5", setOf("weather", "calc"), chunks::add, null, { u, e ->
            results++; finalUsage = u; check(e == null) { "自检失败：agent-v3 fake 成功流返回错误" }
        }, onFirstEvent = { firstEvents++ })
        val text = chunks.joinToString("")
        check(results == 1 && firstEvents == 1 && chunks.count { it == "data: [DONE]\n\n" } == 1 &&
            chunks.count { it.contains("\"usage\"") } == 1 && finalUsage?.getInt("total_tokens") == 4 &&
            text.contains("Hel") && text.contains("lo") && text.contains("think") && text.contains("Paris") &&
            text.contains("call-2") && text.contains("calc") && text.contains("1+1") &&
            !text.contains("web_search") && !text.contains("undeclared") && text.contains("\"finish_reason\":\"tool_calls\"")) {
            "自检失败：agent-v3 SSE/tool/usage/DONE"
        }
        val aggregate = LocalFakeServer.aggregateChunks(chunks, "glm-5")
        val aggregateMessage = aggregate.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        check(aggregateMessage.getString("content") == "Hello" &&
            aggregateMessage.getString("reasoning_content") == "think" &&
            aggregateMessage.getJSONArray("tool_calls").length() == 2 &&
            aggregate.getJSONObject("usage").getInt("total_tokens") == 4) {
            "自检失败：agent-v3 非流式聚合 content/reasoning/tools/usage"
        }

        fun toolEvent(id: String, inner: String) = event("tool_call", JSONObject()
            .put("toolcall_id", id).put("tool_name", "run_mcp")
            .put("arguments", JSONObject().put("server_name", "client").put("tool_name", inner)
                .put("args", JSONObject().put("path", "/tmp/a"))))
        val nearRaw = toolEvent("n1", "READ.FILE") + event("turn_completion", JSONObject().put("task_completion", true))
        val nearOut = ArrayList<String>()
        var nearErr: String? = null
        consume(nearRaw.reader().buffered(), "m", setOf("read_file"), nearOut::add, null, { _, e -> nearErr = e })
        check(nearErr == null && nearOut.joinToString("").contains("\"name\":\"read_file\"") &&
            nearOut.joinToString("").contains("\"finish_reason\":\"tool_calls\"")) {
            "自检失败：唯一近似工具名必须映射回声明名"
        }
        val ambiguousRaw = toolEvent("a1", "Read File") + event("output", JSONObject().put("response", "ok")) +
            event("turn_completion", JSONObject().put("task_completion", true))
        val ambiguousOut = ArrayList<String>()
        consume(ambiguousRaw.reader().buffered(), "m", setOf("read_file", "read-file"), ambiguousOut::add, null, { _, _ -> })
        check(!ambiguousOut.joinToString("").contains("tool_calls")) { "自检失败：近似名多候选冲突不得误映射" }

        val directRaw = event("tool_call", JSONObject().put("toolcall_id", "d1").put("tool_name", "client_read_file")
            .put("arguments", JSONObject().put("path", "/tmp/"))) +
            event("tool_call", JSONObject().put("toolcall_id", "d1").put("tool_name", "client_read_file")
                .put("arguments", JSONObject().put("path", "a.txt"))) +
            event("tool_call", JSONObject().put("toolcall_id", "bad3").put("tool_name", "finish")
                .put("arguments", JSONObject().put("summary", "x"))) +
            event("turn_completion", JSONObject().put("task_completion", false).put("finish_reason", "tool_use"))
        val directOut = ArrayList<String>()
        var directErr: String? = null
        consume(directRaw.reader().buffered(), "m", setOf("read_file"), directOut::add, null, { _, e -> directErr = e })
        val directChoice = LocalFakeServer.aggregateChunks(directOut, "m").getJSONArray("choices").getJSONObject(0)
        val directCalls = directChoice.getJSONObject("message").getJSONArray("tool_calls")
        check(directErr == null && directCalls.length() == 1 &&
            directCalls.getJSONObject(0).getJSONObject("function").getString("name") == "read_file" &&
            JSONObject(directCalls.getJSONObject(0).getJSONObject("function").getString("arguments")).getString("path") == "/tmp/a.txt" &&
            directChoice.getString("finish_reason") == "tool_calls") {
            "自检失败：client_ 原生直调必须归一为声明工具，内置 finish 不得放行"
        }

        // 占位槽工具名（__trae_client_tool_slot_N）不在声明工具里：模型若误调用必须直接丢弃，不暴露给客户端
        val slotRaw = event("output", JSONObject().put("response", "hi")) +
            event("tool_call", JSONObject().put("toolcall_id", "slot1")
                .put("tool_name", "__trae_client_tool_slot_3").put("arguments", JSONObject())) +
            event("turn_completion", JSONObject().put("task_completion", true))
        val slotOut = ArrayList<String>()
        var slotErr: String? = null
        consume(slotRaw.reader().buffered(), "m", setOf("read_file"), slotOut::add, null, { _, e -> slotErr = e })
        check(slotErr == null && !slotOut.joinToString("").contains("tool_calls") &&
            slotOut.joinToString("").contains("hi")) { "自检失败：占位槽工具调用必须丢弃，err=$slotErr" }

        val multiUsageRaw = event("output", JSONObject().put("response", "done")) +
            event("token_usage", JSONObject().put("prompt_tokens", 100).put("completion_tokens", 10)
                .put("prompt_tokens_details", JSONObject().put("cached_tokens", 40))
                .put("completion_tokens_details", JSONObject().put("reasoning_tokens", 4))) +
            event("token_usage", JSONObject().put("prompt_tokens", 100).put("completion_tokens", 12)) +
            event("token_usage", JSONObject().put("prompt_tokens", 150).put("completion_tokens", 20)
                .put("prompt_tokens_details", JSONObject().put("cached_tokens", 90))
                .put("completion_tokens_details", JSONObject().put("reasoning_tokens", 6))) +
            event("turn_completion", JSONObject().put("task_completion", true))
        var multiUsage: JSONObject? = null
        consume(multiUsageRaw.reader().buffered(), "m", emptySet(), {}, null, { u, e ->
            check(e == null) { "自检失败：多段 usage 流不应报错" }
            multiUsage = u
        })
        val mu = multiUsage
        check(mu != null && mu.getInt("prompt_tokens") == 100 &&
            mu.getInt("completion_tokens") == 32 && mu.getInt("total_tokens") == 132 &&
            mu.getJSONObject("completion_tokens_details").getInt("reasoning_tokens") == 10 &&
            mu.getJSONObject("prompt_tokens_details").getInt("cached_tokens") == 40 &&
            mu.getInt("prompt_cache_hit_tokens") == 40) {
            "自检失败：多段 token_usage 必须首段 prompt/缓存 + completion/reasoning 累加 + 相邻同 prompt 去重"
        }
        for (bad in listOf(
            event("error", JSONObject().put("code", 4026).put("message", "limited")),
            event("turn_completion", JSONObject().put("task_completion", false)),
            event("thought", JSONObject().put("thought", "partial")),
            "{\"code\":4011,\"message\":\"limited\"}",
        )) {
            val out = ArrayList<String>()
            var count = 0
            var error: String? = null
            consume(bad.reader().buffered(), "m", emptySet(), out::add, null, { _, e -> count++; error = e })
            check(count == 1 && error != null && out.count { it == "data: [DONE]\n\n" } <= 1) {
                "自检失败：agent-v3 error/empty/EOF 必须失败且收尾幂等"
            }
        }
        // 流内错误分类与 HTTP 级同口径：4011 + access_rejected [U002] 归 4011_denied，普通 4011 仍归 4011
        run {
            var deniedErr: String? = null
            consume(event("error", JSONObject().put("code", 4011).put("message", "access_rejected [U002]"))
                .reader().buffered(), "m", emptySet(), {}, null, { _, e -> deniedErr = e })
            var plainErr: String? = null
            consume("{\"code\":4011,\"message\":\"rate limited\"}".reader().buffered(), "m", emptySet(), {}, null, { _, e -> plainErr = e })
            check(deniedErr == "agent:4011_denied" && plainErr == "agent:4011") {
                "自检失败：V3 流内 4011 分类 denied=$deniedErr plain=$plainErr"
            }
        }

        val uid = "pref-self-check"
        clearPreference(TraeRegion.CN, uid)
        clearPreference(TraeRegion.CN, uid, model = "m1")
        clearPreference(TraeRegion.CN, uid, model = "m2")
        markSuccess(TraeRegion.CN, uid, 10_000L)
        markSuccess(TraeRegion.CN, uid, 10_000L, model = "m1")
        check(preferenceActive(TraeRegion.CN, uid, 10_000L + PREFERENCE_MS - 1) &&
            preferenceActive(TraeRegion.CN, uid, 10_000L + PREFERENCE_MS - 1, model = "m1") &&
            !preferenceActive(TraeRegion.CN, uid, 10_000L + PREFERENCE_MS - 1, model = "m2") &&
            !preferenceActive(TraeRegion.CN, uid, 10_000L + PREFERENCE_MS) &&
            !preferenceActive(TraeRegion.CN, "other-$uid", 11_000L) &&
            !preferenceActive(TraeRegion.SG, uid, 11_000L)) { "自检失败：1小时优先边界/host+uid+模型隔离" }
        clearPreference(TraeRegion.CN, uid)
        clearPreference(TraeRegion.CN, uid, model = "m1")
        check(!preferenceActive(TraeRegion.CN, uid, 11_000L) &&
            !preferenceActive(TraeRegion.CN, uid, 11_000L, model = "m1")) { "自检失败：任务失败必须清除优先状态" }
        val payload = Base64.encodeToString(JSONObject().put("data", JSONObject().put("scope", "saas"))
            .toString().toByteArray(), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        check(isSaasToken("x.$payload.x") && !eligible(prepared, "x.$payload.x", "u", TraeRegion.CN) &&
            !eligible(prepared, "jwt", "u", TraeRegion.SG)) { "自检失败：SaaS/SG 不得进入 agent-v3" }
        val kimi = JSONObject(prepared.toString()).put("config_name", "kimi-k3.2-flash").put("model", "kimi-k3.2-flash")
        check(eligible(kimi, "personal", "u", TraeRegion.CN) && eligible(prepared, "personal", "u", TraeRegion.CN) &&
            AGENT_CONTENT_TIMEOUT_MS in 10_000L..30_000L) { "自检失败：kimi 应允许 agent-v3 且内容超时边界不符" }
    }
}
