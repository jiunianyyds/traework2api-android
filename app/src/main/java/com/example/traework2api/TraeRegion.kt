package com.example.traework2api

/**
 * 区域常量集中点。
 *
 * 现在只支持**国服（CN）个人账号**：V5/V3、模型目录、签到、登录都只对 CN 生效。
 * 国际服（SG）与旧 `llm_utils_chat` 直连已砍掉；保留 [SG] 仅作为**历史遗留数据占位**：
 * 旧账号/备份里若出现 `sg`，识别为不受支持并跳过，而不是静默回落成 CN 误把 SG token 打到国服 host。
 */
enum class TraeRegion(
    /** 内部标识，用于日志与持久化。 */
    val id: String,

    /** 聊天/模型接口 host（SOLO Agent）。 */
    val agentHost: String,

    /** 额度/签到接口 host（User Gateway）。 */
    val ugHost: String,

    /** 额度/签到请求头里的区域标识；为空则不发该头。 */
    val userRegionHeader: String,

    /** OAuth（ExchangeToken / GetUserInfo）host。 */
    val oauthHost: String,

    /** 登录页 host（构造登录 URL 用）。 */
    val consoleHost: String,

    /** OAuth ClientID。 */
    val clientId: String,
) {
    CN(
        id = "cn",
        agentHost = "https://trae-api-cn.mchost.guru",
        ugHost = "https://api.trae.cn",
        userRegionHeader = "CN",
        oauthHost = "https://api.trae.com.cn",
        consoleHost = "https://www.trae.cn",
        clientId = "en1oxy7wnw8j9n", // SOLO stable（实测）
    ),

    /** 历史遗留占位：不再配置任何上游地址，不支持登录/查询/转发。 */
    SG(
        id = "sg",
        agentHost = "",
        ugHost = "",
        userRegionHeader = "",
        oauthHost = "",
        consoleHost = "",
        clientId = "",
    );

    /** 该区域是否已具备完整登录配置。 */
    val canLogin: Boolean get() = isSupported && oauthHost.isNotBlank() && consoleHost.isNotBlank() && clientId.isNotBlank()

    /** 该区域当前是否允许发起登录（仅国服）。 */
    val loginEnabled: Boolean get() = isSupported && canLogin

    /** 额度/签到接口是否可用（仅国服）。 */
    val canQueryQuota: Boolean get() = isSupported && ugHost.isNotBlank()

    /** 该区域是否受支持（仅 CN；SG 仅用于识别历史遗留数据）。 */
    val isSupported: Boolean get() = this == CN

    /** 不受支持时给用户看的一句话（CN 为空）。 */
    val unsupportedNote: String
        get() = if (isSupported) "" else "已停止支持：国际服（SG）与旧直连已移除，仅支持国服个人账号。"

    companion object {
        /** 旧客户端版本号常量，保留给上游请求头使用。 */
        const val IDE_VERSION = "0.1.43"

        /** 当前生效区域。默认 CN。 */
        @Volatile
        var current: TraeRegion = CN

        private const val PREF_NAME = "traework2api_prefs"
        private const val KEY_REGION = "trae_region"

        /** 从磁盘恢复区域；历史 `sg` 会被识别为不受支持占位。 */
        fun load(context: android.content.Context) {
            val id = context.getSharedPreferences(PREF_NAME, android.content.Context.MODE_PRIVATE)
                .getString(KEY_REGION, null)
            current = fromId(id)
        }

        /** 切换并持久化区域（只允许受支持区域，实际仅 CN）。 */
        fun set(context: android.content.Context, region: TraeRegion) {
            val safe = if (region.isSupported) region else CN
            current = safe
            context.getSharedPreferences(PREF_NAME, android.content.Context.MODE_PRIVATE)
                .edit().putString(KEY_REGION, safe.id).apply()
        }

        /** 按 id 查（持久化读回用）；未知/空白回退 CN；`sg` 命中历史占位。 */
        fun fromId(id: String?): TraeRegion =
            entries.firstOrNull { it.id == id?.trim()?.lowercase() } ?: CN

        /** 取当前区域，并断言它允许登录；不受支持则给出人话错误。 */
        fun requireLogin(region: TraeRegion = current): TraeRegion {
            require(region.loginEnabled) {
                "仅支持国服个人账号，区域 ${region.id} 已不再支持"
            }
            return region
        }

        fun selfCheck() {
            check(CN.canLogin && CN.canQueryQuota && CN.loginEnabled && CN.isSupported && CN.unsupportedNote.isEmpty()) {
                "自检失败：CN 区域应完整可用"
            }
            check(CN.agentHost.startsWith("https://") && CN.userRegionHeader == "CN" &&
                CN.consoleHost.contains("trae.cn")) { "自检失败：CN 配置不对" }
            check(!SG.isSupported && !SG.loginEnabled && !SG.canLogin && !SG.canQueryQuota &&
                SG.agentHost.isEmpty() && SG.ugHost.isEmpty() && SG.oauthHost.isEmpty() &&
                SG.consoleHost.isEmpty() && SG.clientId.isEmpty() && SG.unsupportedNote.isNotEmpty()) {
                "自检失败：SG 只能是历史遗留占位，不得再带任何可用上游配置"
            }
            check(runCatching { requireLogin(SG) }.isFailure) { "自检失败：SG 登录必须被拒绝" }
            check(fromId("cn") == CN && fromId("sg") == SG && fromId("SG") == SG &&
                fromId("unknown-region") == CN && fromId(null) == CN) {
                "自检失败：fromId 映射不对（sg 必须识别为历史占位）"
            }
        }
    }
}
