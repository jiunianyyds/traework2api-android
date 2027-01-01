# 变更记录（CHANGELOG）

本文件**只追加**，记「改了哪个文件 / 改了什么 / 为什么」。
UI 规范看 `docs/UI现状清单.md`，本文件只是改动流水。（原引的 `交接文档.md` 已于 0.4.7 清理删除）

## [0.4.96] - 2027-01-01
`versionName` 0.4.95 → **0.4.96**、`versionCode` 99 → **100**。

1. **砍 SG 国际服 / 旧直连**：`TraeRegion.SG` 改为无任何上游配置的历史遗留占位（仅用于把旧 SG 数据识别为不支持，不再回落成 CN）；删除 SG 的 agent/ug/oauth/console/clientId 与 `chatFunction`、`catalogQueryFunctions/catalogGroupFunction` 的 SG 分支、`fetchModels` 的 SG 路径。`TraeUpstream` 删除旧直连 `soloChat`、`streamSse` / `SseResult` / `SseState` / `stripSoloTools` / `soloFunctionCandidates` / `isWrongFunctionError` / `EP_CHAT` 及直连候选分支；`chatStream`/`chatStreamWithTransports` 仅保留 CN 个人号 V5→V3 编排，SG/SaaS/非法区域本地直接返回 `unsupported_account`（HTTP 400 `invalid_request_error`）且 0 出站。`TraeAuthStore` 导入备份新增 `ImportStatus.UNSUPPORTED`（历史 SG 标为不支持并跳过导入，总结果计入跳过、预览明确提示），`pickFailoverCandidate` 不再回退到 SG，`exportJson` 跳过不支持账号；`Gateway`/`CreditMonitor`/`BatchCheckin` 仅使用受支持区域账号。相关自检改为校验 SG/SaaS 本地拒绝、SG 占位无可用配置、导入跳过不支持账号。
2. **保活单闹钟精简**：`GatewayService` 删除服务内 15 分钟看门狗（`ACTION_WATCHDOG`/`WATCHDOG_REQUEST`/`WATCHDOG_INTERVAL_MS`/`scheduleWatchdog`/`cancelWatchdog` 及相关调用），只保留进程外 `KeepAliveReceiver` 一条 15 分钟唤醒闹钟；划掉最近任务失败后的 5 秒兜底闹钟改走 `ACTION_KEEPALIVE`；前台服务 + 常驻通知、常驻通知、唤醒锁、`onTaskRemoved` 拉回、悬浮签、电池优化白名单引导均保留。
3. **备份导出加固（可选密码加密 + 导出前明文警告确认）**：新增 `BackupCrypto`（PBKDF2WithHmacSHA256 120000 次 + AES-256-GCM，随机 salt/nonce，信封格式 `traework2api-accounts-encrypted` v1）；导出流程改为勾选账号 → 「导出前确认」（提示含 token 等于账号钥匙，推荐加密）→ 加密导出（两次输入密码，至少 6 位）/ 明文导出（二次确认）；文件名带 `encrypted-` 与真实条数，导出提示带「（已加密）/（明文）」。导入时自动识别加密信封并要求输入密码，解密失败报「密码错误或文件损坏」；旧明文备份保持兼容。`BackupCrypto.selfCheck` 覆盖明文识别、加密隐藏敏感字段、往返还原、错误密码、篡改/非法输入与弱密码拒绝。
4. **验证与产物**：MuMu 安装 0.4.96 启动全部自检通过（`TraeUpstream: 上游自检全部通过`、无 FATAL）；`/v1/models` 正常返回模型列表；真号 `deepseek-v4.1-flash-1214` 流式请求 200 + `[DONE]`；`dumpsys alarm` 仅见 `KEEPALIVE_TICK` 与 `CHECKIN_ALARM` 两个闹钟，无 `WATCHDOG`。APK：`out/TraeWork2API-0.4.96-debug.apk`（2049939 字节，SHA-256 `787D8EC5BBD66A34F690B8BCBB9C4CA5118FAFFE1D70F82C8AE2244B01CC3D44`）。已推送 GitHub main（`339abd7`）并发布 Release `v0.4.96`：https://github.com/jiunianyyds/traework2api-android/releases/tag/v0.4.96 。

## [0.4.95] - 2027-01-01
`versionName` 0.4.94 → **0.4.95**、`versionCode` 98 → **99**。

1. **账号×模型 4011 冷却（封顶 15 分钟）**：`CreditMonitor` 新增 `modelCooldowns`（键 `uid\0model`，最多 256 项）、`markModelCooldown/isModelCooled/clearModelCooldown`；`TraeUpstream` 最终终态为 `agent:4011` / `agent:4011_denied` 时记该账号×模型冷却，成功后清除；不影响同账号其它模型。`Gateway.isChooserCandidate(meta, model)`、`accountChooser` 与 `failoverProvider`（签名新增 model）都跳过当前模型的冷却账号，临时选号/失败换号自动改选其它可用号；单账号或仅一个候选时不会因此拒绝请求。自检新增冷却边界/模型隔离/封顶断言及真编排“两端 4011 失败→写冷却→后续成功清除”用例、候选过滤断言。
2. **同设备/同网络多账号拒访熔断**：`CreditMonitor.noteDeniedUid` 统计窗口（2 分钟）内不同 uid 的最终 `4011/4011_denied/access_rejected/http:403` 失败，达到 2 个不同账号即熔断 5 分钟；`LocalFakeServer.streamingChat` 熔断期间直接回 HTTP 429 JSON（`rate_limit`），不再请求上游；自检覆盖“同号重复不触发/2 个不同号触发/5 分钟自动恢复/超窗口不触发”，并只在非 quiet 的真实转发路径记录，自检不污染运行时状态。
3. **验证与产物**：`build-apk.ps1` 成功；MuMu 安装 0.4.95 冷启动 `TraeUpstream: 上游自检全部通过`、`网关已启动，仅本机 127.0.0.1:8787`，无熔断误触发日志；真号 `deepseek-v4.1-flash-1214` 流式请求 200 + `[DONE]`。APK：`out/TraeWork2API-0.4.95-debug.apk`（2662758 字节，SHA-256 `88FB7DD14A660EEF710C3E31EABC2D3267A2E24E20B21519B7084F7D2DFC7120`）。未推送 GitHub。

## [0.4.94] - 2027-01-01
`versionName` 0.4.93 → **0.4.94**、`versionCode` 97 → **98**。

1. **默认仅监听回环地址 + 局域网开关**：`Gateway` 新增 `route_lan_access_enabled`（默认 `false`）；`LocalFakeServer(apiKey, bindLan)` 默认绑定 `127.0.0.1:8787`，仅用户打开设置「转发选号 → 允许局域网访问」后绑定 `0.0.0.0:8787`；`GatewayService.restart` 停止后 800ms 重新启动，使开关立即生效；启动日志明确打印 `仅本机 127.0.0.1` 或 `局域网可访问 0.0.0.0`。自检新增 `bindHost` 默认回环/开启后 0.0.0.0 断言与键名独立断言。
2. **签到 9074 退避**：`BatchCheckin` 的签到状态查询与 claim 遇到 `9074` 由“等 2 秒只重试一次”改为 2s→4s 指数退避（最多重试 2 次）；抽成 `retry9074DelayMs` 纯函数并加自检断言，提示文案同步更新。
3. **验证与产物**：`build-apk.ps1` 成功；MuMu 安装 0.4.94 自检通过，日志 `网关已启动，仅本机 127.0.0.1:8787`；真号 `deepseek-v4.1-flash-1214` 经 `127.0.0.1:8787` 返回 200，访问设备网卡地址 `10.0.2.15:8787` 返回 `000`（连接被拒）；临时写入 `route_lan_access_enabled=true` 后日志变为 `局域网可访问 0.0.0.0:8787` 且 `10.0.2.15:8787/healthz` 返回 200，随后已还原为默认回环（再次 `000`）。APK：`out/TraeWork2API-0.4.94-debug.apk`（2055523 字节，SHA-256 `E7A275CC2D3E84A77F39752A24654F011F82C6E9B8AB5B2EC631D84DA6C52A4D`）。未推送 GitHub。

## [0.4.93] - 2027-01-01
`versionName` 0.4.92 → **0.4.93**、`versionCode` 96 → **97**。

1. **V3 兜底成功后 1 小时内优先 V3（按账号×模型隔离）**：启用原先只在自检里调用的 `TraeAgentV3Upstream.preferenceActive/markSuccess/clearPreference`，并把优先键从 `host+uid` 扩展为 `host+uid+model`（默认 `model=""` 兼容旧调用）；`TraeUpstream` 的 CN 个人号编排改为：若同一账号×模型在近 1 小时内 V3 兜底成功过，则本请求直接先走 `agent-v3`，成功即返回（不再先撞一遍 V5 的 `4011_denied/U002`）；V3 优先失败则清除优先状态、继续走一次 V5 主通道，且后续不会再重复尝试 V3；V5 失败回退 V3 成功时写入 `markSuccess`，失败时清除。自检补充优先状态过期边界与模型隔离断言，以及真编排“V5 4011_denied → V3 成功 → 第二次请求优先 V3”用例。
2. **验证与产物**：`build-apk.ps1` 成功；临时探针（仅构建安装验证、代码已还原，源码无 `TEMP-PROBE` 残留）下真号 `deepseek-v4.1-flash-1214` 连续两次请求：第一次日志 `v5 fail err=agent:4011_denied` → `回退 agent-v3(Helios)` → 200；第二次日志 `agent-v3 1 小时内已成功过，本请求优先 V3` → 200（无 V5 失败）。还原探针后正式 0.4.93 安装自检 `TraeUpstream: 上游自检全部通过`、真号流式 200 + `[DONE]`。APK：`out/TraeWork2API-0.4.93-debug.apk`（2649316 字节，SHA-256 `96270E57667C3A5BD99257E57257F800728563FB9D5D539EC3429ABCD5C009D5`）。未推送 GitHub。

## [0.4.92] - 2027-01-01
`versionName` 0.4.91 → **0.4.92**、`versionCode` 95 → **96**。

1. **流式懒发首帧**（`LocalFakeServer.kt`）：`streamingChat` 不再在进入时先写 `HTTP/1.1 200 OK` + `text/event-stream`，改为第一个带 `choices` 的帧要写出时才写 SSE 响应头；上游在吐出任何 choices 前就失败时，直接按错误类型返回真实 HTTP 错误 JSON（`streamFailure`：4011/4008/429/3004/4017 等 → 429 `rate_limit`；`4011_denied`/`access_rejected` → 403 `access_denied`；`context_too_long`/4026/4044/4001/400/1005/content_security → 400/403；401 → 401；其余 → 502 `upstream_error`），不再伪装成 SSE 200 + 流内错误帧。换号一次重试仍失败时同样回真实状态码；已开始输出 choices 的流仍走原 SSE 错误帧/DONE 逻辑。自检新增 `streamFailure` 映射断言。
2. **积分监测降频**（`CreditMonitor.kt`）：`TICK_MS` 由 30 秒改为 5 分钟（单账号每天 `/pay/ide_user_ent_usage` 请求从约 2880 次降到 288 次，降低耗电与设备维度风控压力；手动刷新与临期扫描仍可用）；自检新增间隔断言。
3. **临期优先换号默认关闭**（`CreditMonitor.kt`）：`isExpiryFirstEnabled` 与 `resetExpiryDefaults` 的默认值由 `true → false`（主动切号会打断上游 prompt cache 且增加同 IP 多 uid 风控概率；已保存过该开关值的用户保持原值）。
4. **验证与产物**：`build-apk.ps1` 成功；MuMu 覆盖安装 0.4.92 冷启动 `TraeUpstream: 上游自检全部通过`、日志 `积分监测已启动（每 300 秒）`、无 FATAL；真号正常流式 `deepseek-v4.1-flash-1214` 返回 200 SSE + `[DONE]`；用 20 万汉字 system 触发 V5 预输出 `agent:context_too_long` 的 stream 请求实测返回 **HTTP 400 + JSON `invalid_request_error`**（不再是 200 SSE），确认懒发首帧生效。APK：`out/TraeWork2API-0.4.92-debug.apk`（2049743 字节，SHA-256 `939D3E6918C31ACAE984A0928FD83A2DB2A47E4EAD86ABE0D283DB2D6D6271A0`）。未推送 GitHub。

## [0.4.91] - 2027-01-01
`versionName` 0.4.90 → **0.4.91**、`versionCode` 94 → **95**。

1. **V5 参数自适应**（`TraeAgentV5Upstream.kt`）：V5 请求头升到 Trae CN 3.4.44（`20261222`）；遇 `5900000` / `4001` / HTTP 400 且尚未输出 choices 时，按候选表 `solo_agent_remote+mode_type=2` → `solo_agent_remote+0` → `solo_agent_lite+0` → `solo_agent+0` 依次降级重试，成功后把胜出组合按 `model|hasTools` 记在进程内，避免非 Max 模型或参数不兼容时每次都掉 V3；候选顺序与缓存键自检新增断言。
2. **V5 上下文与回退补齐**（`TraeAgentV5Upstream.kt`）：输入 token 预算 `150000 → 180000`（对齐 magpie 180k；紧急重建预算保持 100000）；`agent:4001`、`agent:4044` 纳入上下文重建一次，`agent:4044` 同时归为上下文过长（触发 100k 紧急预算）；`agent:http:404` 纳入单次 V3 兜底。
3. **V3 请求体只保留一份 prompt**（`TraeAgentV3Upstream.kt`）：旧请求体把 prompt 同时塞进顶层 `query`、`user_input.messages[0].text_content`、`user_input.query`、`variables.raw_input`、`variables.input` 共 5 份，经加密+Base64 后容易顶过上游约 515KB 的体积门（`403 U002`）。现只保留 `render_context.variables.input` 一份，`query`、`user_input.messages`/`user_input.query`、`variables.raw_input` 全部置空（对齐 star-power0/Trae2api-cn 12-30 修复）；V3 字节预算暂维持 112KB 保守值。
4. **验证与产物**：`build-apk.ps1` 成功；MuMu Android 12 覆盖安装 0.4.91 冷启动日志 `TraeUpstream: 上游自检全部通过`（含新变体顺序/缓存键/180k 预算/4001/4044/404 分类断言），无 FATAL；CN 真号实测 `deepseek-v4.1-flash-1214`、`kimi-k3.2-flash`、`doubao-seed-2.2-turbo` 在 3.4.44 下均 V5 200（非流式/流式含 `[DONE]`）。为验证 V3 单份 prompt，临时构建探针版把 V5 首候选强制为 `solo_agent(0)`：V5 实测 `4011_denied` 后成功回落 V3，返回 200 `OK`（V3 时间戳 id、`prompt_tokens=1489`），确认上游接受空 `query/user_input/raw_input` 的新请求体；随后已恢复正式候选表并重测 V5 200。APK：`out/TraeWork2API-0.4.91-debug.apk`（2640115 字节，SHA-256 `7168B2A7D54C3E16C29E65F8A403BF8576A844E0E587862C529B223EAE71CFE2`）。未推送 GitHub。

## [0.4.90] - 2026-12-30
`versionName` 0.4.89 → **0.4.90**、`versionCode` 93 → **94**。

1. **V5 默认 `agent_type` 改为 `solo_agent_remote`**（`TraeAgentV5Upstream.kt`）：2026-12-30 实测 CN 个人号 V5 请求返回 `403 4011/U002` 的根因是旧 `agent_type=solo_agent` 已被上游拒绝，并非账号被拉黑；改为 `solo_agent_remote` 后同账号 `deepseek-v4.1-flash-1214` / `doubao-seed-2.2-turbo` / `kimi-k3.2-flash` 均真实走 V5（响应 id 为哈希格式，不再走 V3 时间戳 id）；自检断言同步更新。
2. **V5 纯思考空回合自动补问**（`TraeAgentV5Upstream.kt`）：新增 `shouldReaskEmptyTurn` / `emptyTurnReaskPrompt`，同一 `context_id` 内最多自动补问 3 次；带工具时提示按 `ToolSearch` → `DeferExecuteTool` 规则调用，存在被拒裸调时先复用 `retryRule(rejected)`；补问耗尽仍无可见正文/工具调用时一律 `agent:empty` 报错，不再因已吐 reasoning 而 200 空成功（`rawFinish=length` 除外）。
3. **V5 直调 `mcp_local_<工具名>` 归类修复**（`TraeAgentV5Upstream.kt`）：`classifyCalls` 原先优先按 `execution_target=harness` 当 `DeferExecuteTool` 解包，`doubao-seed-2.2-turbo` 在 remote 下直接发起的 `mcp_local_get_weather({"city":"北京"})`（同样 `target=harness`）被误判为未映射工具；现优先按 `backMap`/`mcp_local_`/`client_` 原名映射为客户端外部工具并回灌，自检新增直调样例断言。
4. **非流式纯 reasoning 不再返回 200 空成功**（`LocalFakeServer.kt`）：新增 `hasVisibleAnswer`（正文非空或存在工具调用）；非流式聚合后若没有可见输出，即使上游失败前已吐 reasoning（旧逻辑因 `streaming=true` 走 200 聚合），也返回 HTTP 502 JSON 错误。新增自检断言。
5. **文档与版本**：README / 使用说明同步 0.4.90 版本与说明；使用说明新增 Q40，并更正此前把 V5 `4011_denied` 只归因账号/端点限制的说法（实际为旧 `solo_agent` 已被上游拒绝）；本地知识库同步（`docs/` 被忽略、不入库）。
6. **验证与产物**：`gradlew.bat clean --offline` 后 `build-apk.ps1` 成功；MuMu Android 12 覆盖安装 0.4.90 冷启动日志 `TraeUpstream: 上游自检全部通过`（含新分类、空回合补问、非流式可见输出断言），无 FATAL；CN 真号实测 `/healthz` 200、`/v1/models` 25 个；三模型非流式 `OK`、流式 `STREAM-OK`（含 `[DONE]`）、工具调用均返回 `get_weather({"city":"北京"})` 且回灌结果后总结「晴，气温 12℃」全部 200 通过；46k 汉字长上下文（请求体 138,139 字节 > V3 112KB 字节上限，prompt 75,849 tokens）返回 `LONG-OK`；空回合补问在修复直调分类前曾真号连续补问 3 次后返回 502（验证耗尽报错路径，非 200 空成功），修复后同场景正常返回工具调用。APK：`out/TraeWork2API-0.4.90-debug.apk`（2047327 字节，SHA-256 `F8C26630D4842EA64C287DD8F3A2625CC53E60FA4B8EDADAB0526F3AF47972F4`）。已推送 `main`（`833f964`）并发布 GitHub Release：https://github.com/jiunianyyds/traework2api-android/releases/tag/v0.4.90 。

## [0.4.89] - 2026-12-30
`versionName` 0.4.88 → **0.4.89**、`versionCode` 92 → **93**。

1. **V3 兜底补齐 `available_tool_list` 16 槽**（`TraeAgentV3Upstream.kt`）：上游 12-26 起对 `create_agent_task` 的 `available_tool_list` 少于 10 项返回 `403 access_rejected [U002]`。现改为已声明工具优先按 `client_<name>` 填入，不足 16 项用 `__trae_client_tool_slot_N` 占位名补齐（响应中指向占位名的工具调用按未声明工具丢弃，不会暴露给下游）；自检断言有无工具、工具较少时列表均为 16 项且名字唯一。
2. **V3 prompt 按 token + UTF-8 字节双预算裁剪**（`TraeAgentV3Upstream.kt`）：上游除约 128k token 规模门外，实测 V3 请求体把 prompt 多份内嵌后超过约 515KB 即 `403 U002`（本机实测：43k 汉字≈129KB 通过、44k 失败；100k ASCII 通过、140k 失败）。`flatten` 新增预算参数，`buildTask` 传入 `INPUT_TOKEN_BUDGET = 100_000` 与 `PROMPT_BYTE_BUDGET = 112_000`；先按 `User:` 轮次从最旧整轮省略并加省略提示，最新一轮仍超预算时按码点保尾（同时受 token 与字节上限约束）并加截断提示；系统提示计入同一预算。仅按 100k token 预算时汉字约 300KB 仍会撞 U002，故以字节上限为主。
3. **V3 会话盐与 4011 换盐重试**（`TraeAgentV3Upstream.kt`）：`conversation_id` 加入按会话 basis 维护的内存盐（最多 512 条，满了整体清空），流内 `4011`（非 `4011_denied`）在尚未输出 choices、未取消时轮换盐并重试一次，换盐后 `conversation_id` 变为新的稳定值；`4011_denied` 不重试。
4. **V3 流内错误分类对齐**（`TraeAgentV3Upstream.kt`）：SSE `error` 事件改为走与 HTTP 相同的 `classifyHttpError`，能识别 `4011 + access_rejected [U002]`（归 `agent:4011_denied`），普通 `4011` 仍归 `agent:4011`，不再只取 code 丢弃 message 分类。
5. **V5 过滤子智能体事件**（`TraeAgentV5Upstream.kt`）：`readV5Events` 在解析 JSON 后丢弃带非空 `parent_agent_run_id` 的事件（子任务正文、思考、工具调用、用量、结束事件都不再串入父级结果）；字段缺失或为 `null` 的普通事件不受影响。
6. **token 估算保守化**（`TraeAgentV5Upstream.kt`）：`estimateTokens` 改为按码点计算，CJK（含扩展 B）与非 BMP 字符（emoji 等）按 1 token，其余 BMP 字符按 0.4 token/字（旧口径 0.25 对英文、代码、工具输出偏低）；`tailByTokens` 同步按码点回退，避免截断代理对。V5 的 150000 token 预算与 100000 重建预算不变。
7. **文档与仓库卫生**：README「致谢与许可」与 `NOTICE` 删除已下线的 Sliverkiss/traework2api 条目（NOTICE 后续条目重编号）；`.gitignore` 增加 `.agent-teams/`、`.dsh-meow/`；README / 使用说明同步版本与 token 估算口径。
8. **验证与产物**：`gradlew.bat clean` 后 `compileDebugKotlin --offline`、`build-apk.ps1` 均成功；MuMu Android 12 模拟器覆盖安装 0.4.89 后冷启动，日志 `TraeUpstream: 上游自检全部通过`（含 16 槽、token/字节裁剪、换盐、SSE 分类、子智能体过滤、token 估算新断言），`MainActivity` 前台运行、无崩溃日志。真实账号实测（CN 号，当前账号 V5 对 `deepseek-v4.1-flash-1214`/`doubao-seed-2.2-turbo`/`kimi-k3.2-flash` 均返回 `4011_denied`，全部走 V3 兜底）：`/healthz` 200、`/v1/models` 25 个；非流式与流式均返回 `OK`（流式含 `[DONE]`）；工具调用返回 `get_weather({"city":"北京"})`，回灌结果后 `doubao-seed-2.2-turbo` 总结为「北京今天的天气：晴，气温 12℃」；长上下文（V5 拒绝后 V3 兜底）实测 43k 汉字（≈129KB）通过、44k 汉字 403，100k ASCII 通过、140k ASCII 403，据此加字节上限后 46k 汉字（裁剪到 40,115 prompt tokens）、128k 汉字（40,079）、140k ASCII（83,906）均返回预期，4 万字旧轮 + 新轮多轮对话只保留最新轮（4,701）正常回复；V5 子智能体过滤与 token 估算因该号 V5 被拒仅由启动自检覆盖。APK：`out/TraeWork2API-0.4.89-debug.apk`（2045275 字节，SHA-256 `2C52AEA1907C314C654F7A1BD708FF3436A3B9D9D72204369F9B364E05395168`）。本版未单独发布 Release，已随 v0.4.90 推送至 `main`（`833f964` 包含本次提交）。

## [0.4.88] - 2026-12-27
`versionName` 0.4.87 → **0.4.88**、`versionCode` 91 → **92**。

1. **V5 工具参数累计分片合并**（`TraeAgentV5Upstream.kt`）：`mergeV5Json` 的字符串叶子改为累计/重叠判断——新片段以已累积内容开头时直接采用新片段，避免上游把完整参数快照当增量重复发时拼成重复串；其余对象/数组递归合并与跨词碎片行为不变。新增嵌套累计字符串、完整累计 JSON 分片自检断言。
2. **V5 上下文预算改为 150000 token**（`TraeAgentV5Upstream.kt`）：删除内联记录 60000 字符硬截断，新增 `estimateTokens`（CJK 1 字≈1 token、其他 4 字符≈1 token）、`fitTranscript`（按 user 消息边界从最旧完整轮次省略，单条超长保尾并带省略提示）、`buildFreshPrompt`（计入系统提示、工具定义、工具指令及 512 token 预留；固定部分超预算直接判失败）。遇到 `U001`/`4026`/`compaction_required` 时按 `EMERGENCY_INPUT_TOKEN_BUDGET=100000` 保守预算重建一次，仍失败由 `soloErrorCode` 映射为 `context_length_exceeded` 并返回中文「对话过长」提示；该重建不进入 V5→V3 回退名单。
3. **4011 与账号×端点拒绝拆分**（`TraeAgentV3Upstream.kt`、`TraeAgentV5Upstream.kt`、`TraeUpstream.kt`、`LocalFakeServer.kt`）：`4011` 且 message 含 `access_rejected`/`U002` 归为 `agent:4011_denied`，V5 不再同号换会话重试（普通 `4011` 保留同号重试一次），网关仍允许单次 V3+Helios 兜底，最终错误映射 `access_denied` 并提示未触发冷却或换号；`U001`/`compaction_required`/`context_length_exceeded` 归为 `agent:context_too_long`，与账号风控 `U002`/`access_rejected` 区分，永不冷却、不换号、不回退 V3。
4. **失败诊断头白名单**（`TraeUpstream.kt`、`TraeAgentV3Upstream.kt`、`TraeAgentV5Upstream.kt`）：`Attempt` 新增 `diag`，非 2xx 响应时用 `diagHeaders` 摘取 `x-tt-logid`、`x-tt-trace-id`、`x-dsa-origin-status`，去掉换行/制表符并截断 160 字符；`runWithRetry`/`runAgentTransport` 返回诊断串，`failureLogFields` 以 `diag=` 追加失败日志，不记录凭证、prompt 或响应正文。
5. **验证与产物**：`assembleDebug --offline` 成功；MuMu Android 12 冷启动自检全部通过（含新增合并、token 估算/裁剪、4011 拒绝/长上下文分类、诊断头白名单断言）、`/healthz` 200、`/v1/models` 25 个；`deepseek-v4.1-flash-1214` 非流式返回 `OK`；`doubao-seed-2.2-turbo` 流式 SSE 含 `[DONE]`；65,128/120,128/156,128 汉字长文分别以 67,322/122,322/151,780 prompt tokens 返回「长文收到」（15.2 万 token 未触发 U001，降级分支由自检覆盖）；工具调用返回 `get_weather({"city":"北京"})`，回灌工具结果后多轮总结正常。APK：`out/TraeWork2API-0.4.88-debug.apk`（2037667 字节，SHA-256 `9B1A2B1B0995DB5B6C48A62B43D44CE6F846BEA5C174526009891D0B371AE3E0`）。已推送 GitHub main 并发布 Release v0.4.88。

## [0.4.87] - 2026-12-27
`versionName` 0.4.86 → **0.4.87**、`versionCode` 90 → **91**。

1. 新增统一的 Token 续期模块（`TokenRenewal.kt`）：所有续期入口（网关取 token、临时选号、积分监测临期扫描、批量签到、后台自动巡检）共用同一套「是否该续期」判断，到期前 **7 天**（写死 `RENEW_AHEAD_SEC`）进入续期窗口；删掉了原来散落的 `SKEW_SEC` / `SIXTY_MINUTES_SEC` 等阈值，不再出现"一值两用"或各入口口径不一致。
2. 后台自动巡检（每 30 分钟最多一次，App 启动及积分监测轮询时触发）只续期 7 天内到期、已过期、到期时间未知的账号；同一时刻只允许一个续期任务，连续续期账号之间间隔 0.6 秒，网络不可达或上游临时失败按下拉阶梯退避（30 分钟 → 2 小时 → 6 小时 → 24 小时），不会失败一次就反复重试；成功续期后 6 小时内不重复续期（防频繁刷新）。
3. 续期结果统一状态机并标注到界面：正常有效 / 剩 N 天 / 已过期·待续期 / 续期失败·稍后自动重试 / 已过期·需重新登录（refreshToken 失效、或无 refreshToken 且已过期）/ 无法自动续期 / 到期未知；已标「需重新登录」的账号不再参与换号、自动签到和自动续期，也不会在后台反复请求上游；续期成功后刷新轮换后的 refreshToken 会通过 CAS 写回，旧请求不会覆盖新登录态；重新登录、删除账号、导入配置时同步清理该账号的续期状态。
4. 账号页新增「Token 续期」只读状态卡：显示当前状态（全部有效 / N 个待续期 / N 个需重新登录）和上次自动检查结果，不提供手动续期按钮（续期全部由后台自动完成）；账号详情页新增「自动续期」与「上次续期」信息行（无手动续期按钮）；续期、批量签到、刷新全部积分之间互斥，避免并发互相干扰。
5. 账号卡片与列表状态文案、Token 到期时间同步调整（已过期时明确显示「已过期」而不是「即将过期」；「到期未知」不再显示成 1970 年），并修复长芯片文案把 UID 挤换行的问题；新增续期模块离线自检（窗口边界、退避、冷却、失败分类、需重新登录、文案与汇总口径），启动时与原有自检一起运行。
## [0.4.86] - 2026-12-26
`versionName` 0.4.85 → **0.4.86**、`versionCode` 89 → **90**。

1. 国内个人号默认改用上游原生 `agent-v5` 加密通道（真实接口路径 `/api/agent/v5/generate`）：多轮对话在同一上游上下文里增量续接（上下文繁忙或失效时自动带历史记录重建），连续对话记忆更稳，不再依赖已对个人号大面积返回 4011 的 `llm_utils_chat` 直连；国外区（SG）与企业版（SaaS）账号仍走原有直连逻辑不变。
2. 国内个人号原生 `agent-v5` 不可用时，只在还没输出任何内容前单次回退到补了 `X-Helios`/`X-Medusa` 请求头的 `agent-v3`，绝不回退已失效的 `llm_utils_chat`；一旦已开始输出正文就不再换通道重发，避免前后两段话重复拼接。
3. 国内个人号支持原生识图：客户端传入的 base64 图片（`data:image/...;base64,...`）按官方三步流程上传后随 `agent-v5` 发送，同一张图在本次运行期间只上传一次；历史旧图用文本占位、不重复上传；外链图片地址（`http/https`）会明确提示改用 base64 图片，不会悄悄丢掉图片去提问；含图片的请求失败时不回退不支持图片的旧通道。
4. 工具调用改为按需搜索（ToolSearch）模式：客户端声明的工具照常以标准 OpenAI 工具调用返回给客户端执行；模型查工具列表的过程在网关内部自动完成，不把 `ToolSearch`、`DeferExecuteTool` 等内部工具名暴露给下游客户端；工具搜索与客户端工具同一轮出现时合并结果后再继续对话；跨多轮工具的 token 用量按输入取最大、输出累加合并，不多算也不漏算。
5. 限流与换号纪律保持克制：`4011` 只在本号换一个新会话短退避重试最多 1 次，仍失败再回退一次 `agent-v3`；`4011` 和端点风控拒绝（`U001/U002`、`access_rejected`）永不标记账号冷却、永不触发换号（即使手动开了「失败后自动换号」也不会因它们连锁切号）；额度耗尽 `4008` 不标记冷却，是否换号完全看「失败后自动换号」开关。「失败后自动换号」与「多账号临时选空闲号」两个开关默认仍为关闭，关闭时任何失败都不会切换当前账号。
6. 客户端取消请求时只断开本地连接，不再调用上游停止接口（实测上游 `/stop` 会把整个上下文作废导致后续请求报上下文占用）；排队帧只刷新排队状态、不当正文也不会被误判为无响应卡死。
7. 完善启动自检：新增 `agent-v5` 加解密往返、SSE 分帧与历史替换、排队帧、工具映射与内外工具隔离、多轮增量判定、跨轮用量合并、图片与 CRC32 校验等纯离线自检，以及国内个人号 V5→V3 路由、不回旧直连、不丢图回退、取消收尾与共享重试预算自检；原有自检全部保留。

## [0.4.85] - 2026-12-24
`versionName` 0.4.84 → **0.4.85**、`versionCode` 88 → **89**。

1. 修复直连上游以 HTTP 403 返回限流拒绝时直接报错的问题：现在能识别其中的限流（4011）并自动转备用通道回复；其它非限流类 HTTP 错误仍按原状态码如实提示。
2. 修复同一进程内重复进入界面（含切换深浅色重建）时偶发闪退并断开本地服务的问题。
3. 备用通道长时间不出内容时更快重试并限制连续空等次数，减少单个请求长时间占用队列导致后续对话一起等待的情况。
4. 修复 kimi-k3.2-flash 等模型在备用通道排队时被误判为卡死的问题：排队中持续显示排队名次提示并继续等待，真正长时间无响应才结束；备用通道单连接最长等待放宽到 900 秒。

## [0.4.84] - 2026-12-23
`versionName` 0.4.83 → **0.4.84**、`versionCode` 87 → **88**。

1. 模型按目录原名传递，保留 `-max` 等后缀。
2. 多段 token 用量合并统计，避免只记到最后一段。
3. 修复工具调用被漏接导致失败的问题：同时兼容 `run_mcp` 与工具直调并归一工具名，未声明的工具仍不执行。

## [0.4.83] - 2026-12-23
`versionName` 0.4.82 → **0.4.83**、`versionCode` 86 → **87**。

一键签到按钮恢复可重复点击：

1. 平时显示「一键签到全部账号」，部分已签显示「补齐剩余账号」，仅签到进行中显示「签到中…」并禁用。
2. 每次点击先查账号签到状态：已签到跳过，未签到才签到；批量签完后新增的账号也能再次点击补签。

## [0.4.82] - 2026-12-23
`versionName` 0.4.81 → **0.4.82**、`versionCode` 85 → **86**。

账号设置新增「转发选号」分区（在「积分监测 · 自动换号」之后、「备份」之前），两个开关默认均关闭：

1. **请求前临时选号**：关闭时保持当前账号按本地队列排队；开启后当前号无空闲槽位或冷却时，临时使用其它空闲国服账号（不改当前账号、不持久化）。
2. **失败后自动换号**：关闭时上游失败直接返回错误，不切换当前账号、不标记冷却；开启后按原规则冷却并切换当前账号。
3. 两个开关切换立即生效、重启后保持；低余额/临期自动换号仍由「积分监测 · 自动换号」单独控制。

## [0.4.81] - 2026-12-23
`versionName` 0.4.80 → **0.4.81**、`versionCode` 84 → **85**。

1. **未知/非法/空目录模型**：在本地直接返回 HTTP 400（`model_not_found` / `invalid_model` / `model_catalog_not_ready`），缺失模型回落当前目录首个非会员模型，不再把未知模型送给上游触发 4011/4001 与 10 分钟账号冷却。
2. **账号详情签到奖励**：改用真实 `credits`，去掉写死 `+100`。
3. **一键签到按钮**：全部国服账号今日已签时禁用并显示「今日已全部签到」（0.4.83 起已恢复可重复点击）。
4. **旧 DeviceProof 数据清理**：启动时幂等清理 0.4.74 遗留的 `dp_*` 键与 `cn_device_proof_experiment`。
5. **模型数量口径**：当前模型目录统一为 25 个（随上游更新）。
6. **账号页底部避让**：内容视口底部避开胶囊导航，最底部「账号设置」不再被遮挡或误触「模型」Tab。

## [0.4.80] - 2026-12-23
`versionName` 0.4.79 → **0.4.80**、`versionCode` 83 → **84**。

P2：先核查再修两处确定代码缺陷：

1. **过期旧 token 泄露给调用方**（`TraeAuthApi.kt`）：`validTokenForUid` 与 `ensureValidToken` 原来在 refresh 缺失/续期异常时直接返回 `accessToken.takeIf { isNotBlank() }`，即使 token 已过期也返回。新增 `fallbackTokenIfValid(accessToken, expiresAt)`：仅 nonblank 且 `expiredWithin(expiresAt, 0)` 为 false 才返回旧 token；否则返回 null。`TraeAuthApi.selfCheck` 补 4 条边界断言（未过期/过期/exp=0/空串）。
2. **当前账号卡签到按钮无 9074 重试**（`MainActivity.kt`）：`claimCheckin` 现在与 `BatchCheckin` 一致，claim 返回 9074 时等待 2 秒重试一次（常量 `CHECKIN_9074_RETRY_MS=2000`），仍失败提示已自动重试一次。
3. **未改（需确认/非缺陷）**：`TraeAuthStore.pickFailoverCandidate` 只剩国际服时仍回退到国际服（现有自检明确要求“聊胜于无”，属既有策略，不属本次 P2）；`accountChooser` 的自动选号与 `failoverProvider` 主动切 active 的策略未改；403 现场归因仍需用户日志。
4. **验证**：`assembleDebug --offline` 成功，MuMu 安装 0.4.80/84，冷启动自检通过、无 FATAL/自检失败，`/healthz` 200 ok；未做 live 签到。APK：`out/TraeWork2API-0.4.80-debug.apk`；详见 `out/release-0.4.80.md`。

## [0.4.79] - 2026-12-23
`versionName` 0.4.78 → **0.4.79**、`versionCode` 82 → **83**。

P1：修复一键签到部分账号 9074 失败与单账号补签覆盖整批结果：

1. **9074 自动重试一次**（`BatchCheckin.kt`）：新增 `CHECKIN_9074_RETRY_DELAY_MS=2000`；查询签到状态返回业务码 9074 时等待 2 秒重查一次；`claim` 返回 9074 时等待 2 秒重试一次；仍失败保留「操作过于频繁（9074）」文案并注明已自动重试一次。网络失败（null）不会重试。
2. **查询结果带业务码**（`TraeUpstream.kt`）：新增 `CheckinLookup(status, code)` 与 `fetchCheckinLookup`；`fetchCheckin` 兼容委托。`BatchCheckin.checkinOne` 对 `code=1001` 明确提示「登录已失效，请重新登录」，其余状态查询失败仍保持原综合提示。
3. **单账号补签合并结果**（`BatchCheckin.kt`）：新增 `mergeResult(existing, single)`，按 uid 替换/追加；`runOne` 读取当天已有 `last_results` 后合并写回，不再覆盖整批。补 `BatchCheckin.selfCheck` 两条断言（保留其它账号、同 uid 替换）。
4. **未处理**：`MainActivity.claimCheckin`（当前账号卡签到按钮）不经过 `BatchCheckin`，未加 9074 重试；`validTokenForUid` 续期失败返回旧 token、`failoverProvider` 国际服兜底仍未改。
5. **验证**：`assembleDebug --offline` 成功，MuMu 安装 0.4.79/83，冷启动自检通过、无 FATAL/自检失败，`/healthz` 200 ok。因会消耗真实签到次数，未做 live 签到 claim 测试。APK：`out/TraeWork2API-0.4.79-debug.apk`；详见 `out/release-0.4.79.md`。

## [0.4.78] - 2026-12-23
`versionName` 0.4.77 → **0.4.78**、`versionCode` 81 → **82**。

修复 0.4.72 多账号选号可能选到国际服/失效账号导致的上游 403：

1. **选号候选过滤**（`Gateway.kt`）：新增 `isChooserCandidate`，只接受 `region.isSupported`（当前仅 CN）且未冷却的账号；`usableAccountCountProvider` 只统计这些账号，国际服账号不再抬高每账号并发上限（1 路/2 路）。
2. **accountChooser 收紧**（`Gateway.kt`）：当前账号区域不受支持时不主动选号；候选只从国服未冷却账号取；逐个候选调用 `validTokenForUid`，取 token 失败或解密失败的候选跳过并尝试下一个，不再选中第一个无效账号后直接返回 null。
3. **自检**（`Gateway.selfCheck`）：断言 CN 账号进入候选、SG 账号不会进入自动选号列表。
4. **范围**：本版只处理 P0 选号过滤；未改 0.4.72 的签到路径、`runOne` 覆盖 `last_results`、`failoverProvider` 行为或 0.4.71→0.4.72 的其他逻辑。
5. **验证**：`assembleDebug --offline` 成功，MuMu 0.4.78/82 安装冷启动自检通过，无 FATAL/自检失败，`/healthz` 200 ok。APK：`out/TraeWork2API-0.4.78-debug.apk`；详见 `out/release-0.4.78.md`。

## [0.4.77] - 2026-12-23
`versionName` 0.4.76 → **0.4.77**、`versionCode` 80 → **81**。

本版实现 **P1-2 传输层有限退避**，并扩大 agent-v3 的 live 覆盖；不改 UI、认证、存储，不做 P1-1、SSE 心跳、长冷却或 DeviceProof。

1. **请求级共享预算**（`TraeUpstream.kt`）：`RequestBudget` 每客户端请求最多 3 次出站尝试，挂在 `CancelSignal.requestBudget`；`LocalFakeServer` 每请求新建 `CancelSignal`，换号复用同一对象，因此初始请求、传输重试、function 候选切换、agent-v3 回落与换号首次尝试共享同一预算。预算耗尽后的换号入口在取名额/发上游前返回 errorFrame+onResult(lastError)，0 上游调用。
2. **可重试范围**：仅 IO 异常（IOException/SocketTimeout/Connect/UnknownHost/Socket/SSL/EOF/StreamReset 等）、HTTP 502/503/504、首事件前静默（`solo:silent`/`agent:silent`）、首事件前 `interrupted`。业务码 `4011/1005/4008/4001/4023/429`、其它 4xx/500、已收到首事件（含排队事件）、已输出 choices、取消、参数/解析异常一律不重试；4001/4023 仍只走既有 function 候选切换，4011 仍只回落 agent-v3 一次。
3. **退避与取消**：第 1/2 次重试等待 400ms/1200ms + 0–200ms jitter；等待在 `AccountGate` 名额持有期间进行，可被 `CancelSignal.cancel()` 立即唤醒并释放名额；取消后不补错误帧、不记 usage。同一请求内所有尝试（直连候选、重试、agent-v3、换号）保持同一个 `session_id`，客户端显式传入优先。
4. **首事件看门狗**：从发请求到首个完整 SSE 事件（含排队/`agent_identity`）设 15,000ms 集中常量；超时取消本次 Call 并映射 `solo:silent`/`agent:silent`，收到首事件或结束时 disarm；取消优先。
5. **与既有机制**：`agentAttempts` 仅逻辑任务调用时 +1，传输重试不增；4011→agent-v3 仍只一次；choices 后错误零重放；全冷却 429 前置不变；usage 每客户端请求一次，终态 `DONE` 恰好一次。
6. **验证**：
   - 独立 fake（真实 Gateway/LocalFakeServer + loopback fake upstream，临时 instrumentation 不进入发布源码）：`SHIPPED_SELF_CHECKS PASS`、`RETRY_503_SUCCESS PASS attempts=3 gaps=489/1233ms session shared DONE=1`、`RETRY_504_EXHAUSTED PASS attempts=3 downstream=502 no 4th request`、`CHOICES_NO_REPLAY PASS attempts=1 no agent no retry DONE=1`、`RETRY_4011_AGENT PASS 503->4011->agent sequence=3 shared session agent usage=1`、`ALL_FAKE_E2E PASS`。
   - MuMu 当前 CN 账号 `3695871032827027` live 矩阵：`deepseek-v4.1-flash-1214`、`qwen3.8-flash`、`doubao-seed-2.2-turbo` 三个模型 × stream/non-stream 均 HTTP 200、正文 `OK`、stream `DONE=1`；每个模型直连均先记录 `solo:4011`，由 agent-v3 回落成功。工具循环 `read_file` 读取 `/sdcard/Download/DSH-Go/test.txt`（内容 `DSH_LOCAL_075_9F3A7C`）并回灌后最终正文为本地文件内容。
   - 多账号、SG、企业账号、当前轮图片仍未覆盖；15s 看门狗在 live 中未触发，未调整阈值。
7. **最终 APK**：`out/TraeWork2API-0.4.77-debug.apk`（1,904,023 字节），SHA-256 `5A5A4B36A57249059AC76EA3B96FD01FB8234B70DBEA830383D261F020962122`，MuMu 安装包哈希一致，版本 0.4.77/81；冷启动无 FATAL/自检失败，`/healthz` 200 ok、`/v1/models` 200。详见 `out/release-0.4.77.md`。

## [0.4.76] - 2026-12-22
`versionName` 0.4.75 → **0.4.76**、`versionCode` 79 → **80**。

**删除 0.4.74 的 CN DeviceProof 实验开关与实现**，避免用户误触无效功能：

1. **移除 UI**（`MainActivity.kt`）：删除「账号设置 → CN DeviceProof 实验」开关、状态行、强制续期逻辑及账号详情里的 DeviceProof 状态展示。
2. **移除认证与存储**（`TraeAuthApi.kt` / `TraeAuthStore.kt`）：删除 P-256 设备证明换票（SOLO→IDE 双候选）、`DeviceProofCrypto`、`dp_*` 材料生成/读取、备份导入导出中的 `deviceProof` 字段及相关自检。续期恢复为原来的 legacy `/cloudide/.../ExchangeToken` 单一路径。
3. **兼容**：已登录账号的 token/refresh 不受影响；旧数据里遗留的 `dp_*` 键不再读取（不主动清理）；含旧 `deviceProof` 字段的备份仍可导入，该字段被忽略。15 位聊天 `deviceIdFor` 与 0.4.75 agent-v3 回落保持不变。
4. **背景**：0.4.74 实测换票 HTTP 200 且 `DeviceBindStatus=BOUND`，但当前账号实验关闭/开启各 5 次仍全部首帧 4011，未改善聊天；该开关已无使用价值。
5. **验证与产物**：离线构建、冷启动自检、MuMu 安装与 agent-v3 基础回归通过；最终 `out/TraeWork2API-0.4.76-debug.apk`，详见 `out/release-0.4.76.md`。

## [0.4.75] - 2026-12-22
`versionName` 0.4.74 → **0.4.75**、`versionCode` 78 → **79**。

本版加入 **CN agent-v3 `create_agent_task` 回落通道**，用于绕过 `llm_utils_chat` 的 4011。仅 CN 个人账号、直连未输出任何 choices 且返回 `solo:4011` 时触发一次；成功后按 host+uid 内存优先 1 小时，失败立即恢复直连优先。不恢复 remote/v1 云端沙箱。

1. **新增 `TraeAgentV3Upstream.kt`**：实现 magpie 0.2.83 / `779f440` 的 `POST https://api5-normal.mchost.guru/api/agent/v3/create_agent_task`。请求体 AES-256-GCM 加密（key 前 8 字节 XOR 8 字节 salt、12 字节 nonce、秒级 `X-Requested-At` 为 AAD、`base64(nonce||ct||tag)`），客户端版本头 `3.4.38 / 20261124`；模型取基础 `config_name`（去掉 `-max` 后缀）；历史按 user/assistant/tool 拍平，system 进 `raw_rules`；工具只以请求声明的客户端工具进入 MCP server `client`，`mcp_tool_name` 为 map。
2. **回落编排**（`TraeUpstream.kt`）：仅 `region == CN`、非 SaaS token、当前轮无图片、直连 `solo:4011` 且 `choices=false`、未取消时调用 agent-v3 一次。choices 已输出后任何错误都绝不换路重放；当前轮图片、SG、SaaS 继续走原直连路径；agent-v3 失败时保留原直连 4011 语义（P0 冷却/换号不变）。复用现有 `AccountGate`、`CancelSignal`、`choices/emitted` 和 OkHttp。
3. **工具本地执行边界**：只接受 `run_mcp` + `server_name=client` + inner 工具在声明集合内（支持 `client_` 前缀归一），参数分片合并后转为 OpenAI `tool_calls` 交给客户端；`web_search`、`finish`、`EnvironmentSetup`、终端/云文件工具及未声明 inner 一律丢弃。App 不执行工具，DSH 等客户端在 Android 本地执行并回灌 `tool` 消息；下一轮历史同时识别 `function` 与 `function_call`。
4. **SSE 转换**：`thought`/`output`/`message` 转为 OpenAI delta（`thought` 正文、`reasoning_content` 推理），`tool_call` 聚合为 `tool_calls`，`token_usage` 归一为 usage，`turn_completion/done/chat_done` 收尾；无正文且无有效工具调用时按 `agent:empty` / `agent:unfinished` 报错。usage、`finish_reason` 与 `[DONE]` 各恰好一次。
5. **优先状态**：完整成功后按 `agentHost+uid` 记 1 小时内存优先（不持久化、不跨账号）；优先任务在 choices 前失败立即清除，本轮回直连一次且不再开第二个任务；优先任务自身成功不滑动续期。
6. **离线自检与独立 fake**：AES 固定向量、headers/body、history/system、MCP map、`run_mcp` 白名单、参数分片、并行调用、工具结果回灌、4011 回落时机、choices 后零重放、1 小时优先/失败复位、取消、P0 全冷却 429 均覆盖；独立 fake 结果 `ALL_GATEWAY_FAKE PASS`。
7. **MuMu 当前账号实测**：同账号同模型 `deepseek-v4.1-flash-1214` 下，直连 `llm_utils_chat` HTTP 200 但首事件 `error/4011`；agent-v3 HTTP 200，首业务事件 `thought`，正文 `AGENT075_OK`，usage 正常。non-stream 与 stream 均通过（stream `DONE=1`）。工具链实测：请求声明 `read_file` 后 agent-v3 返回 `tool_calls(read_file, path=/sdcard/Download/DSH-Go/test.txt)`；由客户端本地读取该文件后回灌 tool 结果，下一轮回复 `DSH_LOCAL_075_9F3A7C`。**当前账号 4011 经 agent-v3 恢复业务正文，工具仍由本地执行。**
8. **最终 APK 与集成**：`build-apk.ps1` 生成 `out/TraeWork2API-0.4.75-debug.apk`（1,904,223 字节），SHA-256 `11CB928771BCB3753FD826CDC1B6B8DFDF70D5208B0A57F7F6816E7DE84D3A90`，与 MuMu 安装包哈希一致，版本 0.4.75/79；`/healthz` 200/ok、`/v1/models` 200/24。详见 `out/release-0.4.75.md`。

## [0.4.74] - 2026-12-22
`versionName` 0.4.73 → **0.4.74**、`versionCode` 77 → **78**。

本版交付**默认关闭的 CN DeviceProof 绑定换票实验**：验证设备绑定能否改善自然 4011，不把换票成功或 `BOUND` 等同于聊天恢复，也不宣称 4011 根治。

1. **实验开关与续期入口**（`MainActivity.kt` / `TraeAuthApi.kt`）：「账号 → 账号设置 → CN DeviceProof 实验 → 绑定换票」默认关闭；仅 CN 且开启后、确实需要续期时进入实验。开关 `false → true` 通过既有 `Gateway.locked`、`loadActiveSession` 和密文 CAS 强制续期一次；已开启时新登录仍先走 legacy 取得 UID，保存后才尝试绑定。关闭本身不换票、不清状态；SG 与 fresh/off 保持 legacy。
2. **DeviceProof 协议**（`TraeAuthApi.kt`）：绑定端点固定为 `region.ugHost + /trae/api/v3/oauth/ExchangeToken`，顺序为 `SOLO_PC/0.1.64` → `IDE_PC/3.3.99` → legacy。请求含 12 项 `DeviceInfo` 与 3 项 `DeviceProof`；P-256 私钥对六段 UTF-8 原文做 `SHA256withECDSA`，输出 DER + 标准 Base64；每次候选使用新的 Unix 秒时间戳和 32 位小写 hex nonce。任一候选 `2xx + Token` 即停止，不继续消耗候选。
3. **每账号持久化与兼容**（`TraeAuthStore.kt`）：仅实验续期时懒生成 64 位小写 hex machine 与 P-256 密钥；PKCS8 私钥和 SPKI 公钥均复用现有 AES-256-GCM/AndroidKeyStore，材料首写获胜、残缺不自动重生。既有 15 位聊天 `deviceIdFor`、聊天头与 `AccountMeta` 不变，默认关闭不生成 `dp_*`、不迁移健康账号；删除、导入导出和跨重启均覆盖设备材料及状态。
4. **真实回退与 refresh 轮换**：绑定候选全失败才以同一续期快照 refresh 调 legacy；两条路都在上游返回非空 `RefreshToken` 时轮换，否则沿用旧值。双失败不写 access/refresh/expiresAt 或绑定状态；`2xx + Token` 但无状态字段为 `proofUsed=true/bound=false/UNKNOWN`，只有原始字段明确为 `BOUND` 才记绑定成功，legacy 成功为 `false/false/LEGACY`。
5. **离线自检与独立 fake**：固定 P-256 密钥正反验签、DER/Base64、六段原文、顶层 6 项/DeviceInfo 12 项/Proof 3 项、默认关闭、稳定派生、legacy 状态和旧状态序列化均进入 `selfCheck`，不自发网络请求。t3 的 9 组 DeviceProof fake 覆盖 SOLO/IDE/legacy、refresh 轮换/沿用、UNKNOWN、双失败保值、CAS、4 线程单次续期、SG 与备份；整机 reboot 后材料、开关、BOUND/token 保持不变。
6. **MuMu 三层 A/B 实测**：L1 真实 SOLO ExchangeToken HTTP 200，Token/RefreshToken 均存在，refresh 已轮换并写回；L2 `Result.DeviceBindStatus=BOUND`，本地 `proofUsed=true/bound=true`。L3 同账号、同模型、同 body 的 off 5/5 与 on/BOUND 5/5 均首帧 error/4011，非 4011 均为 0/5。**绑定链路和本地回退已验证，当前账号聊天 4011 未消除**；这只是当前账号 5+5 样本，不外推其它账号，也不把可控代码判为失败。
7. **安全与范围审查**：t4 独立只读审查 `verdict=pass`；15 份 logcat 及构建/instrument 日志敏感模式 0 命中，私钥不明文进入索引或日志，只有用户显式导出的备份可能含设备私钥。未实现 P1-1/P1-2、SSE 心跳、长冷却、聊天头变更或 agent-v3；独立验证后原包开关恢复关闭。
8. **最终 APK 与 smoke**：`build-apk.ps1` 生成 `out/TraeWork2API-0.4.74-debug.apk`（1,857,723 字节），SHA-256 `6FDEA514CB1772E8E4839DCE4ADD989EE52603DE9B20B09CD452D30C12B70A5F`；安装到 `emulator-5554` 后设备包哈希一致，版本 0.4.74/78，冷启动无 FATAL/自检失败，开关实际为关闭，`/healthz` 200/ok、`/v1/models` 200/24 个模型。详见 `out/release-0.4.74.md`。

## [0.4.73] - 2026-12-22
`versionName` 0.4.72 → **0.4.73**、`versionCode` 76 → **77**。

本版只实施冻结的 P0：设备身份自检与口径、全账号冷却兜底、4011 失败观测；不宣称已经消除 4011 的全部病因。

1. **P0-1 自检与口径**（`TraeUpstream.kt` / `LocalFakeServer.kt`）：`deviceIdFor` 的既有派生算法、固定向量和所有现有 uid 的输出保持不变；拼聊天头与自检共用保守生成域校验，接受 `2^52-2`、不把 `2^52-1` 纳入生成域。该边界只是本地保守策略，不是已测得的上游精确阈值。补空 uid 同时省略 `X-Uid` / `X-Device-Id`、`3004/4017 → COOLDOWN`、`4008/cancelled → FAIL_FAST` 自检；注释改为「非法设备形状是已确认诱因之一，合法身份仍可能 4011」。
2. **P0-2 全冷却 429 兜底**（`LocalFakeServer.kt` / `Gateway.kt`）：新增账号总数/非冷却数口径，不再把 0 个可用账号伪记为 1。账号存在但全部冷却时，在取凭证、`streamingChat` 和任何下游响应头之前直接返回 `application/json` HTTP 429、`error.code=rate_limit`；stream/non-stream 一致，上游与用量记账均为 0，不再继续使用 demoted 当前号。无账号仍走原占位回复，冷却结束后恢复转发。
3. **P0-3 4011 观测**（`TraeUpstream.kt` / `LocalFakeServer.kt`）：失败/重试日志记录 `region`、`uid`、`model`、`attempt`、`channel`、`code`、`choices`、`cooldownDecision`、`firstByteMs`、`totalMs`，区分 HTTP 与 SSE 4011；删除聊天 HTTP 错误正文日志，不记录 token、refreshToken、prompt、DeviceProof 或完整设备私密材料。
4. **范围保持不变**：既有单账号 1 路/多账号每号 2 路、首字节前一次换号、choices 后不重放、取消释放名额均不变；未加入账号×模型冷却、传输退避、DeviceProof、SSE 心跳、30 分钟长冷却或版本头拆分。
5. **独立验证与审查**：真实 `Gateway` / `LocalFakeServer` + 确定性 loopback fake upstream 验证成功 stream/non-stream、DONE/usage 单次、choices 后 4011/interrupted 零重放、排队与活跃取消、名额释放、全冷却 429/上游 0、无账号占位与恢复；独立代码审查 verdict=pass，无 blocker/high 或返工项。
6. **观测口径**：`cooldownDecision` 只是 `classifyUpstreamError` 的错误分类结果，不代表已实际执行冷却/换号；choices=true 时实际 failover=0。`firstByteMs` 在内层表示首次转换帧、外层表示首次下游帧，不是统一的网络 TTFB。
7. **live 边界**：现场唯一 CN 账号在两个模型及冷却恢复后仍自然 SSE 4011；本 App 的分类、全冷却 429、完整脱敏日志和不重复记账均验证正确。真实成功 live、多账号与 SG 未覆盖，不能据此宣称 4011 根因已彻底修复。
8. **最终产物 smoke**：`build-apk.ps1` 生成 `out/TraeWork2API-0.4.73-debug.apk`，SHA-256 `ADA56E0B5352D692E6B6E589F0F050AACF360CFF780DB4C75960C0A1F7898E0F`；设备安装包哈希一致、版本 0.4.73/77，冷启动无崩溃或自检失败，`/healthz` 200/ok、`/v1/models` 200/24 个模型。详见 `out/release-0.4.73.md`。

## [0.4.72] - 2026-12-19
`versionName` 0.4.71 → **0.4.72**、`versionCode` 75 → **76**。

直连聊天增加按账号本地并发排队，尽量减少 4011 限流（`TraeUpstream.kt` / `LocalFakeServer.kt` / `Gateway.kt`）：

1. **每账号独立公平队列**：`TraeUpstream` 新增 `AccountGate`（ReentrantLock + Condition + FIFO 等待队列），
   队列 key 为「区域 host + 账号 uid」；不同账号互不阻塞，同一账号超过并发上限才排队。
2. **动态并发上限**：按发起请求时的可用账号数（排除冷却/降级账号）算一次——仅 1 个可用账号时
   每账号 1 路；2 个及以上可用账号时每账号 2 路。名额覆盖整个直连过程（含候选 function 重试），
   正常结束、失败、取消都在 `finally` 释放。
3. **等待可取消/超时**：最长等 60 秒，每 150ms 检查一次 `CancelSignal`；客户端断开立即退出队列、
   不发上游请求；超时返回中文提示「本地排队等待超时，当前账号请求较多，请稍后重试」，
   该错误不触发换号重试、不记错误用量。
4. **多账号选号**：当前账号无空闲槽位（或已冷却）而其它账号可用时，本次请求优先临时改用空闲账号；
   全部满载时选排队人数更少的账号；只用于本次请求、不切 active、不持久化。4011 等限流仍在未吐正文时
   冷却并换号一次，已经吐正文/工具调用绝不换号重放。
5. **自检**：`TraeUpstream.selfCheck` / `LocalFakeServer.selfCheck` 新增动态上限（1/2 路）、FIFO 公平、
   等待超时、取消、账号 key 隔离、排队超时/取消不换号等断言。
6. **模拟器实测（单账号，DeepSeek）**：1/2/3 路非流式并发均在排队后 200；2 路流式均 200 且带 `[DONE]`；
   排队中客户端断开立即取消且名额释放；`/v1/models`、`/healthz` 正常。连续高频测试时单路仍偶发过一次
   上游短时 4011（间隔数秒后重跑均成功）：排队只消除本 App 内部同账号并发突发，不能控制同账号在
   官方客户端/其它设备上的并发，也不能保证 100% 不触发上游限流。模拟器仅单账号，多账号端到端待真机验证。
   流式计时：单路首字约 1.8s、首字后约 600 字/秒；2 路并发被排队的一路原始首字 3.05s（含排队 1.74s），
   扣除排队后约 1.31s，首字后吐字速度约 616 字/秒，基本不受排队影响。
7. **文档更正（2026-12-19）**：发布前曾把 README 提前写成「最新公开 v0.4.72」，已按当时线上状态改回 v0.4.70，并在本版正式发布时同步更新为 v0.4.72；同步知识库快照与历史表述；更正知识库中「15 秒 SSE `: keep-alive` 心跳」的失实描述——当前源码并无出站心跳实现（CHANGELOG 0.4.21 的对应记录为历史）。

## [0.4.71] - 2026-12-19
`versionName` 0.4.70 → **0.4.71**、`versionCode` 74 → **75**。

移除 remote/v1 聊天接口，CN/SG 统一只走 `llm_utils_chat` 直连：

1. **删除 `TraeIntlUpstream.kt`**：remote/v1 三段式（建会话 → commit → events）、云端沙箱、
   `capQuery` 19800 裁剪、按账号 2 路并发排队、991502 重试、失败会话清理与相关自检全部移除；
   `MainActivity` 删除其 selfCheck 调用与日志过滤。仅保留 `TraeUpstream` 的 `/api/remote/v1/models`
   模型目录读取（只拉模型名单/顺序，不是聊天接口）。
2. **`TraeUpstream.chatStream` 直连化**：CN/SG 都只走 `POST {agentHost}/api/agent/v3/llm_utils_chat`，
   不再回落 remote/v1 云端沙箱；直连未吐正文前遇到流内 `4001/4023`（function 与模型不匹配）时
   按候选 function 最多再试一次，其它错误直接输出中文错误帧，让客户端的本地工具/文件访问始终留在本地。
3. **区域配置**：`TraeRegion` 新增 `chatFunction`（CN=`solo_work_remote`，SG=`solo_work_lite`）；
   SG `agentHost` 改为参考项目实测的 `https://coresg-normal.trae.ai`（US `coreva-normal` 当前未覆盖，
   国际服登录仍关闭，本机无 SG 账号未端到端实测）；SG 模型名录查询改为
   `functions=solo_agent_remote,solo_work_remote` 并取 `solo_agent_remote` 组。
4. **错误码处理**：`solo:1005` → 当前账号套餐不支持该模型（需会员），不重试；`4011/3004/4017`
   视为限流（`LocalFakeServer` 冷却换号）；`4008` 额度用完；`4001/4023` 候选 function 重试仍失败
   则报错；非流式 502 错误文案复用同一套中文映射。
5. **自检**：补充 CN/SG 候选 function、1005/4011 映射、错误分类用例，清理 remote/v1 残留用例。

## [0.4.70] - 2026-12-18
`versionName` 0.4.69 → **0.4.70**、`versionCode` 73 → **74**。

CN/国际服 `remote/v1` 增加按账号轻量排队与失败会话清理（`TraeIntlUpstream.kt`）：

1. **按账号（host + uid）2 路并发闸门**：上游 `solo_agent_parallel_limit` 实测 Free=2；
   以前只串行建会话，第 3 路正在生成的请求仍会撞 `991502`。现在名额从建会话占到事件流结束
   （含失败清理），超出请求最多排队 60 秒，每 200ms 检查 `CancelSignal`，客户端断开可及时退出；
   拿到名额/等待超时/排队取消都有日志，超时返回中文提示 `intl_queue_timeout`，未建会话不留僵尸。
2. **991502 短退避重试**：本地已限 2 路，仍遇到 991502 说明名额被外部客户端占了；在总排队时限内
   间隔 1.5 秒最多重试 2 次（建会话前拒绝、不留僵尸）。`991210/409` 仍绝不重试。
3. **失败/取消后清理已建会话**：仅本轮新建的 session 在 commit 失败、事件流失败/异常、流内 error
   或客户端取消时调用 `DELETE /chat_sessions/{id}`（独立短超时客户端，失败只记日志），并移除
   `sessions` 中对应映射；正常完成不删，复用旧会话失败不删。清理后再释放并发名额。
4. **范围**：只作用于 remote/v1；CN 旧直连（DeepSeek 等正常请求）不排队、不受影响。
5. **自检**：新增并发闸门上限、取消等待、排队超时、991502 判定、账号 key 隔离用例。

## [0.4.69] - 2026-12-18
`versionName` 0.4.68 → **0.4.69**、`versionCode` 72 → **73**。

修复 CN `remote/v1` 建会话 409 / 991210（`TraeIntlUpstream.kt`）：

1. **query 超过 20000 字符硬上限 → 409/991210**：上游 remote/v1 对 `initial_message.query`
   的 content 限制为 20000 个 Unicode 字符，超 1 个字符就回 `409 / 991210 operation_in_progress`，
   且这次被拒的 POST 已在上游落库一个 `status=1` 僵尸会话（客户端拿不到 id，无法清理），
   累积后占满账号并发额度。CN 把全量 messages 拍平进 query，长会话必中；旧直连 4011 回落时
   也会重现，所以 DeepSeek / minimax 都会报「国内服 remote/v1建会话失败 http 409」。
   参考 GitHub `techysy/10router#212` 的定位与修复（2026-12-12）。
2. **`capQuery()`**：发送前把 query content 按 UTF-16 长度压到 19800 字符以内（比上游码点口径
   更保守），保留头部（system 指令/原始任务）与尾部（最近对话/当前问题，55%），中段插入裁剪说明，
   避免切坏 emoji 代理对；触发裁剪时打 `TraeIntlUpstream` 日志（只记字符数，不记正文）。
3. **`createSession()` 按账号（host + uid）串行化**：并发 POST 会撞账号级互斥 409/991210；
   串行后由上游原有的并发上限 2 管理（超出的 991502 在建会话前拒绝，不产生僵尸）。
4. **409/429 不再摘 tools 重试**：`retryWithoutTools()` 对 409/429 或 991210/991502 直接返回，
   避免一次失败再撞一次上游、平添僵尸会话；报错文案追加中文原因提示。
5. **自检**：`TraeIntlUpstream.selfCheck` 新增 capQuery（边界/头尾/emoji 代理对）与
   retryWithoutTools 用例。

## [0.4.68] - 2026-12-17
`versionName` 0.4.67 → **0.4.68**、`versionCode` 71 → **72**。

取自 PR #5（xieani090612）的两项，原始提交保留在历史中；按审核意见做了修改。

1. **前台服务类型 `dataSync` → `specialUse`**（`AndroidManifest.xml` / `GatewayService.kt`）：
   删掉 `FOREGROUND_SERVICE_DATA_SYNC` 权限，`startForeground` 在 API 34+ 传
   `FOREGROUND_SERVICE_TYPE_SPECIAL_USE`（更低版本传 0 沿用 manifest）。Android 15（API 35、
   targetSdk 35+）起 `dataSync` 前台服务有每天 6 小时累计上限，到点系统调 `onTimeout(int,int)`
   并要求几秒内 `stopSelf()`，否则抛 `RemoteServiceException`；网关要 7×24 常驻，改用无时长上限的 `specialUse`。
2. **进程外保活闹钟 `KeepAliveReceiver`**（`KeepAliveReceiver.kt` / `GatewayService.kt` / `MainActivity.kt`）：
   独立 BroadcastReceiver + AlarmManager 广播闹钟（15 分钟，request code 8802，与看门狗 8789 分开），
   服务启动与进入 App 时续挂，用户手动停止时撤销；触发时先查 `shouldRun`，拉起服务的 Intent 带
   `ACTION_KEEPALIVE`，`onStartCommand` 对任何带 action 的闹钟唤醒都先校验用户意图，防"关了又自己开"。
3. **审核修改**：
   - 删除 5 秒重试分支：后台拉起被拦时只记日志（含异常类名与 message），下一轮 15 分钟再试
     （复用 `schedule()` 的 canExact 判断与降级）。实测被拦后 5 秒重试会连续被拒、成死循环，
     且异常被 `runCatching` 吞掉查不到原因；
   - 删除单参 `onTimeout(startId)` 覆写与"绝不 stopSelf"注释：Android 15+ 调的是双参
     `onTimeout(int,int)`（AOSP 默认空实现），单参不会被调用；官方要求超时后几秒内 stopSelf，
     不停止会抛 Fatal Exception。specialUse 本身无超时，不需要该回调；
   - 修正注释：6 小时上限是 Android 15 起（targetSdk 35+）不是 Android 14；AlarmManager 闹钟由
     system_server 持有、不随进程消失，KeepAliveReceiver 定位为厂商清理场景的额外兜底；
   - `onStartCommand` 拒绝闹钟唤醒的分支改为先 `startForeground` 再撤通知并 `stopSelf()`：
     保活闹钟以 `startForegroundService` 拉起时，只 `stopSelf()` 不调 `startForeground` 仍会触发
     `ForegroundServiceDidNotStartInTimeException` 崩溃（模拟器实测）；启动路径的类型判断抽成 `startForegroundCompat()`。
4. **自检**：`Gateway.selfCheck` 调 `KeepAliveReceiver.selfCheck()`（request code 不撞号、周期 ≥ 9 分钟、ACTION 与 manifest 一致）。
5. **验证**：模拟器 Android 12 / API 32（MuMu）：specialUse 低版本兼容、两条闹钟调度、进程死后
   广播拉起、真实闹钟到点恢复、用户停止撤销闹钟与守卫、后台启动被拒时不再 5 秒循环（下一轮 15 分钟）。

## [0.4.67] - 2026-12-17
`versionName` 0.4.66 → **0.4.67**、`versionCode` 70 → **71**。

取自 PR #4（ZhangZuoqian）的两项，按审核意见做了小修；`session_id` 稳定化与固定 debug 签名未并入。

1. **本地 API Key 一键刷新**（`Gateway.kt` / `LocalFakeServer.kt` / `MainActivity.kt`）：
   概览页「本地 API Key」新增「刷新」按钮：确认后生成新 key → `commit()` 同步落盘并检查返回值
   （写盘失败返回 null、界面提示「刷新失败，请重试」，不改运行中的网关）→ 热更新到正在运行的网关，
   不重启服务；旧 key 对下一个请求立即失效（401），账号、模型缓存与调用记录不受影响。
   `LocalFakeServer.apiKey` 由构造器的 `val` 改为 `@Volatile var` + `updateApiKey()`（空值忽略）；
   `Gateway.rotateApiKey()` 与 `start()/stop()` 同为 `@Synchronized`；`MainActivity` 的 key 由
   `by lazy` 改为每次现取（刷新后界面立刻显示新 key）。
2. **缓存字段归一**（`TraeUpstream.kt` / `LocalFakeServer.kt`）：新增 `normalizeUsage()`，把上游
   `token_usage` 的缓存字段（`cache_read_input_tokens` 等）搬到 OpenAI 规范的
   `prompt_tokens_details.cached_tokens`（同时给 DeepSeek 系读的 `prompt_cache_hit_tokens`）；
   只在流式 `writeChunk` 与非流式 `aggregateChunks` 出口搬运，不改 `prompt_tokens` /
   `completion_tokens` / `total_tokens`（计费口径不变），上游没报就原样放过、不伪造字段。
   审核小修：`cached_tokens` 以 `prompt_tokens` 封顶（防命中率 >100%）；嵌套字段为 null 时继续看
   后面的字段；幂等（流式 + 非流式各归一一次结果不变）。`LocalFakeServer` 每次请求结束多打一行
   上游原始 usage（仅 token 数，不含对话内容与凭证），便于排查缓存问题。
3. **自检**：`TraeUpstream.selfCheck` 新增 6 条（归一、计费字段不动、幂等、不造字段、封顶、null 跳过）；
   `LocalFakeServer.selfCheck` 新增 2 条（轮换生效、空值不覆盖）。
4. **未并入的 PR 内容**：`session_id` 稳定化（PR 自己实测 CN 直连通道 `cache_creation_input_tokens`
   与 `cache_read_input_tokens` 连续 9 轮恒为 0，上游不建缓存，改了无收益且改上游参数）；
   固定 debug 签名（硬编码口令，与功能无关）；PR 里的 0.4.56 / versionCode 60 已被既有版本占用。

## [0.4.66] - 2026-12-17
`versionName` 0.4.65 → **0.4.66**、`versionCode` 69 → **70**。

修复客户端点“停止/取消对话”后服务端仍挂在上游排队里：悬浮窗继续显示「转发中 · N」、排队弹窗继续统计旧请求。

1. **监听客户端断开**（`LocalFakeServer.kt`）：新增 `watchClientDisconnect()`，请求体读完后监听本地连接；客户端取消/关闭连接读到 EOF 或异常即触发取消。正常响应结束时先置 `finished=true`，避免正常关闭连接被误判为取消。
2. **上游请求取消信号**（`TraeUpstream.kt` / `TraeIntlUpstream.kt`）：新增 `CancelSignal`，登记并立即 `call.cancel()` 阻塞中的 OkHttp 请求 —— 国服旧直连、remote/v1 建会话、commit、事件流全部接入；取消后不再走换号重试，也不记录错误用量。
3. **立即清理排队与连接位**（`LocalFakeServer.kt`）：请求被取消时移除 `QueuePopup` 对应条目，连接线程退出归还 `connSlots`，`activeConns` 归零。
4. **自检**：`LocalFakeServer.selfCheck` 覆盖“客户端断开触发取消 / 正常结束不误取消”；`TraeUpstream.selfCheck` 覆盖取消信号对已注册及取消后注册的 Call 都生效。

> 实测（模拟器 Android 12 / API 32，真实国服账号）：4 个并发 `Kuka-T` 排队请求同时断开，4 条 `客户端已断开，取消上游请求` 日志一一对应，悬浮球从蓝色忙碌恢复绿色空闲，`usage.jsonl` 不新增；流式回复中途第 2 秒断开同样立即取消且不记用量；随后普通 `deepseek-v4.1-flash` 请求正常完成并记录用量。

## [0.4.65] - 2026-12-17
`versionName` 0.4.64 → **0.4.65**、`versionCode` 68 → **69**。

1. **关闭国际服登录入口**（`MainActivity.kt` / `TraeRegion.kt`）：账号空态与账号设置页的「复制国际服登录链接」按钮保留但置灰禁用（`enabled=false`，无点击监听/按压反馈，不复制不弹提示）；`openLogin` 固定走国服，`TraeRegion.loginEnabled` 对国际服 `requireLogin` 拒绝。已有国际服账号数据与 `TraeIntlUpstream` 代码保留。
2. **审查修复**：`TraeUpstream.chatStream` 增加 `onQueueEnd`，在首个正文输出/done/error/流结束以及 `soloChat` HTTP 失败时立即结束排队态，避免长回复期间排队条目残留；`QueuePopup.remove` 在多请求时同步刷新数量文案；两处登录步骤文案统一为「1. 复制国服登录链接」；`glassButton` 禁用态不挂点击逻辑。
3. **开关动画修复**（`ui/Switch.kt` / `MainActivity.kt`）：`Switch` 新增 `onAnimationSettled` 回调；所有开关通过 `redrawingSwitch()` 在 180ms 滑动动画结束后才整页重绘，修复此前只有「后台隐藏」开关能看到动画、其它开关立即重绘打断动画的问题。

> 实测（模拟器 Android 12 / API 32）：国际服按钮 `clickable=false/enabled=false`，点击不改变区域、不复制不弹提示，国服登录链接正常；录屏逐帧确认「自动换号」滑块经过中间位置并继续滑动，状态保存和页面刷新正常。

## [0.4.64] - 2026-12-17
`versionName` 0.4.63 → **0.4.64**、`versionCode` 67 → **68**。

重写 `ui/Switch.kt` 为手写 Material 3 风格开关：轨道 46×26dp、触摸区 48dp、关闭滑块 16dp / 开启滑块 20dp、开启态纯白圆钮无对勾、主色轨道；颜色走 `Tokens` 语义色；180ms 滑动动画、按下横向拉伸、无过冲。此前尝试引入 `material` 依赖会让 APK 从约 1.7MB 涨到约 7.4MB，故不引入新依赖。

## [0.4.63] - 2026-12-16
`versionName` 0.4.62 → **0.4.63**、`versionCode` 66 → **67**。

精简「后台隐藏」卡片说明文字（去掉过长解释，避免卡片被撑得过高）。

## [0.4.62] - 2026-12-16
`versionName` 0.4.61 → **0.4.62**、`versionCode` 65 → **66**。

新增「后台隐藏」开关（`MainActivity.kt`）：位于「更多」→ 保活设置 →「后台与显示」，**默认关闭**；开启后使用 `ActivityManager.AppTask.setExcludeFromRecents` 把 App 从系统最近任务列表移除，网关、通知栏与定时签到照常在后台运行；关闭后最近任务恢复显示。

## [0.4.61] - 2026-12-16
`versionName` 0.4.60 → **0.4.61**、`versionCode` 64 → **65**。

修正 remote/v1 建会话失败提示：`TraeIntlUpstream` 不再写死“国际服”，改用当前 `cfg.label`（国服回落时报「国服建会话失败」，国际服才报「国际服建会话失败」）；失败日志附带上游响应体（截断 500 字符）便于定位；区域相关状态改用 `TraeRegion` 快照，避免并发切号串区域。

## [0.4.60] - 2026-12-16
`versionName` 0.4.59 → **0.4.60**、`versionCode` 63 → **64**。

排队弹窗改为 **App 外显示**（`QueuePopup.kt`）：App 在前台时不弹；全局 20 秒最多一条、每条显示 2 秒；多请求合并为「上游排队中，N 个请求，最前还有 X 个」；修正 App 自己前台时误判为后台的问题；无悬浮窗权限时退化为 Toast。

## [0.4.59] - 2026-12-16
`versionName` 0.4.58 → **0.4.59**、`versionCode` 62 → **63**。

排队提示改为屏幕底部悬浮窗（新增 `QueuePopup.kt`）：首次入队立即显示，之后约每 15 秒更新最新名次；回复正文不再写入排队文字；使用 `TYPE_APPLICATION_OVERLAY`（与悬浮球同一套悬浮窗权限），不叠加多条 Toast。

## [0.4.58] - 2026-12-16
`versionName` 0.4.57 → **0.4.58**、`versionCode` 61 → **62**。

排队提示去掉 App 内弹窗，改为在回复正文里首次显示 + 每 15 秒一条最新名次（过渡方案，0.4.59 起改为底部悬浮窗、正文不再写排队文字）。

## [0.4.57] - 2026-12-16
`versionName` 0.4.56 → **0.4.57**、`versionCode` 60 → **61**。

1. **上游排队提示**：`TraeUpstream.streamSse` 解析 `queue_begin` / `request_wait_in_queue`（约每 3 秒重发最新 `position`）/ `progress_notice`，排队态通过 `onQueue` 回调上报，回复正文保持干净；后续 0.4.58～0.4.60 逐步演进为底部悬浮窗。
2. **模型页调整**：模型行不再显示上下文长度，点开详情显示「最大上下文」；排序改名/新增为「官方排序 / 名称排序 / 积分消耗」。

## [0.4.56] - 2026-12-16
`versionName` 0.4.55 → **0.4.56**、`versionCode` 59 → **60**。

1. **`/v1/models` 不再对外声明 `context_length`**（`LocalFakeServer` 新增 `withoutContext`）：客户端会把该值预填进上下文设置，而上游 dev 档偏低，带回去会让用户每次手动改。
2. **模型页排序**（`MainActivity`）：支持官方排序 / 名称排序（A-Z 不分大小写）/ 积分消耗（倍率从少到多，无倍率排最后），并加入排序自检。

## [0.4.55] - 2026-12-16
`versionName` 0.4.54 → **0.4.55**、`versionCode` 58 → **59**。

1. **模型表改用远端名录**（`TraeUpstream`）：从 `/api/remote/v1/models` 拉取官方 24 个模型并与详细元数据合并，作为唯一正式模型源；请求头版本码对齐 `20261201`。
2. **按模型归属回放 `function`**：主表模型用 `solo_work_remote`，其余按模型归属 `solo_agent`，避免发错分组导致 HTTP 200 但流内 4001。
3. 并入 0.4.54 的会员/促销标注：解析 `member_only` 等字段，模型行展示「需会员」「促销」标签。

## [0.4.54] - 2026-12-16（未独立发布 WIP）
`versionName` 0.4.53 → **0.4.54**、`versionCode` 57 → **58**。

会员/促销标注初版：模型表仍为临时双分组并集、未实测通过；未单独发布，已由 0.4.55 的远端官方名录替代并纳入正式版本。

## [0.4.53] - 2026-12-11
`versionName` 0.4.52 → **0.4.53**、`versionCode` 56 → **57**。

更新弹窗改成**必须先处理**：背后界面虚化且不可操作，点窗外、按返回键都关不掉。

1. **弹窗不可取消**（`MainActivity.showUpdateDialog`）：`setCancelable(false)` + `setCanceledOnTouchOutside(false)` —— 用户只能在窗里选一个动作（去 GitHub / 加群 / 暂不更新 / 不再提示）。
2. **背景虚化 + 压暗**（新增 `applyModalBackdrop`）：API 31+ 用系统跨窗口模糊（`FLAG_BLUR_BEHIND` + `blurBehindRadius = 20dp`）；系统没开跨窗口模糊或低于 31 时只压暗（`dim 0.55`）。「不可操作」由模态窗口 + `setCancelable(false)` 保证，与模糊无关。
3. **悬浮球一并收起**：它是独立 overlay 窗口，浮在弹窗**上面**、照样能点、也不会被虚化；弹窗期间 `FloatingTag.hide()`，关窗时原样 `show()`（位置读 prefs，不跑位）。
4. **顺带修一个潜在问题**：`showUpdateDialog` 原来先设 `OnDismissListener { updateDialog = null }` 再调 `trackDialog`，后者会覆盖前者，导致 `updateDialog` 永远不复位；现在两件事合进同一个监听（`liveDialogs` 摘除 + `updateDialog` 复位 + 悬浮球恢复）。

> 实测（模拟器 Android 12 / API 32）：启动自动检查触发弹窗，背景已虚化、悬浮球已收起；点窗外与按返回键弹窗均不消失；点「暂不更新」后弹窗关闭、悬浮球恢复。
> 未覆盖：API < 31 或系统关闭跨窗口模糊的机型只有压暗、没有虚化（不可操作一致）。

## [0.4.52] - 2026-12-11
`versionName` 0.4.51 → **0.4.52**、`versionCode` 55 → **56**。

**恢复国内服旧直连端点 `llm_utils_chat`**，把 0.4.49 那次「旧端点已被上游废弃」的判断订正过来：4011 的真因是聊天请求漏发了 `X-Device-Id`。修复后拿回 1～1.5s、prompt ~35 token 的快路径；旧直连失败且尚未吐正文时自动回落 remote/v1。修复前备份标签 `pre-solo-restore-20261211`。

1. **根因：聊天头少了 `X-Device-Id`**（`TraeUpstream.kt`）：旧端点从未废弃。`solo()` 构造的聊天头根本没发 `X-Device-Id`（该头只出现在签到的 `ug()` 里），`function` 本来就是对的 `solo_work_remote`。上游规则只有一条 —— **`X-Device-Id` 必须存在、纯数字、数值 < 2^52（4,503,599,627,370,496）**；与是否注册/绑定、账号、版本头、`X-Machine-Id`、`function` 全无关。
   隔离实测（同账号 `deepseek-v4.1-flash` + `solo_work_remote`，每组重复采样）：原样聊天头（无该头）→ 4011 ×3；补 `X-Device-Id` → ✅ ×3（1.0～1.5s、prompt 34）；边界 `4499999999999999`（2^52−1）✅ / `4503599627370496`（2^52）❌；32 位 hex 指纹 ❌ ×3；15 位新随机号**第一次聊天就直接通**，不需要任何绑定。
   > 此前用 DSH 凭据（其 `device_id`/`machine_id` 是 32 位 hex 假指纹）做的 13+6 个变体诊断全部 4011，才得出「端点整体关闭、客户端无解」的误判。第三方实现 `dingminhua/dsh-connect-trae` 同端点 30 请求/10 并发全 OK，是推翻该结论的线索。
2. **每个账号用自己的设备号**：`X-Device-Id` 复用现成的 `deviceIdFor(uid)`（15 位、按 uid 派生、签到早已在用），不共用同一个号，也不借用电脑 Trae CN 的真实注册号。
3. **CN 旧直连优先、失败回落**（`chatStream`）：SG 仍只走 remote/v1。用 `guarded` 回调跟踪是否已出现 `"choices"` 帧 —— 还没吐正文才回落，已吐过就照实报错，避免把两路响应拼在一起。
4. **`soloChat` 补 `session_id`**：官方每次请求都带，缺了促销类模型（如 `minimax-m4`）恒回 2001。
5. **`streamSse` 不再写错误帧**：`error` 事件与 HTTP 错误只回调 `onResult`，写出去会污染网关缓冲、让回落失效；尾部 `[DONE]` 仅在已吐过正文时补。
6. **错误后立刻收工**：实测上游在 `event:error` 之后还会补一个 `event:done`，照读会把那个 done 帧也写给客户端 —— 既让上层误判「已吐过正文」而放弃回落，又把失败通道的帧混进最终响应（表现为 HTTP 200 + 空内容）。现在收到错误事件立即返回。
7. **自检**（`TraeUpstream.selfCheck`）：新增 4011 回归钉 —— 聊天头必须带 `X-Device-Id`、且数值 `< 2^52`。
8. **注释订正**：`TraeUpstream.kt` / `TraeIntlUpstream.kt` 里「旧端点已被服务端废弃」的误判注释改为「兜底」定位。

> 实测（模拟器走 App 网关）：非流式 1095ms / usage 35·16·51；流式 `[DONE]`=1141ms、连接同刻关闭（无 5 秒尾巴）；长回复 112 帧 116 字完整；旧直连 4001 的模型（`glm-4.7`）回落 remote/v1 正常应答（17.0s）；两边都不认的模型回 502 明确报错，不再是空 200。
> remote/v1 保留为兜底：它起云端沙箱固定 10～12s、prompt ~2.1 万 token，只在旧直连不可用时才会走到。

## [0.4.51] - 2026-12-10
`versionName` 0.4.50 → **0.4.51**、`versionCode` 54 → **55**。

聊天转发在 `done` 之后**提前收尾**，每请求省掉上游固定 5 秒空等。修复前备份标签 `pre-stream-tail-20261210`。

1. **上游 `done` 之后不关流**（`TraeIntlUpstream.kt`）：直连上游实测三轮（10 字提示词）时间线一致 ——
   云端沙箱冷启动 10～12s、模型推理仅 ~2s（上游 `timing_events` 自报
   `platform_first_token_timing=1363ms`、`gateway_server_processing_time=1556ms`）、
   `done` 之后**固定再空等 5.00s 才 EOF**，且 `done` 之后 0 个事件、`done` 本身不带 usage
   （usage 在更早的 `token_usage` 事件里）。原实现读到 `done` 只发 `[DONE]`，`while` 继续读到 EOF
   才返回，于是每条记录的 `ms` 都白含这 5 秒，**非流式客户端（`stream=false`）也要多等 5 秒**才拿到
   聚合结果。现在 `done` 时若已拿到 usage 就立刻 `return`（响应体由 `use {}` 关闭，连接当场释放）；
   usage 迟到（未观察到）则继续读到 EOF 兜底，不丢 token 数。
2. **自检**（`TraeIntlUpstream.selfCheck`）：新增两条 —— ① 正常路径（`token_usage` 先到）必须立刻停、
   `done` 之后的事件不能再下发；② usage 迟到时不能停，必须把 usage 收回来。

> 沙箱冷启动那 10～12s 是 remote/v1「solo agent」协议固有的，绕不开：实测复用 `chat_session_id` 无效
> （上游仍返回新 sid、仍起新沙箱）。要更快只能换非沙箱路径，未验证、未改。

## [0.4.50] - 2026-12-10
`versionName` 0.4.49 → **0.4.50**、`versionCode` 53 → **54**。

修复界面层三处「同一件事、两页各算各的，说法对不上」的显示缺陷。修复前备份标签 `pre-ui-fix-20261210`。

1. **签到状态解析不校验业务码**（`TraeUpstream.kt`）：上游鉴权失败时也回 **HTTP 200**，body 与
   「未开放签到」同形（实测失效 token：`{"checked_in":false,"code":1001,"enable":false,
   "message":"...not able to authenticate you..."}`）。`parseCheckin` 只读
   `checked_in/credits/enable`、不看 `code`，于是把"登录已失效"读成"该账号未开放签到"，
   还会被 `BatchCheckin` 持久化成上次批量结果 —— 概览页说「今日已签到」、账号页说
   「未开放签到」就是这么来的。现在 `code != 0` 一律返回 null（= 查不到状态），
   批量签到改记 `fail`（文案补上"或登录已失效"），`code` 缺失仍按 0 放行。
2. **账号页签到卡计数口径**（`BatchCheckin.kt` + `MainActivity.kt`）：① `doneToday` 原先直接数
   `last.results`、不看是不是今天跑的，几天前的结果也会写成「今天已签 N 个」；②「N 个待签」原先是
   `国服账号数 − 已签数`，把 `disabled`/`unsupported` 也算进去，未开放的号也显示「1 个待签」，
   还配一个点了必然失败的「一键签到全部账号」。现在收进 `BatchCheckin.todayStats()`：
   只认今天那一轮，待签只数真能签的（`fail` 仍算，可重试）。
3. **Token 剩余天数两页不一致**（`MainActivity.kt`）：概览页 `formatExp` 用 `"%.1f"` 四舍五入、
   账号页 `tokenShortLabel` 用整数除法，同一个 Token 剩 13.99 天时一边「剩 14.0 天」、
   一边「13天后到期」。现在两页共用 `tokenDaysLeft()`（向下取整，与 `expiryShort` 同一理由）。
4. **签到卡 `+0` 徽标**（`BatchCheckin.todayStats` + `MainActivity.kt`）：`+积分` 原来只要「今天已签 > 0」就显示，
   而数字只累加本轮 `ok` 的积分 —— 账号早已签过（`already`）时就显示一枚 `+0`，读起来像"今天领了 0 分"。
   现在 `todayStats` 多返回一个 `claimed`（只算本轮真领到的），为 0 时整枚 chip 不显示。
5. **记录页文案与时间**（`MainActivity.kt`）：汇总卡三个数字实际是 `UsageStore` 里的**全部记录**（跨天）口径，
   标签却写「今日 tokens」；列表是最近 30 条（跨天）却只打 `HH:mm:ss`，旧记录看着像今天的。
   按"只改文案不改口径"处理：「今日 tokens」→「累计 tokens」、「调用」→「累计调用」、
   列表标题「调用记录」→「最近调用（最新 30 条）」、跨天记录时间带日期（`MM-dd HH:mm`）、
   页脚不再声称「仅保留最近 N 条」（那其实是内存缓存条数）。
6. **自检**：`parseCheckin` 新增 `code=1001 → null` 断言；`todayStats` 新增五条口径断言
   （非今天不算已签、未开放不算待签、失败仍算待签、无账号全 0、已签不计入 `+积分`）。装机实测：账号页
   「今天已签 1 个 / 今日已签到」与概览页「今日已签到」一致，Token 两页都是 13 天，`+0` 徽标消失，
   记录页汇总卡改标「累计 tokens / 累计调用」。

## [0.4.49] - 2026-12-10
`versionName` 0.4.48 → **0.4.49**、`versionCode` 52 → **53**。

**国内服聊天上游迁移到 remote/v1 新协议**。旧 `llm_utils_chat` 于 2026-12-10 被服务端废弃
（统一 4011 限流拒绝，与账号/设备/IP/并发无关；同账号对照实测：旧协议 0.3s 4011、
新协议完整出字，官方客户端已走新协议）。迁移前备份标签 `pre-remote-v1-20261210`。

1. **协议复用**（`TraeIntlUpstream.kt`）：区域差异收敛进 `Cfg`（host / region 头 /
   agent_type / scope / app_version / 历史拍平开关），CN 复用国际服「建会话 → commit →
   订阅 events」三段式；`TraeUpstream.chatStream` 的 CN 分支委托新协议，不再单 POST 旧端点。
2. **多轮历史**：新协议不接收 messages（塞 `content` 实测 400/不生成），CN 把全量历史
   拍平进 query 文本并带角色标记（实测能据历史正确回答）；单条 user 原样透传不加包装。
3. **harness 工具过滤**：云端工作区内部工具（`EnvironmentSetup` / `finish`）不透传成
   tool_calls（否则 OpenAI 客户端会执行不存在的工具）；`finish` 的 `params.summary`
   在 thought 为空时兜底正文。
4. **死代码删除**（`TraeUpstream.kt`）：旧协议的 `streamSse` / `SseState` / `stripSoloTools` /
   `EP_CHAT` 删除。模型表 / 额度 / 签到不动——旧模型表端点带 SOLO 头实测仍活（200 全表）。
5. **自检**：新增历史拍平、harness 过滤、区域会话隔离断言，全部通过；网关端到端实测
   多轮历史正确接上（流式出字 + reasoning + usage + [DONE]）。

## [0.4.48] - 2026-11-27
`versionName` 0.4.44 → **0.4.48**、`versionCode` 48 → **52**（按需求跳过 0.4.45–0.4.47）。

修复同页刷新时**顶部闪一帧再跳回原位置**的问题。

1. **原因**：上一版把 `scrollTo` 放到 `addView` 之后的 `post` 里；新页挂上后会先用
   `scrollY=0` 绘制一帧，下一帧才滚回原位，看起来就是"闪一下 / 跳一下"。
2. **改法**：同页刷新时新页先以 `alpha=0` 垫在旧页上面，旧页**暂不摘除**；在
   `OnPreDraw` 第一次绘制前把新页滚到原 `scrollY`，再显形并摘掉旧页。整个切换期间
   屏幕上始终是旧页或已定位的新页，不会露出页首。
3. **范围不变**：普通切 Tab / 进二级页 / 从二级页返回不带 `pendingScrollY`，仍走原来的
   入场逻辑并从页首开始；只有 `redraw()` / `renderKeepingScroll()` 走保位路径。
4. **验收补修（`MainActivity.kt`）**：账号卡手动「刷新」现在把完整 `Usage` 写入读数表，
   再用同页保位重绘同步余额、7 天临期合计和最早一笔倒计时；原来只改 `accountBalance`，
   账号页既看不到新大数字，临期块也只能等后台轮询。冷启动首帧会读该账号已有的磁盘余额，
   不再出现列表有积分、当前账号却显示「—」的不一致；后续仍走真实刷新。
5. **积分包额度回退（`TraeUpstream.kt`）**：`product_extra` 节点存在但缺少
   `credits_limit` 时，继续回退到基础 `quota`，避免漏算有剩余的临期积分包。

## [0.4.44] - 2026-11-27
`versionName` 0.4.43 → **0.4.44**、`versionCode` 47 → **48**。

本版汇总上一版尚未发布的「积分到期 / 临期优先主动换号 / 紧凑设置」，并修复**设置或切换开关后页面弹回顶部**。

### 修复

1. **滚动位置**：`redraw()` 重建当前页前记录 `ScrollView.scrollY`；恢复逻辑从 `render()` 挪到
   `swapContent()`，Tab 页、账号设置 / 保活 / 详情二级页都走同一条路径。原先只有 `render()`
   消费 `pendingScrollY`，`openSub()` 不恢复，所以改临期窗口、冷却、阈值、开关、显示 API Key、
   清空记录、导入账号、Token 续期等入口都会弹回页首。
2. **导航不误伤**：普通切 Tab、从二级页返回不带 `pendingScrollY`，仍从页首开始；只有同页刷新
   （`redraw()` / `renderKeepingScroll()`）恢复位置。
3. **代次保护**：恢复滚动前比对 `pageGeneration`，快速连点触发多次重建时，旧页的恢复任务不会
   滚到新页上。内容变矮（如关闭「临期优先」隐藏四行）时 `scrollTo` 自动夹到新的最大滚动值。

## [0.4.43] - 2026-11-26
`versionName` 0.4.42 → **0.4.43**、`versionCode` 46 → **47**。

内置更新提醒（方案 C：**只检查 + 跳转**，不下载、不安装）。

### 新增

1. **检查更新**（关于 → 应用说明卡片内）：点一下立即请求 GitHub Releases；有新版弹窗、
   无新版 toast、失败给 QQ 群兜底提示。启动 3 秒后也会自动检查一次（失败静默）。
2. **更新弹窗**：显示「当前 → 最新」+ Release 说明（去掉 Markdown 标题行、最多 3 条）；
   「去 GitHub 更新」打开 Release 页（APK 挂在资产里），「加群下载」跳 QQ 群 1129963841
   （没装 QQ 时复制群号 + toast）；「暂不更新」只关本次（下次启动仍提示），
   「不再提示（仅跳过此版本）」记版本号，出现更高版本继续提示。底部附 Star 提示。
3. **`UpdateChecker.kt`**：GitHub API 5 秒超时；版本按段比较（`0.4.100 > 0.4.42`），
   启动期 `selfCheck` 断言比较逻辑；跳过版本存 `update_skipped_versions`（StringSet）。

### 清单

- `AndroidManifest.xml` 新增 `<queries>`（`https` / `mqqapi` / `mqq`）：Android 11+ 包可见性，
  不加会让部分 ROM 拒绝隐式跳转（表现是「点了没反应」）。
- **没有**新增 `REQUEST_INSTALL_PACKAGES` / FileProvider：本方案不在应用内装 APK。

### 踩坑

- 自动检查与手动点击可能前后脚各弹一次，两个窗叠着时点「暂不更新」只关掉上面那个，
  看起来像按钮失灵 —— 加了 `updateDialog` 判重。
- 「不再提示（仅跳过此版本）」在等宽两按钮里会折行：降字号 + 加大权重后单行显示。

### 追加（同版本）：积分到期感知

功能 1（优先花快过期的额度）+ 功能 2（显示哪个账号快到期）。字段来自
`/trae/api/v2/pay/ide_user_ent_usage` 的 **`user_entitlement_pack_list`**（2026-11-26 真账号
dump 过 33 个包，逐包剩余相加正好等于 `total_balance` = 3554.94，与 `total_amount − consumed_amount`
同一个数，所以余额算法不动）。

**逐包字段**（`entitlement_base_info` 下）：`end_time`（**秒**）、`quota.credits_limit` / 
`product_extra.package_extra.quota.credits_limit`（两级回退）、`available_endpoint`（0=通用桶、
1=Work 桶）、`usage.credits_amount`（该包已用）。

1. **`TraeUpstream.fetchUsageDetail()`**：新增 `Usage(balance, expiresAt, expiringSoon, soonestAmount)`；
   `fetchUsage()` 保留原签名转调它，所有旧调用点不用改。只用「剩余 > 0 且 `available_endpoint=0`」
   的包算到期 —— 已用完的签到包到期日往往最早，算进去会把"最早到期"指到 0 额度。
2. **`CreditMonitor.pickTarget()`**：换号**触发条件不变**（仍是余额 ≤ 阈值），只把"换给谁"
   从「余额最高」改成「有到期信息 → 到期最早 → 余额多 → uid 兜底」。到期未知的排最后。
3. **保存与展示**：`balances_json` 每条多存 `x`（最早到期 ms）/ `e`（窗口内额度）/ `s`（最早
   那一笔的剩余），老数据缺省按 0 读回，不报错。口径写死为 **7 天内到期**（`EXPIRY_WINDOW_MS`），
   只统计「还有剩余 + `available_endpoint=0`」的包。展示：
   - 当前账号卡在**「可用积分」下面**两行 —— `7 天内临期 683 积分` /
     `其中 283 积分最早于 3天6小时44分后到期`；≤24 小时整块转红。只给倒计时，不写具体日期。
   - 列表行第二行简化成 `临期 900 积分 · 2天1时`（不再重复卡片的长句；`warning`/`error` 配色，
     `ListRow` 新增 `expiry` 参数）。
   - 详情页「积分到期」一行，值按语义断三行：`7 天内临期 683 积分` / `其中 283 积分` /
     `最早于 3天6小时44分后到期`（value 列只有 582px，整句会折行）。
   - 页头副标题在自动换号 + 临期优先都开启时补「临期优先」。原「到期」改名「**Token 到期**」，
     避免两个"到期"并排被误读。
   - 列表排序新增「**积分临期**」：按最早到期时间升序，最近过期的排最上面；没有到期读数
     （从未刷新 / 上游没给 end_time）的排最后，且保持原有相对顺序（`orderedSwitchable`
     用 `compareBy`，未知按 `Long.MAX_VALUE`）。
   余额读数超过 30 分钟的括注改成「（41 分钟前更新）」——只写「（41 分钟前）」会被读成账号事件。
4. **自检**：`pickTarget` 加了 6 条断言（余额不高于阈值不得入选 / 到期早的优先 / 未知不压过已知 /
   都未知比余额 / 全平按 uid 定序）。

### 追加（同版本）：临期优先主动换号

原来只有「余额 ≤ 阈值」会触发换号，到期临近本身叫不醒换号逻辑。现在加了第二条触发：
**别的账号有积分快到期时，主动切过去先花掉**；余额不足仍走原路径，两者互斥。

1. **触发**（全部满足）：候选可用（非当前 / 区域支持 / 未降级 / token 未过期）；最早到期在
   `expiry_window_hours`（默认 **48 小时**）内；最早那一笔剩余 ≥ `expiry_min_amount`
   （默认 **100 积分**）；候选余额 > 阈值；候选到期**早于当前**至少 15 分钟；当前账号到期时间
   已知；距上次临期切换 ≥ `expiry_switch_cooldown_min`（默认 **15 分钟**）；用户手动选号后
   `manual_switch_guard_min`（默认 **30 分钟**）内不主动切。
2. **选谁**：严格 EDF —— 到期最早 → 最早一笔剩余多 → 余额多 → uid。不做 12 小时滞回
   （到期时间固定，EDF 本身不会来回切），防抖只靠冷却。
3. **数据**：每 30 分钟扫一轮其它账号（token 过期的跳过，不在扫描里续期）；临期候选只认
   2 小时内的读数，扫描失败 / 过期就不切。当前账号到期未知时**不主动切**（无法证明它更晚）。
4. **落笔**：与低余额换号共用 `commitSwitch`；低余额会把旧账号降级 10 分钟，临期切换**不降级**
   （旧账号只是让位，后面还要按到期顺序回来）。`Switch` 增加 `reason`（`LOW_BALANCE` /
   `EXPIRY_SOON`），toast 文案随原因变化。
5. **设置页**：新增「临期优先」开关 + 4 个可调项（窗口 1/2/3/7 天、最少积分、冷却
   5–60 分钟、手动保护 关闭/30/60/120 分钟），默认 2 天 / 100 / 15 分钟 / 30 分钟；
   4 个参数收成 2×2 紧凑格（整格可点），开关副标题压成一行，点「修改」的弹窗顶部带用途说明。
   「恢复默认」一键回默认。prefs：`expiry_first_enabled`、`expiry_window_hours`、
   `expiry_min_amount`、`expiry_switch_cooldown_min`、`manual_switch_guard_min`。
6. **自检**：`pickExpiryTarget` 增 8 条断言（当前到期未知不切 / 窗口 / 最低额度 / 余额阈值 /
   更晚到期不切 / EDF 顺序 / 15 分钟 epsilon / 全平按 uid）。

### 踩坑（积分到期）

- `end_time` 是**秒**（1796054399 = 2026-11-30）。当毫秒读会落到 1970，"最早到期"永远是假日期。
- 窗口必须是 **7 天**不是 3 天：签到包一天一个、到期日从 11-27 一路排到 12-27，只看 3 天会把
  "再过 5 天就作废"判成没风险。
- "没读到到期时间" ≠ "没有要过期的额度"：详情页一律写「—」，不写 0 / "无"。

## [0.4.42] - 2026-11-16
`versionName` 0.4.41 → **0.4.42**、`versionCode` 45 → **46**。

多账号管理 UI 重构 + 存储事务一致性加固。

### UI（新）

1. **当前账号区**：顶部单独展示，不进下方列表；右侧新增「⋯」菜单（详情/置顶/重命名/单独签到/删除，
   无「切换」与上下移）。副标题改「共 N 个 · 当前 X」。
2. **搜索**：按昵称/UID 过滤，与分类联动。
3. **分类 Tab**：计数**排除当前账号**（先 filter 再按区域计数，不是简单减 1）。
4. **排序**：最近使用 / 添加时间 / 自定义顺序，存 `account_sort_mode`；置顶恒在最前；
   未知时间（0）排后并保持原数组相对顺序（稳定排序，不伪造历史）。
5. **上下移**：只在「自定义顺序 + 全部分类 + 无搜索词」时提供；在**可见序列**里定位相邻项再
   交换底层位置，隐藏的当前账号不会让移动失效。
6. **行菜单**：查看详情 / 置顶 / 重命名 / 单独签到 / 删除（+ 上下移）。点行直接切换（国际服保留确认弹窗）。
7. **列表末尾「＋ 添加账号」**：走原登录流程。
8. **整页统一滚动**：去掉卡片内 `NestedListScroll`，消除嵌套滚动与键盘冲突。
9. **存储异常警示条**：可关闭，关闭只影响显示；新一次失败会重新出现。
10. **局部操作保持滚动位置**：置顶/重命名/移动后不再弹回顶部。

### 数据层（加固）

1. `AccountMeta` 新增 `createdAt` / `lastUsedAt` / `pinned`（默认 0/0/false，旧数据不伪造时间）。
2. **`mutateIndex` 事务原语**：health 闸门 + 读-改-写 + 额外键，同一 `indexLock` 区间，
   单次 `commit`。索引、Token 密文、`KEY_ACTIVE` 一次原子提交。
3. **StoreHealth**：`commit()` 失败 → `PERSISTENCE_UNCERTAIN`，**进程内单向不可逆**（不靠
   "下次成功"复位）；异常期间暂停一切账号/Token/active 写入（`PersistenceLocked`），
   读取与转发仍可用。
4. **Token CAS**：续期用 `loadActiveSession` 一次取「uid+meta+双密文」，写回时锁内比对密文，
   不一致即 `CasConflict` 丢弃 —— 解决"续期完成覆盖刚登录的新 token"。
5. **登录/续期拆分**：`saveLogin`（允许新增，登录即激活，原语义保留）/ `saveRenewal`（仅更新已存在）。
6. **`switchTo` / `markAccountUsed` 分离**：自动换号与故障转移不再污染"最近使用"。
7. **`loadActiveSession`**：active 无效时锁内原子修复并 `commit`，失败返回 `PersistFailed`；
   存储异常时返回 `PersistenceLocked`，不把未持久化的候选当成当前账号。
8. **`snapshot()`**：只读、不写盘，返回 `keyActiveUid` / `suggestedActiveUid` / `activeRepairPending`。
9. **`publishRegionIfActive`**：锁内校验 active 一致才发布区域，旧线程不会覆盖新账号的区。
10. **续期显式传 `cred.region`**：不再靠 `TraeRegion.current` 全局副作用选 OAuth host。
11. `exportJson` 导出 3 个新字段（用原数组顺序）；`importJson` 缺失字段按规则兜底
    （`createdAt=now` / `lastUsedAt=0` / `pinned=false`），已有账号三字段与位置全保留；
    `KEY_ACTIVE` 决策改为**锁内基于最新状态**（不再用文件值覆盖用户当前选择）。
12. `repairMislabeledRegions` 移出 UI 读路径，异常时不写盘。
13. 轻量并发缺陷顺带修复：`remove` 无锁、`updateMeta` 的"判断存在/写回"窗口（会复活已删账号）。

### 验证（真机，非代码审阅）

- 账号页 10 个账号正常渲染，无崩溃。
- 点行切换（玖念 ⇄ 林深见鹿）：toast + 顶部卡 + 副标题同步更新。
- 置顶：林深见鹿置顶后排到首位，副标题显示「置顶」，滚动位置保持。
- 下移一位：阿泽/林深见鹿顺序互换，重装后仍保持。
- 分类筛选：国际服 5 / 国服 4（排除当前账号），筛选后菜单无上下移。
- 搜索 "momo" + 国际服筛选：只剩 momo.zhang。
- 当前账号「⋯」：5 项，无上下移、无切换。

### 未覆盖（backlog）

- 导出/导入的端到端回归（自定义顺序 → 导出 → 清空 → 导入）**未在真机执行**。
- 删除/重命名的真机点击路径**未逐项执行**（代码路径已编译通过，走同一 `mutateIndex`）。
- Token CAS 的并发用例（N1–N3）**未构造并发环境验证**。
- `TraeRegion.current` 彻底移除（本次只做到"不作为续期/转发的权威来源"）。

## [0.4.41] - 2026-11-15
`versionName` 0.4.40 → **0.4.41**、`versionCode` 44 → **45**。

### Changed

**账号列表恢复卡片内滚动**（设计要求 `.scroll-list` 限高 4.3 行）。0.4.40 为了让列表
能滚，把内层 ScrollView 整个去掉了，导致 10 个账号把整页撑得很长。现在加回限高，
并用新增的 `NestedListScroll`（`MainActivity.kt` 文件末尾）解决嵌套滚动的触摸仲裁。

### 关键技术点

嵌套 `ScrollView` 里，外层会在竖直滑动时 `onInterceptTouchEvent` 抢走事件，内层收不到
MOVE。**用 `setOnTouchListener` 无效**——实测日志为空，因为外层在更早阶段就 intercept 了，
listener 根本不会被调用。

`NestedListScroll` 覆写 `onInterceptTouchEvent`（事件必经阶段），按"当前滑动方向上内层
还能不能滚"动态 `requestDisallowInterceptTouchEvent`：
- 内层还能朝该方向滚 → disallow，事件留在内层；
- 内层已到边界 → 放行，继续滑带动整页。

实测：卡片内可从「玖念」滚到「Nobody_404」，期间签到卡 / 账号设置位置完全不动；
滚到边界后不粘手。

## [0.4.40] - 2026-11-15
`versionName` 0.4.39 → **0.4.40**、`versionCode` 43 → **44**。

### Fixed（原有 bug，同样是账号变多后暴露）

**账号列表滚不动**（`MainActivity.accountListSection`）。列表卡里套了内层 `ScrollView`
限高 4.5 行，但整页本身已经是 `scroll {}`（外层 ScrollView）——**嵌套 ScrollView 时
触摸事件被外层 intercept 掉**，内层永远滚不动。账号 1~4 个时内层不需要滚动所以看不出来，
10 个账号立刻暴露（第 5 个起看不到，也无法滑出）。

现在去掉内层 ScrollView 与限高，列表全展开由**外层整页滚动**承担：行为一致、零嵌套冲突。
代价是页面变长（10 个账号约 +520dp），但筛选（国服/国际服 各 5 个）能把列表缩回 260dp。

## [0.4.39] - 2026-11-15
`versionName` 0.4.38 → **0.4.39**、`versionCode` 42 → **43**。

### Fixed（原有 bug，账号变多后暴露）

1. **账号列表筛选点了不生效**（`MainActivity.accountListSection`）。旧代码在 `filterRow`
   的 build lambda 里**另建了一个空 `LinearLayout` 当 `listHost`**，`applyFilter` 闭包
   捕获的是它；而真实列表是外层另一个 `listHost`。于是「国服 / 国际服」筛选永远作用在
   空视图上，等于没过滤——账号少（1~3 个）时看不出来，10 个账号立刻暴露。
   现在 chips、listHost 都在同一作用域先建好，筛选逻辑抽成 `applyAccountFilter()`，
   去掉原来 `host.tag` 存 Pair 再取出来调那套绕弯写法。

### Test Data（设备侧，不入库）

- 注入 9 个测试账号：4 个假国服（林深见鹿 / 阿泽 / 陈默 / 老周）+ 5 个假国际服
  （Kai_Wu / momo.zhang / YukiTanaka / dev_relay / Nobody_404），加上原有真实账号
  「玖念」共 10 个（国服 5 / 国际服 5）。
- 国际服假账号 uid 必须是 **19 位数字**——`TraeAuthStore.inferRegionFromUid` 的判据是
  `位数 >= 19 → SG`，否则 `repairMislabeledRegions` 会把 sg 强制改回 cn。
- 到期时间覆盖四种状态：+180 天 / +30 天 / +2 天（触发「Token 将到期」）/ 0（到期未知）。

## [0.4.38] - 2026-11-15
`versionName` 0.4.37 → **0.4.38**、`versionCode` 41 → **42**。

模型列表精简 + 详情展开卡。

### Changed

1. **副标题精简**（`MainActivity.buildModelRows`）：只留「id · 上下文K」，去掉「思考」
   「多模态」——之前拼太多导致一行被 `ellipsize` 截断成省略号（用户截图反馈）。
   能力信息下沉到详情卡。
2. **详情展开卡**（`toggleModelDetail` / `buildModelDetailCard`）：点模型行在下方展开
   一张卡，显示倍率（含原价 + 补贴折数）、上下文、多模态、思考；再点收起。
   展开/收起用 `animate()` 淡入淡出（140/180ms）。
3. **折扣文案修正**：`discount` 是百分比（50 = 50%），折数 = /10（「补贴 5 折」
   而非「补贴 50 折」）。

## [0.4.37] - 2026-11-15
`versionName` 0.4.36 → **0.4.37**、`versionCode` 40 → **41**。

模型倍率 chip（核心价值：用户终于能看到模型贵贱）。

### Added

1. **倍率解析**（`TraeUpstream.parseModels`）：倍率埋在 `display_contact_config`
   （JSON **字符串**）里，解两层——`consumption_rate.data.rate`（当前倍率）、
   `activity_discount.data.current.before_consumption_rate`（原价）、
   `.discount`（折扣百分比）。同时从同一处解析 `multimodal.enable` / `reasoning.enable`。
   实测 dump 确认字段路径（Seed-2.1-Turbo 原价 0.4、补贴 5 折、当前 0.2、会员 0.1）。
2. **倍率 chip 上列表**（`MainActivity.buildModelRows`）：每行传真实 `rate`，
   复用已有的 `RateChip`（≤0.2 绿 / 0.2~0.8 灰 / >0.8 黄）。之前 `rate` 一直传 null，
   chip 从没显示过。
3. **副标题去「付费」**：改显示真实能力标记「思考」「多模态」，贵贱交给倍率 chip 表达。

### 修正上一版错误

0.4.36 的 CHANGELOG 写「倍率 SOLO 端点没有、只能硬编码」——**错的**。倍率确实在
`get_detail_param` 返回里，只是埋在 `display_contact_config` 字符串的第二层 JSON，
当时只 dump 了顶层字段没展开它。本版纠正。

## [0.4.36] - 2026-11-15
`versionName` 0.4.35 → **0.4.36**、`versionCode` 39 → **40**。

模型详情字段增强（对齐 trae2api-hub 的模型目录思路，但按 SOLO 端点实测字段落地）。

### Changed

1. **上下文改为真实值**（`TraeUpstream.parseModels`）：优先取 `context_window_tokens.dev`
   （上游真实上下文窗口），回落 `model_detail_list[0].max_input_tokens`，再回落 131072。
   实测：Seed-2.1 显示 256K、GLM-5.3 显示 200K——之前 `max_input_tokens` 对多数模型
   是缺省值 65536，会误导。
2. **思考标记**：解析 `reasoning_effort_config.support_thinking`，副标题追加「思考」。
3. **付费档标记**：解析 `display_config.fee_model_level`（≥2 为付费），副标题追加「付费」。

### 未做（实证后排除）

- **倍率数值**：SOLO 端点 `get_detail_param` **不返回**倍率（那个仓库的
  `features.consumption_rate.data.rate` 来自官方桌面 SQLite 缓存，不是 HTTP 接口）。
  实测 dump 确认本端点只有 `fee_model_level`（档位，非倍率数字）、`context_window_tokens`、
  `reasoning_effort_config`。不硬编码猜测倍率。
- **「仅 App」三态**：现有 `isChatModel` 已严格过滤"能聊天的才进表"，比那个仓库的
  「可用/仅 App/不可用」三态更严（我们直接不展示不可用项），无需额外加态。

## [0.4.35] - 2026-11-15
`versionName` 0.4.34 → **0.4.35**、`versionCode` 38 → **39**。

动效强度上调（上版太轻，用户"试不出来"）。

### Changed

1. **切页过渡重写**（`animatePageEnter`）：从对 col 子卡片做 stagger 改为对 `contentHost`
   稳定容器做整页淡入 + 上移。之前对子视图做动画有**时序 bug**——子视图 `addView` 后
   还没 attach/measure，位移起点被首帧 layout 覆盖，动画等于没跑（logcat 已定位）。
   现在位移 24dp + 280ms，肉眼可感。
2. **按钮按压加强**：0.97 → **0.92** 缩放 + 2dp 下沉（之前 0.97 对 44dp 按钮只有 ~1dp
   变化，快速 tap 时看不出）。
3. **列表行按压加强**：0.985 → **0.95**。

### 根因记录

- E1（logcat）：`enter: alpha=0.0 ty=72.0` → `post-run: alpha=0.0 ty=72.0` → `animate()`。
  证明动画代码在跑，之前"试不出来"是**幅度太小 + 子视图时序 bug** 叠加，
  不是动画没执行。

## [0.4.34] - 2026-11-15
`versionName` 0.4.33 → **0.4.34**、`versionCode` 37 → **38**。

动效补全 + 主题切换去提示。

### Added

1. **卡片错峰入场**（`MainActivity.animatePageEnter`）：整页淡入的同时，内容列的直接
   子卡片从上到下依次错峰淡入 + 上移 8dp（每张 40ms 起步、90ms 时长），首屏有层次感。
2. **悬浮球展开弹性**（`FloatingTag.expand`）：卡片从 0.82 放大到 1 + 淡入，
   `OvershootInterpolator(1.6)` 带一点回弹。收起不做反向动画——收起是高频快速操作。

### Changed

3. **主题切换去掉提示**（`MainActivity.switchMode`）：删掉 `toast("亮暗模式：…")`。
   切换立即生效 + recreate 重建，本来就有即时视觉反馈，再弹 toast 是冗余噪音。

### 未改（说明）

- **胶囊导航指示器**未加回弹：`CapsuleNavBar.select` 已有位移 + ease-out 动画，代码注释
  明确记录"回弹是噪音"（unslop 审计第 19 条），保持既有克制，不机械加动效。

## [0.4.33] - 2026-11-15
`versionName` 0.4.32 → **0.4.33**、`versionCode` 36 → **37**。

组件间动效（克制、不喧宾夺主，覆盖高频交互）。

### Added

1. **切页过渡**（`MainActivity.animatePageEnter`）：`render()`/`openSub()` 重建内容后，
   新页面淡入 + 从下方 8dp 滑到原位，180ms + Decelerate 缓动。首个 Tab 首帧也走这里，
   首屏带一点进入感。用 `ViewPropertyAnimator`（值只写一次，系统统一插值）。
2. **按钮按压反馈**（`glassButton`）：按下微缩到 0.97（90ms），抬起回弹（120ms）。
   全局按钮唯一出口，一处改动覆盖所有主/次/危险按钮。禁用态不加。
3. **列表行按压反馈**（`ListRow.account`）：按下微缩到 0.985（80ms）回弹。
   幅度比按钮更小——行高只有 50dp，缩放大了会抖。

## [0.4.32] - 2026-11-15
`versionName` 0.4.31 → **0.4.32**、`versionCode` 35 → **36**。

账号页 P1 收尾（信息架构方案落地）。

### Changed

1. **登录说明折叠重写**（`accountPage` 空态登录卡）。原来 4 步说明是常驻文字墙，
   改成一行「如何登录？」文字链，点击展开/收起（展开后变「收起说明」）。
   不展开时登录卡只剩 3 个按钮，首启不再被说明文字糊一脸。
2. **详情页「单独签到」去 toast 死胡同**。原来点它只弹一句「请到账号页操作」——
   放了个不能用的按钮等于骗用户。现在真执行：`BatchCheckin` 新增 `runOne(ctx, uid)`
   复用私有 `checkinOne`（不另起一套签到实现），后台线程跑，结果按
   ok/already/disabled/fail 分别 toast，并原地刷新。

## [0.4.31] - 2026-11-15
`versionName` 0.4.30 → **0.4.31**、`versionCode` 34 → **35**。

### Fixed（核心功能缺口）

1. **账号导入在未登录时不可见**（`MainActivity.accountPage` 空态）。此前「从文件导入」
   入口只在「账号设置」二级页，而设置入口又只在已登录态显示——未登录用户只能走链接
   登录，无法导入备份文件。现在空态卡的「立即登录」旁并列一个「从文件导入」按钮，
   两路入口（登录 / 导入）未登录时都可见。

## [0.4.30] - 2026-11-15
`versionName` 0.4.29 → **0.4.30**、`versionCode` 33 → **34**。

账号页 P0 信息架构重整（此前一轮的「说方案不执行」落地）。

### Changed

1. **删掉首卡「国服总积分」块**：与「当前账号积分」两个大数字打架，多账号下分不清。
   首卡只留「可用积分」（当前账号），总积分信息由账号列表区承载。
2. **签到卡上提**：从列表之后移到首卡正下方，形成「谁 + 多少钱 + 领钱」的黄金三角。
3. **设置入口沉底**：从首屏独立玻璃卡降为列表之后的文字链，首屏让位给核心信息。
4. **状态 chip 按真实状态变色**：Token 3 天内到期 → 「Token 将到期」黄 chip（warning），
   正常 → 「在线」绿 chip。原来恒绿，用户看不出账号快过期了。

### Removed

- `chipScope()` 死代码（「不含国际服」chip 随国服总积分块一起删）。

## [0.4.29] - 2026-11-15
`versionName` 0.4.28 → **0.4.29**、`versionCode` 32 → **33**。

### Fixed

1. **悬浮卡展开后标题前的圆点删除、两行文字左对齐**（`FloatingTag`）。之前标题行是
   「● + 文字」、第二行「打开应用」又居中，视觉不一致。现在：
   - 标题行去掉圆点，只留文字；
   - 「打开应用」从居中改回左对齐，与标题首字同列；
   - 状态色（绿/蓝/红）直接上到标题文字本身（`applyState` 里 `titleText.setTextColor(c)`），
     状态语义不丢。删除 `titleDot` 字段及其全部引用。

## [0.4.28] - 2026-11-15
`versionName` 0.4.27 → **0.4.28**、`versionCode` 31 → **32**。

### Fixed

1. **悬浮卡「打开应用」靠左 + 带箭头**（`FloatingTag`）：改成单行 TextView 居中、去掉
   `›` 箭头。关键在给 TextView 传 `MATCH_PARENT` 宽度——`WRAP_CONTENT` 时 `gravity=CENTER`
   只在文字自身宽度内生效，等于没居中。
   实测：文字中心 x=853，卡片中心 x=854，偏差 **1px**（光栅化取整，即精确居中）。

## [0.4.27] - 2026-11-15
`versionName` 0.4.26 → **0.4.27**、`versionCode` 30 → **31**。

悬浮球三处交互问题（用户截图反馈）。

### Fixed

1. **折叠态触摸区过大**：`TOUCH_DP` 48 → **18dp**，与圆点同大（用户要求"触碰=原点"）。
   之前 48dp 透明区在视觉外多占一圈，贴屏时挡住旁边按钮。代价是点选要更准。
2. **展开态拖动会自动缩小**：`handleTouch` 的 MOVE 分支原本先调 `collapseForDrag()` 把
   卡片收成圆点再拖。现在拖动**只移动、不改形态**——展开就带着卡片挪，收起就挪圆点；
   只有单击（`dragged == false`）才切换形态。
3. **展开卡右侧空白**：状态文案按实测宽度走会触发 MuMu 上窗口触摸区整块失效
   （`InputManager-JNI: Input channel disposed`，点不动、拖不动），只能保留 150dp 固定宽。
   改为内容布局消化空白——「打开应用」行改成两端对齐（文字靠左 + `›` 箭头钉右缘），
   右侧不再是豁口。

### 实现说明

窗口尺寸/位置变化统一走 `updateLayout`：每次传**新建的** `LayoutParams` 实例调
`updateViewLayout`。复用同一实例时 WindowManager 认为"没变化"、触摸区不重算；而
remove+add 会打断输入通道。新建实例是两者之间唯一稳的路子。

实测（MuMu）：折叠态 54×54px，展开态 450×186px（150dp×62dp）；展开态向右下拖
300px 后仍是展开卡片，未缩小。

## [0.4.26] - 2026-11-15
`versionName` 0.4.25 → **0.4.26**、`versionCode` 29 → **30**。

### Fixed

1. **悬浮卡展开后下方一大块空白**（`FloatingTag`）。窗口高度 `CARD_H_DP` 写死 80dp，
   两行内容实际只有约 57dp，多出来的全堆在底部。改成 **62dp**，并给卡片
   `gravity=CENTER_VERTICAL`，剩余几 dp 均分到上下。
2. **悬浮卡两行左边缘不齐**。第一行是「● + 6dp 间距 + 文字」，第二行没有缩进，
   于是「打开应用」比「网关运行中」左出一截。圆点固定 8dp 宽、第二行改用 14dp（8+6）
   左内边距，两行首字落在同一条竖线上（放大截图确认：均为 x≈160@2x）。
3. **大字体下服务地址卡错位**（`overviewPage`）。标签列宽写死 40dp，系统字体 1.3 倍时
   「局域网」被挤成「局域」+「网」两行，地址也跟着断行。改成
   `40 * fontScale`（上限 64dp）+ `maxLines=1`；地址本身仍单行 ellipsize。
4. **悬浮卡窗口高度不随字体缩放**：`cardHeightPx()` = `62dp * density * fontScale`
   （fontScale 夹在 1.0~1.8）。否则用户把字体调大后第二行会被窗口裁掉。
   实测 1.3 倍字体下窗口高度 186px → 241px，两行完整。

## [0.4.25] - 2026-11-15
`versionName` 0.4.24 → **0.4.25**、`versionCode` 28 → **29**。

### Fixed

1. **行内小按钮的文字贴右边缘**（`MainActivity.glassButton`）。内边距写的是
   `setPadding(left, 0, right = 0, 0)` —— 右 padding 恒为 0。对撑满宽的 block 按钮没影响
   （宽度固定、`gravity=CENTER`），但 `WRAP_CONTENT` 的小按钮（服务地址那两个「复制」）
   会把文字顶到最右侧，看着不在按钮中间。改成左右对称：行内 14dp、block 18dp。
   **实测**：按钮中心 x=896、文字中心 x=896，偏移 **-0.5px**（光栅化取整，即完全居中）。
   注意 `confirmDialog` 里那两个按钮是靠 `weighted()` 定宽的，不受影响。

## [0.4.24] - 2026-11-15
`versionName` 0.4.23 → **0.4.24**、`versionCode` 27 → **28**。

界面细节修整（用户逐屏截图反馈）。

### Fixed

1. **进记录页会闪一下"满格进度条"**（`MainActivity.shareBar`）。分模型条的填充块初始
   `LayoutParams` 写的是 `WRAP_CONTENT` —— 在 `FrameLayout` 里 `WRAP_CONTENT` 的子 View 会走
   `View.getDefaultSize(AT_MOST)` → **返回 specSize，也就是撑满整行**。于是每次进页面都先画
   一条满格彩条，`post` 里再改成真实长度。改成初始宽度 0（真实值由post 落地），并加了
   "宽度为 0 时再等一帧"的兜底（`post` 可能赶在 layout 之前跑，那时算出 0 会让条永远是 6dp）。

2. **概览页「登录 / 切换 Trae 账号」按钮删除**：登录入口只保留账号页（概览页底部那块
   实心橙色按钮与账号页完全重复）。

3. **服务地址卡过高 + 地址文字像错位**（`overviewPage`）。原因：复制按钮复用的是 44dp
   高的 `ghostBtn`，两段地址各被撑成 44dp 行，地址文字居中悬在按钮中间；「本机使用」
   还单独占一整行标题。现在改成每段一行——`本机 / 局域网` 标签（40dp 定宽）+ 地址 +
   30dp 小复制按钮，说明压到一行。卡片高度从约 350dp 降到约 170dp。
   → `glassButton` / `ghostBtn` 增加 `heightDp`、`textSize` 参数（默认仍是 44dp / 14sp，
   其它调用点行为不变）。

4. **保活页两处解释性尾句删除**（`KeepAlive.kt:163/185`）：
   `—— 这是真机上最致命的一项。`、`—— 这是 vivo 息屏冻网的治本解。`
   事实仍保留在前半句里，破折号后半句只是语气强调，删掉后每项说明都能在一行内读完。

### 未动

账号页按用户要求保持原样，后续整体改版另开一轮。

## [0.4.23] - 2026-11-15
`versionName` 0.4.22 → **0.4.23**、`versionCode` 26 → **27**。

真机（MuMu 模拟器 + 0.4.22 安装包）逐页巡检后的修复轮：1 个数据错误 + 1 个协议错误 + 一批体验问题。

### Fixed（会让人判断错的事实错误）

1. **「已连续运行 X 小时」整个删掉**（`MainActivity`）。它读的是
   `SystemClock.elapsedRealtime()`，也就是**设备开机时长**，不是服务运行时长 ——
   实测刚点完「停止」再「启动服务」，界面照样显示「已连续运行 3 小时 53 分」，
   而 `/proc/uptime` 正是 14064 秒。注释写"重启即清零"与实现完全相反。
   与其修成正确值，不如不要：这个数字给不了任何可操作信息，删掉最省事。

2. **未登录时 `stream:true` 返回的不是 SSE**（`LocalFakeServer`）。之前无论 stream 与否
   都回一个 `application/json` 整体响应 —— Chatbox / Cherry 默认走流式，会一直转圈或
   直接解析失败。而这条路径正是未登录用户第一次试接口必走的，第一印象就是"服务坏了"。
   现在按 `stream` 分流：真 SSE（`text/event-stream` + 逐块 `data:` + `[DONE]`），
   非流式仍回整体 JSON。

3. **状态 chip 说"已就绪"但客户端用不了**（`MainActivity.overviewPage`）。
   「端口在监听」和「服务可用」是两件事：没登录时模型表是空的。现在 chip 分四态
   （未运行 / 未登录 / 模型表为空 / 已就绪），说明文字随状态改，直接告诉用户下一步做什么。

### Changed（体验与视觉）

4. **边缘悬浮签 → 一颗圆点**（`FloatingTag` 重写）。原折叠态是约 130×60dp 的两行文字
   卡片，`y = heightPixels * 0.35` 正好落在内容区中部 —— 默认位置就压住「复制」按钮和
   正文（巡检中反复出现）。现在：
   - 折叠态 18dp 圆点，48dp 透明触摸区；圆点靠贴边那一侧对齐，窗口真正贴屏
   - 三色状态：**绿 = 运行空闲 / 蓝 = 正在转发（呼吸）/ 红 = 服务未运行**
   - 单击展开/收起，点卡片空白处也能收起；拖拽吸附加位置记忆（左右 + 高度比例）
   - 展开卡底色与文字跟随主题（原来硬编码白 85%，深色下是一块白方块）
   - 服务停止时不再 `hide()`，红点留在屏幕上作为"已停"的可见提示
   - 新增 1.5s 状态轮询：`activeConns` 没有回调可订阅，不轮询就永远看不到蓝点
   - 修「孤立 ACTION_UP 把球隔空点开」（必须见过 DOWN 才算点击）

4.1 **悬浮球手势三处修正**（用户反馈）：
   - **只能从右拖到左，反方向拖不动**：定位用的是 `Gravity.END + x=0`，`lp.x` 恒为 0，
     拖动只改 y，松手按「窗口中心」判边时中心点从没变过 → 永远吸附回原来那一侧。
     改成绝对坐标（`TOP|START`，x/y 都是像素），横向纵向一起跟手。
   - **展开态拖不动**：展开时折叠态的触摸区被隐藏，卡片里的 TextView 又把 DOWN 吃掉，
     父级收不到 MOVE。现在卡片换成 `DragLayout`（`onInterceptTouchEvent` 在位移 >6dp 时接管），
     拖动先收成圆点再跟手；单击仍走原路径（点空白收起、点「打开应用」跳转）。
   - **展开卡精简**：删掉 `· 8787`、积分大字、`今日未签 / 空闲待命` chip，
     只留「● 状态」+「打开应用 ›」两行。卡片宽度改成固定 150dp ——
     `WRAP_CONTENT` 下贴边坐标得靠测量结果，而展开瞬间拿到的还是折叠态宽度，
     右侧展开会有半截顶到屏幕外（真机复现）。

5. **Toast 压在底部胶囊导航上**（`MainActivity.toast`）。Android 11+ 的文本 Toast 固定
   在屏幕底部且忽略 `setGravity`，与自绘导航叠在一起会遮住「模型/记录」标签（每种提示
   都复现）。改为 App 内自绘提示条，贴导航栏上方淡入淡出。

6. **深色模式下次按钮看不出是按钮**（`glassButton` GHOST）。深色玻璃底 #1D242D 与卡片
   #141A22 只差 9/255 亮度，且描边 alpha 极低。改用 `surface_variant` 垫底 +
   `outline` 55% 描边。

7. **二级页没有返回按钮**（顶栏）。`openSub` 的注释写着"顶栏加返回"，实现里从来没有。
   现在标题左侧有 44dp 触摸区的「‹」，与系统返回键同一条路径。

8. **服务日志**（`showServiceLog`）：最新日志排到顶部（原来要滚到底）、加「复制全部日志」、
   固定 340dp 高度。并修掉自检噪音：`TraeUpstream.selfCheck` 每次启动都用
   `bad"name` 探一次 `prepareBody`，会打一条 W 级"模型名非法，回落默认"进用户可见日志 ——
   `prepareBody` 加 `quiet` 参数，自检静默。

9. **服务已停止时地址卡仍有「复制」**（`overviewPage`）：加「服务未运行」红色 chip，
   不再让人复制一个连不上的地址。

10. **保活页「开始自动配置」与「都已就绪」自相矛盾**：全就绪时按钮改为「重新检查」（次级样式）。

11. **粘贴登录弹窗不自动聚焦**：`requestFocus` + `SOFT_INPUT_STATE_VISIBLE`，省掉"先点一下
    输入框"这一步。

12. 假回复文案改成产品口吻（原为"阶段2第2步已跑通"开发者自述），并回显请求里的 `model`
    （原来硬编码 `glm-5.2`，客户端校验模型一致性时会错乱）。


## [0.4.22] - 2026-11-14
`versionName` 0.4.21 → **0.4.22**、`versionCode` 25 → **26**。

修复（用户反馈的两个 UI bug）：
- 概览页积分/签到卡显示「未加载 / 今日未签」：自动拉取只在账号页触发，
  概览页从不拉取 —— 现在概览页也自动拉（`Page.ACCOUNT || Page.OVERVIEW`）
- 积分/签到卡的原地刷新句柄（quotaApply）只被置 null 从未赋值，拉到数据
  页面也不更新 —— 提取为 `quotaCardView(loggedIn)` 独立函数，账号页与概览页共用，
  quotaApply 在卡构建时赋值
- 本地 API Key 显示不全：key 与「显示/复制」挤同一行被截断 —— key 独占一行
  （maxLines=2 允许换行），按钮独立成行

稳定性：
- `loadAndRefreshToken` 兜住 token 刷新的未捕获异常（ExchangeToken 401 等）：
  token 失效是常态，此前会崩掉整个进程；现在失败走「未加载」展示并打日志

其他：
- 边缘悬浮签（FloatingTag）：网关运行时贴边显示状态点，点开看积分与活跃对话数，
  可拖拽吸边（设置入口在保活设置页）；持有可见悬浮窗的进程不会被系统冻结
- 保活设置页新增「悬浮窗权限」检测项

## [0.4.21] - 2026-11-14
`versionName` 0.4.20 → **0.4.21**、`versionCode` 24 → **25**。

UI 大改版（unslop 九遍）：机架面板方向 —— 石墨中性色阶 + 余烬橙单强调 + 等宽数字；
密度收紧（卡片内边距 20→16、主数字 38→28sp、标题 22→19sp、底栏 62/28→56/16），
360dp 下一屏内容量翻倍；深浅两套全对比度重算。

功能：
- 模型表倍率/折扣/思考/多模态解析（`display_contact_config` 双层 JSON），模型行加
  倍率 chip（≤0.2 绿 / 0.2-0.8 灰 / >0.8 黄），点行展开参数详情卡
- **修真 bug**：context_length 一直回落 131072（上游无 `max_input_tokens` 字段，
  正确字段是 `context_window_tokens.dev`）；16 个模型上下文全部显示错误
- 用量记录带账号 uid（账号详情只显示本账号调用）；用量存储改 JSONL 追加写
  （O(n)→O(1)，1MB×3 滚动，旧数据自动迁移）；成功无 usage 单独标记
- SSE 心跳：上游思考静默 >15s 时发 `: keep-alive`，防中间层掐连接
- 签到定时加 0~180s 抖动（降低多设备同秒触发撞 9074 的概率）
- 上游错误三分类（换号/冷却/快速失败），429 让账号冷却 10 分钟
- 会话亲和：最近 2 分钟有请求时暂缓自动换号（避免打断对话、作废 prompt cache）
- 账号索引写入加锁（消除后台签到与 UI 并发丢元数据）
- 状态栏图标颜色跟随深浅主题；切页转场恢复（此前一次回滚中丢失）
格式：[Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号跟 `app/build.gradle.kts` 的 `versionName`。

---

## [0.4.15] - 2026-11-09

**全面审计后的修复轮：四个 P0 崩溃/静默失败 + 并发串号 + 界面误报 + 一批删减。**
`versionName` 0.4.14 → **0.4.15**、`versionCode` 18 → **19**。
审计基线 tag：`v0.4.14-pre-audit`；全部修复在 `fix/audit-p0` 分支。

### Fixed（P0：崩溃与静默失败）

1. **端口被占不再每次开 App 闪退**（`LocalFakeServer` + `Gateway` + `GatewayService`）。
   以前 `start()` 先置 `running=true` 再 bind，8787 被占时 `IOException` 从
   `onStartCommand` 冒出去 → 进程崩溃。现在先 bind 成功再置标志；`Gateway.start()`
   返回 Boolean 并兜住异常，失败原因（含端口号）留在 `Gateway.lastStartError`，
   概览页如实显示 + toast 提示"关掉占用端口的应用"。失败时刻意不写 `should_run`
   （"用户想不想跑"与"这次能不能跑"是两件事，写 false 会让用户的启动意图凭空消失）。

2. **chunked 请求体加上与 Content-Length 同一条安全边界**（`LocalFakeServer`）。
   以前只有 Content-Length 路径有 8MB 闸，chunked 分支的 `ByteArray(size)` 直接吃
   报文里的长度 —— 一个 `7FFFFFFF` 就是 2GB → `OutOfMemoryError`（是 Error，
   `catch (Exception)` 抓不到）→ 进程被干掉。现在单块与累计都在**分配之前**卡；
   非法长度行从"静默当 EOF（返回半截 body）"改为报 400；请求头单行加 8KB 上限；
   并发连接限 32（信号量）。

3. **上游失败不再被包装成 HTTP 200 + 空回答**（`LocalFakeServer` + `TraeUpstream` +
   `TraeIntlUpstream`）。非流式路径以前无条件聚合后写 200，而错误帧（`event: error` +
   字符串 data）会被聚合器丢弃 → 客户端收到 `content:""` + `finish_reason:"stop"`
   的"成功"响应，不报错也不重试。现在未吐正文即失败回 502 + OpenAI 形状错误体；
   错误帧本身也改成 `data: {"error":…}` + `[DONE]`（流式客户端的 JSON 解析才认得），
   国内服/国际服两条通道一起改。

4. **批量签到不再全程持有网关锁**（`BatchCheckin` + `TraeAuthApi` + `CreditMonitor`）。
   以前 `runAll` 整批包在 `Gateway.locked` 里，而每个 `/v1/chat/completions` 在写响应头
   之前同步走同一把锁（credProvider）→ 签到期间所有对话请求零字节挂死；且
   **进 App 就触发补签**，冷启动后第一个请求必然卡住。现在整批不持锁，只有"续期"
   在锁内（refresh 是轮换的，必须串行），收进新函数 `TraeAuthApi.validTokenForUid`
   （同时统一了 CreditMonitor / BatchCheckin 两份重复实现）。
   额度/签到接口改走独立的 `ugClient`（15s 读超时），不再蹭聊天的 180s ——
   单账号最坏从 9 分钟降到 45 秒内，定时签到的 2 分钟唤醒锁终于够用。

### Fixed（P1：串号与误报）

5. **区域改为随请求显式传递**（`TraeUpstream.chatStream(…, region, …)`）。
   以前入口快照全局 `TraeRegion.current`，而它会被并发路径改写（切号/自动换号），
   快照点与使用点之间隔着可达 180s 的窗口 —— 窗口内翻面就把 CN 的 token 发到 SG
   的 host。现在一律传 `cred.region`，换号后传 `cur.region`，竞态从根上不存在。

6. **切号瞬间不再把旧账号数据写进新账号缓存**（`MainActivity`）。积分刷新/签到回写前
   比对 `activeUid`，等待期间切过号（含积分监测自动换号）就丢弃本次结果 ——
   修掉"新账号显示上一个账号的余额/今日已签到"的最后一个入口。

7. **服务单独重建后 `/v1/models` 不再返回空表**（`Gateway.start` 里补 `ModelsRepo.init`，
   幂等）。以前缓存只在 `MainActivity.onCreate` 装，进程被 START_STICKY/看门狗单独
   拉起时没有 Activity → 客户端"获取模型失败"。

8. **保活体检不再永远报警**（`KeepAlive.Item` 加 `detectable` 三态）。
   「自启动/省电策略」系统查不到，以前硬编码 `ok=false` 且计入待开启 → 概览页恒
   "还有 2 项未开启"，"保活已就绪"一次都到不了。现在三态显示（✓/⚠/— 无法检测），
   待办能真正清零。

9. **签到 code=0 但状态重查失败时报对结果**：以前落到 else 分支报"签到未生效
   （code=0）"——把已签上说成没签。现在明确提示"已提交，状态未取回，请刷新确认"。

### Changed / Removed

- **删 `AppStyle` 的 `secondary` 色键**（4 风格 × 亮暗 8 处定义，全库 0 处使用）。
- **删 `network_security_config` 里 localhost 明文放行**：本 App 从不请求自己的本地服务。
- **`KeepAlive.Item.autoOpenable` → `open: ((Context) -> Boolean)?`**：跳转动作随条目走，
  拆掉 MainActivity 里"按中文标题字符串匹配跳转"的脆弱耦合（文案改一个字按钮就
  静默失效）；顺带让「通知渠道未被关闭」真正可点。
- **`openAIError` 删未用的 status 形参**；`EXPORT_FORMAT` 注释改为事实（导入不校验它）。
- `Gateway.apiKey` 首次生成 `apply()` → `commit()`：进程在异步落盘前被杀会重新生成
  key，所有已配置客户端 401。
- 复制 API Key / 登录链接时打 `EXTRA_IS_SENSITIVE`（API 33+ 剪贴板浮层不再明文展示）。
- `TraeAuthStore` 缓存 KeyStore 主密钥（导入导出 N 账号从 2N 次 Binder 往返降到 1 次）；
  旧数据迁移的 check-then-act 加锁（它是整表覆盖写）。
- `UsageStore.record` 落盘改 1 秒防抖（原来每条请求在连接线程全量序列化 100 条）。
- `AppStyle.color` 按风格×亮暗缓存解析结果。
- 进账号页的自动拉取不再弹"已更新"toast（`refreshQuota(quiet)`）；导入文件先看
  `statSize` 再读（原来 `readBytes()` 全读进来才判 1MB）。
- `MainActivity.autoModelsTried` 挪到 companion（注释说"进程级"，实现原是 Activity 级，
  切风格 recreate 会多刷一次上游）。
- `docs/` 三份文档里指向已删除的 `交接文档.md` / `.workbuddy\` 的断链全部改注。

### Fixed（发布前真机回归发现的回归，当日修复）

11. **切外观风格必崩**（`ModelsRepo.selfCheck`，MuMu/Android 12 真机复现）。
   FATAL: `IllegalStateException: 自检失败：未刷新时模型表应为空`。根因正是上面第 7 条
   修复（`Gateway.start` 也调 `init`）与旧自检隐性约定的冲突：旧自检断言"初始必须为空"
   并顺手清空 `dynamic`，其前提"自检永远跑在 init 之前"被服务先起（onCreate 里
   autoStart 拉网关 → Gateway.start → init 装入磁盘缓存）打破；而该自检每次
   `recreate()` 都会跑 → 切风格/切亮暗/转屏重建必崩。改为"保存进来的状态 → 受控初态
   下测 → finally 原样放回"。同时加 `persistEnabled` 闸修掉验证中暴露的第二个问题：
   自检探针会被 `applyFetched` **写进磁盘缓存**（`/v1/models` 一度返回 `selfcheck-probe`）。

### 验证

- MuMu 模拟器（Android 12）真机回归：靛蓝/石墨/苔绿/落日来回切 + 深色模式 +
  force-stop 冷启重开，全程 0 crash；`/healthz` ok、`/v1/models` 无探针污染。
- `compileDebugKotlin --offline` 每轮修复后通过；`build-apk.ps1` 出
  `out\TraeWork2API-0.4.15-debug.apk`。
- `assembleRelease`（含 R8 收缩 + lintVital）首次全量通过。
- 新增自检：chunked 单块/累计超限拒、上限内放行、非法长度行报错、错误帧可解析为
  `{"error":…}` 且聚合后 content 为空（钉住"为什么必须回 502"）、needsAction 不计
  不可检测项。
- **待真机回归**：多账号批量签到（锁边界改动）、端口占用场景、Chatbox chunked 对话。

---

## [0.4.14] - 2026-10-23

**账号备份改成多选：导出前勾选要带走的账号，导入前先看预览再勾。去掉剪贴板入口。**
`versionName` 0.4.13 → **0.4.14**、`versionCode` 17 → **18**。

### Changed

1. **删掉「复制 JSON」与「从剪贴板导入」**（`MainActivity.exportToClipboard` / `importFromClipboard`）。
   理由：剪贴板是跨 App 可读的，里面是明文 token；且一段几千字符的文本在聊天工具里容易截断/转义。
   换设备只有一个可靠载体：文件。

2. **导出改成先勾选账号**（`promptExportAccounts` → `promptPickAccounts`）：
   每行 = 勾选框 + 昵称 + `UID · 区域 · 到期` + 区域胶囊；顶部「已选 N 个」+ 全选/清空。
   **1 个账号也弹**（行为一致比省一次点击重要）。一个都没选时按「导出」不关窗，
   计数行变警告色「已选 0 个 · 至少选 1 个」（`confirmDialog` 新增 `okGuard`）。

3. **文件名带账号数**：`traework2api-{N}accounts-yyyyMMdd-HHmm.json`。
   N 取**文件里的真实条数**（`TraeAuthStore.countAccounts`），不是勾选个数 ——
   解不开 token 的账号会被 `exportJson` 跳过，写错数字会让导入端汇总对不上。

4. **导入改成先预览再勾选**（`promptImportPreview`）：
   选完文件先列「文件里 N 个：新增 A，更新 B，跳过 C」，每行标状态胶囊并说明原因
   （新增="新账号 · 到期X"、更新="覆盖本地 · 旧→新"、跳过="本地凭据更新，已跳过"）。
   **「跳过」项不可勾**：它会被合并规则再判一次跳过，让用户"明确要求导入却什么都没发生"是最差的体验。
   全是跳过时不弹选择框，改弹说明框并告诉用户想强导该怎么操作。

### Added

- `TraeAuthStore.exportJson(context, uids)` —— 支持导出子集（默认全量，老调用点零改动）；
  子集里不含当前账号时 `activeUid` 写空串，不写出一个文件里不存在的号。
- `TraeAuthStore.previewImport(context, json): List<ImportPreview>` —— 只读索引，不加密不写盘，UI 线程可调。
- `TraeAuthStore.ImportStatus{ADD,UPDATE,SKIP}` + `decideImportStatus()` ——
  **预览与导入共用同一份合并判据**，避免"预览说会更新、导入却跳过"。
- `TraeAuthStore.importJson(context, json, onlyUids)` —— 只导入勾选的账号；
  被用户取消勾选的**不计入 skipped**（skipped 的语义是"合并规则跳过"）。
- `MainActivity` 自绘多选弹窗（`promptPickAccounts` / `pickRow` / `paintCheckBox`）：
  无 androidx 依赖，勾选框走 AppStyle 取色；列表限高滚动（否则按钮被长列表顶出屏幕）；
  点一行只重绘该行与计数行，不 `render()`（那会把整页滚回页首）。

### Fixed

- `confirmDialog` 的确定按钮「先 dismiss 再 onOk」，导致"一个都没选"无法拦截 —— 新增 `okGuard`。
- `pendingExportJson` 与新的 `pendingExportNote` 成对管理（`clearPendingExport`）：
  取消 SAF、`startActivityForResult` 抛异常、Activity 重建三条路径都会清干净，不会挂到下一次导出。

### 已知限制

- 不做"N 个文件分别导出"（一个文件装 N 个账号，换机只传一次）。
- 没有"强制覆盖"开关：本地凭据更新时跳过是保护；想强导就先在账号页删掉那个号。

---

## [0.4.13] - 2026-10-23

**新增积分监测（低于阈值自动换号）与账号 JSON 导入导出。**
`versionName` 0.4.12 → **0.4.13**、`versionCode` 16 → **17**。

### Added

1. **积分监测 · 自动换号**（新增 `CreditMonitor.kt`）——账号页「积分监测 · 自动换号」卡：
   网关服务运行中每 30 秒查一次当前账号剩余积分；`余额 ≤ 阈值` 时在其它国服账号里找余额
   最高的一个，切过去（`setActive` + `syncRegionToActiveAccount`）。阈值可填任意非负整数
   （默认 5，0 = 用完才切），总开关默认开。

   三个实现要点：

   - **锁边界**：`Gateway.locked{}` 内绝不发网络请求。`LocalFakeServer` 在写出任何响应字节
     之前同步调 `credProvider`，而它整个包在 `tokenLock` 里 —— 持锁做一次 `fetchUsage`
     （最坏 200s）等于所有 `/v1/chat/completions` 零字节挂死。tick 拆成
     「锁内只读本地 → 锁外续期 → 锁外查余额」，唯一进锁的网络是 token 真过期时的续期。
   - **余额未知 ≠ 0**：`fetchUsage` 在任何失败路径都返回 null。把它当 0 会让一次网络抖动
     把好好的账号切走。缓存只存成功值 + 时间戳，超过 60 秒的值不参与决策。
   - **与 failover 不打架**：被自动切走的账号进 10 分钟冷却（`isDemoted`），
     `failoverProvider` 选人时跳过、`failoverRollback` 不回滚到它 —— 否则会出现
     「monitor 切走 → 请求失败 → rollback 切回 → 30 秒后又切走」的死循环。

2. **账号导出 / 导入（JSON）**（`TraeAuthStore.exportJson/importJson` + 账号页「账号备份」卡）：
   导出全部账号为单个 JSON（`复制 JSON` / `导出为文件`），换设备后在新机导入即可，不用重新登录。

   - **为什么是明文 token**：现有密文由 AndroidKeyStore 加密，主密钥绑死本机，搬到别的设备
     解不开。导出内容等价于账号钥匙，所以只走本地文件 / 剪贴板，不联网、不写日志；剪贴板标了
     `IS_SENSITIVE`，Android 13+ 不在浮层里预览。
   - **导入是事务**：先全解析 + 全加密，最后一次 `commit()` 落盘。中途失败 prefs 一个字节都不写，
     不会留下「索引里有、token 没有」的废号。
   - **按 uid 合并，不整表替换**：同 uid 且本地那条还明确没过期、并且比文件里的更新时**跳过** ——
     refresh token 是轮换的，用旧备份覆盖等于把还能用的凭据换成死值。
   - 走 SAF（`ACTION_CREATE_DOCUMENT` / `ACTION_OPEN_DOCUMENT`），**不需要任何存储权限**，
     也不需要 FileProvider。写文件用 `"wt"` 模式：默认 `"w"` 不截断，覆盖更短内容会残留旧字节。

### Changed

1. `TraeAuthApi.expiredWithin` 由 private 提为 internal（监测器要按同一判据决定是否先续期）。
2. `TraeAuthStore.migrated` 加 `@Volatile`：新增的后台线程与 UI 线程并发首读时迁移会跑两遍，
   而它是整表覆盖 `trae_accounts`。
3. `Gateway.failoverProvider` 候选过滤冷却账号 + `failoverRollback` 跳过冷却账号。
4. 账号页在「积分与用量」与「批量签到」之间插入两张卡（积分监测、账号备份）。

### 已知限制

1. 只有一个账号时无法换号，只记日志。
2. 30 秒窗口内仍可能撞上余额耗尽，此时靠既有的 401/429/5xx failover 兜底。
3. 上游「额度耗尽」的真实业务码未实测，**没有**加进 `retryableUpstreamError` 白名单。
4. 其它账号的余额只在触发换号扫描时刷新，平时状态行只显示当前账号。

---

## [0.4.12] - 2026-10-14

**新增多账号批量签到与每日定时签到；概览页服务地址改为带 `/v1` 并给出局域网地址。**
`versionName` 0.4.11 → **0.4.12**、`versionCode` 15 → **16**。

### Added

1. **一键签到全部账号**（`BatchCheckin.kt`）——账号页「批量签到」卡：
   遍历**全部已保存的国服账号**逐个签到（不是只签当前使用的那个），单线程 + 账号间 800ms 间隔。
   每账号流程照抄单账号路径的纪律：先查 `status`，未签且 `enable` 才发 claim，
   成功判据仍是 `checkinSucceeded`（成功码 ∧ 状态跃迁）的合取。
   结果持久化到独立 prefs（`traework2api_checkin`），账号页逐行显示「✓ 签到成功 +N / 今日已签到 /
   未开放签到 / 失败：原因 / 该区域未支持签到」。国际服账号**跳过**（签到协议未实测），
   不硬打上游。
2. **每日定时签到**（`CheckinReceiver.kt` + manifest 声明）——账号页「每日定时签到」卡，
   **默认关闭**，用户手动开启并可选时刻（默认 08:00）。到点用 `setExactAndAllowWhileIdle`
   唤醒独立 `BroadcastReceiver`（`goAsync` + 自持 2 分钟 `PARTIAL_WAKE_LOCK`），
   在后台线程跑同一套批量编排。
   **为什么不复用 `GatewayService` 的服务 intent**：其 `onStartCommand` 对非
   `STOP`/`WATCHDOG` intent 会无条件 `markShouldRun(true)`，会把用户手动停掉的网关
   悄悄复活（v0.4.8 踩过同类坑）；且 Android 12+ 从闹钟拉前台服务受后台启动限制。
3. **签到成功通知**——定时/补签路径签到成功时发一条通知（独立渠道「签到结果」，
   只对「真的新签上」发，「今日已签到」不弹，避免每天白响）。手动路径不发（用户就在屏幕前）。
4. **进 App 自动补签**——定时开关开着时，每次打开 App 会：自愈重挂闹钟（重启/被 ROM 清掉的
   闹钟在这里恢复）+ 当天没跑过或上轮有失败则补跑一轮。补签以**上游 status 为事实源**，
   天然幂等；当天已全部签上则不重复打上游。
5. **概览页局域网地址行**——除本机 `http://127.0.0.1:8787/v1` 外，自动检测并显示
   `http://<本机局域网IP>:8787/v1`，供**同一 WiFi 下的其它设备**填写（API Key 不变）。
   检测用 `NetworkInterface` 遍历（无权限），不用 `WifiManager.getConnectionInfo`
   （API 31+ 需定位权限）。

### Changed

- **服务地址补上 `/v1`**：概览页两行地址与复制按钮都给完整 Base URL。旧版复制的是裸地址
  `http://127.0.0.1:8787`，粘进客户端后拼接路径会错——这是实测踩过的坑。
- `TraeUpstream.fetchCheckin` / `claimCheckin` / `fetchUsage`、`TraeAuthApi.exchangeToken`
  新增 `region` 参数（缺省 `TraeRegion.current`，**旧调用路径行为不变**）：
  批量签到按**每个账号自己的区域**显式传参，不必为了换 token 翻改全局区域。
- `TraeAuthStore.updateTokens()`（新增）：只更新指定账号的 token，**不碰活跃账号**。
  批量给非当前账号续期若走 `save()`，用户的当前账号会被偷偷切走。
- 定时签到卡与批量签到卡都写明「签到范围 = 全部国服账号，不只当前使用的那个」。

### Fixed

- **【中】批量续期会与网关续期并发** —— `refresh token` 是**轮换**的，同一账号被两条路径
  并发续期时先换到的会被作废（`Gateway.kt` 的 credProvider 注释即此纪律）。
  `BatchCheckin.runAll` 改为全程持 `Gateway.locked`。
- **【中】续期后索引 `expiresAt` 不同步** —— 到期时间存在账号索引（元数据）里，
  只写 token 密文会让下次批量又按陈旧时间"续期"一次，白耗一个轮换 refresh token。
  已补 `updateMeta`。
- **【低】`lanAddress()` 只认 site-local** —— DHCP 失败时手机自分配的 `169.254.x.x`
  同一链路其实可连，却被过滤掉导致整行隐藏（用户会以为功能坏了）。已放行 link-local。
- **【低】IPv4 的 `hostAddress` 可能带 `%wlan0` scope 后缀**，拼进 URL 就是废地址。已剥离。
- 手动「一键签到」不再误发通知（设计上手动路径只 toast）。

### Verified（模拟器 API 31 实测）

- 启动自检全过（`BatchCheckin.selfCheck()` 钉住时刻解析/结果 JSON 往返/补签去重判据/
  `expiredWithin` 边界），冷启无崩溃。
- 账号页两张新卡渲染正常；实点「一键签到全部账号」→ 已签账号正确归「今日已签到」，
  结果落盘（prefs 内容已核对）。
- 打开定时开关 → `dumpsys alarm` 确认挂上 `RTC_WAKEUP … CHECKIN_ALARM`，
  `origWhen` 为次日 08:00、`exactAllowReason=permission`。
- `am force-stop` 后重开 → 闹钟自愈重挂成功，且当天已全签**不重复打上游**（去重生效）。
- 概览页 `curl` 实测：回环 `127.0.0.1:8787/healthz` 与局域网 `10.0.2.15:8787/healthz`
  **均 200**，`/v1/models` 能拉到模型表（证明显示的两个地址都可用）。
- 产物 `out/TraeWork2API-0.4.12-debug.apk`，1773748 字节（1.69 MB），
  SHA256 `02151E594A59230DC5B22F90027EA581F4620246DAB4A193283F2E306D807FCD`。
- ✅ **「一键签到全部账号」真机验证通过**（用户 2026-10-15 反馈"测试完毕，功能正常"）。
  本条目下的"待补"已闭环，无需追加 Fixed。

### Docs（0.4.12 发布后补完，仅文档，无代码改动）

- 使用说明手册（`traework2api使用说明.md`）同步到 v0.4.12：安装包指向 Releases 最新
  （原写死 `0.4.8`）、版本脚注 `0.4.8/12` → `0.4.12/16`、新增 Q10（定时签到没反应/没通知
  排查）、Q11（一键签到单账号失败说明）、Q12（多设备同时用）、第八节补"服务开关 vs 定时签到"
  的区别（签到自己有闹钟，不受服务启停影响）、第九节补保活与签到关系、第六节补"批量/定时
  签到不受账号切换影响"、第五节修正"手机开热点不行"为可用说法、去掉指向仓库外 `docs/` 的引用。

---

## [0.4.11] - 2026-10-12

**全面复查 v0.4.10 的改动，修掉 2 处问题（其中 1 处是 v0.4.10 自己引入的）。**
`versionName` 0.4.10 → **0.4.11**、`versionCode` 14 → **15**。

复查方式：逐行审 v0.4.10 的 diff → 查仓库/Release 一致性 → 模拟器跑 12 项实测矩阵。

### Fixed

1. **【中】访问日志会把 API Key 写进 logcat** —— v0.4.10 新加的访问日志打的是**整条 path**，
   而 path 含查询串；部分客户端把密钥放在 `?key=` / `?api_key=` 里，
   于是凭据被原样记入日志（讽刺的是这行日志本是为排查而加）。
   修法：日志与 404 的报错体都只带**去掉查询串**的路径；`auth=` 本来就只记布尔值不记值。
   实测：带 `?key=SUPERSECRET123` 的请求，日志里只有 `GET /v1/models`。
2. **【低】v0.4.9 Release 说明里的使用说明链接 404** —— 上一轮改名后链接**文字**改了、
   **URL** 仍指向旧文件名。已修正为 `traework2api使用说明.md`（只改 Release 正文，不涉及代码）。

### Changed

- 项目 `.gitignore` 补 `.workbuddy/`（其他 AI 工具的本地记忆目录），与仓库版**完全一致**，
  避免本地误提交。已核对：两版 `.gitignore` 哈希相同。

### Verified（模拟器实测，本轮 12 项矩阵）

- **接口**：`/healthz` 200 · `OPTIONS` 预检 204 · `/v1/models` 200 · `/models` 别名 200 ·
  未知路径 404 · 错 key 401 · 非流式聊天 200（content=测试）· `/chat/completions` 别名 200 ·
  流式 200（17 帧 + `[DONE]`，**响应头含 CORS**）· **chunked 请求体 200**（Chatbox 风格发体）。
- **边界**：9MB 请求体 → **413**（带鉴权头后命中，是明确的状态码而非连接重置）。
- **日志隐私**：带 `?key=SUPERSECRET123` 的请求，logcat 中**不含**该串（修复前会原样记录）。
- **UI 四页核对**：概览（服务运行中 / `http://127.0.0.1:8787`）· 模型（已加载 · 19 个模型）·
  更多（版本 0.4.11 / 版权与免责声明卡）· 账号（登录态 / 积分卡）。
- **Chatbox 端到端**：界面正常列出模型（v0.4.10 修的 CORS 预检在 0.4.11 上仍然有效）。
- 冷启无崩溃（本项目自检失败即崩的惯例下 = 启动自检全过）。
- 产物 `out/TraeWork2API-0.4.11-debug.apk`，SHA256 `676647BE…E0DE`。

---

## [0.4.10] - 2026-10-12

**修「Chatbox 获取模型失败」：服务端缺 CORS 预检应答。**
`versionName` 0.4.9 → **0.4.10**、`versionCode` 13 → **14**。

用户报"用 Chatbox 获取失败"。**没有靠猜**：先给服务端补访问日志（见 Added），
再在模拟器上装好 Chatbox 真实复现，日志一眼看出根因。

### Fixed

1. **【高】Chatbox（及所有 WebView 系客户端）"获取模型失败"** —— 实测日志：
   Chatbox 拉模型前先发 **`OPTIONS /v1/models`** 预检，服务端虽然回了 200 + 完整模型表，
   但**没有任何 `Access-Control-*` 头** → 预检不通过 → 客户端判定请求失败
   （且它会每 500ms 重试，日志里连打 4 次 `OPTIONS`，与用户看到的"获取失败"完全对应）。
   修法三处，缺一处都会留残：
   ① `OPTIONS` **任何路径**一律最先应答 `204 No Content` + CORS 头（预检只看状态码和那几个头，不看 body）；
   ② `writeRaw` 给**所有**响应补 `Access-Control-Allow-Origin/Methods/Headers/Max-Age`；
   ③ **流式响应头是手写的、不走 `writeRaw`**，单独补一份 —— 否则模型能拉到、对话仍然发不出去。
2. **【中】路径别名**：部分客户端请求的是不带 `/v1` 的 `/models`、`/chat/completions`，
   原来直接落 404。现在两套路径都收。

### Added

- **服务端访问日志**：`→ METHOD path auth=… len=… chunked=…` 与 `← 状态码`，
  未知端点另打一条 warn。**这次排查卡住就是因为没有它** —— 客户端是 Flutter 应用、
  自身日志看不到 HTTP 细节，只能靠服务端说话。以后"连不上/用不了"先看这条日志，
  就能区分是路径没对上、没带 key，还是根本没连进来。

### Verified（模拟器实测，非推断）

- **Chatbox 真机复现 → 修复确认**：修复前日志为连续 `OPTIONS /v1/models`（预检失败、重试 4 次），
  界面"没有可用模型"；修复后日志 `OPTIONS` → `GET /v1/models` 200，
  Chatbox 界面**列出全部 19 个模型**（Seed-Evolving … Qwen3.7-Plus）。
- curl 逐项验证：`OPTIONS` → `204` 带全套 CORS 头；`GET /v1/models` → `200` 带 CORS；
  **流式响应头含 `Access-Control-Allow-Origin`**；非流式聊天 `200` 正常回复；
  错 key / 空 body → `401`（鉴权未受影响）。

### 权衡说明

- 本次修复的回归闸是**端到端实测**（起真服务 + 真客户端），没有做成启动自检：
  项目现有自检全是纯函数，而要验证预检必须开真 socket；在 `onCreate` 里开监听端口一旦
  卡住就是启动挂死（比崩更糟）。故如实标注为"实测覆盖"，非自检覆盖。

---

## [0.4.9] - 2026-10-12

**开源准备：许可证三件套 + 资源命名去上游痕迹 + 版本号。**
`versionName` 0.4.8 → **0.4.9**、`versionCode` 12 → **13**。

本轮任务：确认可以开源（全历史扫密钥 clean、UI 参考上游 WorkBuddy2API-Android 为 MIT 许可）
之后，完成开源前置改造。

### Added

- **LICENSE**（MIT）：本项目整体以 MIT 发布，版权行含 WorkBuddy2API Contributors
  （res 资源骨架部分）。
- **NOTICE**：依 MIT 义务保留 WorkBuddy2API-Android 的版权与许可文本；记录
  traework2api（Go 版）的二次创作授权与署名约定；列明本项目自有部分版权。
- **README.md**（开源版）：功能一览、架构图、快速开始、构建方法、双上游致谢、免责声明。
- **使用说明.md**（上一轮已完成，随本轮一并入仓）：面向最终用户的手把手教程 12 节。

### Changed

- **资源命名去上游痕迹**：`wb_*` 资源前缀全部更名 `tw_*`（colors/styles 亮暗两套 +
  5 个 Tab 图标 drawable，共 9 个文件 47 处；Kotlin 侧本就零引用 `@color/wb_`，
  仅 3 处注释同步更新）。功能中性改动，色值与视觉不变。
- 版本号 0.4.8 → 0.4.9、versionCode 12 → 13。

### Verified（模拟器实测，非推断）

- `assembleDebug --offline` + `build-apk.ps1` 两套构建通过；改名后全量编译无资源断裂。
- 装机冷启无崩溃（crash buffer 无 traework2api 记录）；重启自启正常（「服务运行中」）。
- **UI 视觉不变**：概览页服务卡/地址卡、页尾版权卡（一行式）、更多页版权小表（两行对齐）、
  模型页缓存加载、账号页积分/签到（3367 / ✓ 今日已签到）逐一核过。
- 接口端到端：`/healthz` 200；`/v1/models` 200 · 19 个模型；非流式聊天 200 正常回复；
  流式 SSE 18 帧 + `[DONE]`；错 key / 空 body → 401（鉴权生效）。
- 产物 `out/TraeWork2API-0.4.9-debug.apk`，SHA256 `EFED4178…A6213`。

### 开源完成（2026-10-12 当晚）

- 仓库已创建并推送：**https://github.com/jiunianyyds/traework2api-android**（public，main 分支，45 个文件）。
- 上传采用**白名单全新导出**（单独一次提交，不带本地 git 历史），因此下列内容**不在仓库里**：
  `.workbuddy/`（其他 AI 工具的本地记忆）、`交接文档.md`、`AGENTS.md`、
  `traework2api-android-requirements.md`、`docs/`（7 份内部过程文档）、
  `local.properties`、`reference/`、`out/`、构建产物。
- 上传前修掉一处真实泄漏：`gradle-wrapper.properties` 的 `distributionUrl` 原指向**本机绝对路径**
  （`file:///C:/Users/<本机用户名>/.gradle/...`），既暴露本机用户名又会让别人构建失败；
  已改为官方 `https://services.gradle.org/distributions/gradle-9.3.1-all.zip`
  （**只改仓库副本，本机离线构建配置未动**）。
- README/NOTICE 里上游链接已核实为真实地址 `https://github.com/Sliverkiss/traework2api`
  （初稿那条是占位 URL，已修）。

---

## [0.4.8] - 2026-10-12

**修「接入其他 APP 无法获取模型」+ 服务进 App 默认开启 + 端口换号。**
`versionName` 0.4.7 → **0.4.8**、`versionCode` 11 → **12**。

本轮用户三项要求：① 接其他 APP 拉不到模型、无法正常使用；② 服务启动模式太麻烦，
改成"进入 App 就默认开启，除非用户手动停止"；③ 端口 8788 太常见，优先 84772，
不行则 4772，再不行 8787。写入本条目前按用户要求**全量复查了一遍本轮 diff**，
复查又抓出 1 处判据缺陷（见 Fixed 4），连同装机实测抓到的 2 处（Fixed 2/3）一并修掉并复测。

### Fixed（按严重度）

1. **【高】外部客户端重启 App 后拉不到模型（`/v1/models` 返回空表）** —— 根因是 0.4.3 把
   `ModelsRepo` 改成「刻意不持久化」（当时为了消灭"静态兜底表冒充上游清单"的错觉），
   副作用是进程一死表就没了：Chatbox 这类客户端在 App 重启后拉到的永远是空列表。
   修法（`ModelsRepo.kt`）：刷到的**非空**表落盘（SharedPreferences `traework2api_models` /
   `models_json`）；`init()` 冷启动装载（在 selfCheck 之后、任何 `/v1/models` 请求可能到达之前）；
   空表/解析失败一律丢弃——缓存永不冒充清单、也不会被一次失败的刷新清空（沿用 `length() > 0` 闸）。
   0.4.3 注释里"旧表冒充新表"的顾虑由"进 App 静默补新"对冲（见 Added）。

2. **【高】手动停止后服务"自己又开了"** —— 装机实测抓到，两个独立 bug 叠加：
   a) `autoStartServiceIfWanted()` 第一版把条件写反（`!shouldRun && !hasUserIntent` 才跳过）——
      恰好放行了"用户明确停止"（shouldRun=false 且有意图）、只拦"从没碰过"，语义完全颠倒；
   b) 用户点停止时，15 分钟看门狗闹钟可能**已经离开 AlarmManager 在投递路上**，`cancelWatchdog()`
      拦不住它；该 Intent 到达 `onStartCommand` 后走正常路径把 `should_run` 翻回 true，停止作废。
   修法：a) 启动条件改为 `hasUserIntent && !shouldRun` 才不启动（唯一不启动 = 主动停过）；
   b) `GatewayService.onStartCommand` 对 `ACTION_WATCHDOG` 前置校验 `shouldRun`，
   用户已停就拒绝拉起并顺手取消看门狗。

3. **【高】首选端口 84772 越界，服务起不来即崩** —— 84772 > TCP 端口上限 65535，
   `ServerSocket` 构造直接抛 `IllegalArgumentException: Port value out of range: 84772`
   （在 `GatewayService` 里炸，进入 App 即崩屏）。装机实测抓到后按用户给定的备选顺序落地 8787（见 Changed）。

4. **【中】静默补新判据失效 —— 有缓存的设备永远补不到新表**（全量复查抓到）——
   `maybeAutoRefreshModels` 原用 `ModelsRepo.isDynamic` 当"没刷过才拉"的守卫，但 `init()`
   装载磁盘缓存后 `isDynamic` 恒为 true，于是恰恰是**有缓存的设备**（绝大多数）静默补新永不执行，
   "保证新鲜"落空。修法：进程级一次性标志 `autoModelsTried`（每冷启动恰好一次，recreate 不重刷）。

### Added

- **服务进 App 默认启动**（用户要求 ②）：`MainActivity.autoStartServiceIfWanted()`——`onCreate`
  里在"用户没有主动停止过"时拉起 `GatewayService`；首装（从无用户意图）也默认开。
  `GatewayService` 新增 `hasUserIntent()` 区分 `shouldRun=false` 的两种含义
  （"从没碰过" vs "主动停了"），只有后者拦自启。
- **模型表进 App 静默补新**：`refreshModels(quiet)` 静默模式（不 toast、不动按钮态；
  失败是正常边界——离线启动时磁盘缓存继续顶，绝不打扰用户）；`maybeAutoRefreshModels()`
  在 `onCreate` 末尾触发。

### Changed

- **端口 8788 → 8787**（用户要求 ③，按给定优先级落地）：84772 超 TCP 上限（见 Fixed 3）；
  4772 是特权端口（<1024）绑定受限；落到 8787。`LocalFakeServer.PORT` 是唯一来源，
  界面/复制/通知全部引用常量。**外部客户端的 base URL 需从 8788 改到 8787**。
- **概览页版权卡去重**（用户要求）：`copyrightCard()` 原先一行 caption + 一张「作者/联系邮箱」
  小表同卡重复；删小表只留 caption，详情小表只在「更多」页保留（邮箱可点复制不受影响）。
- 概览页「服务未启动」说明文案同步新语义（"你停止过服务…下次进 App 也会保持关闭，直到你手动启动"）。
- 版本号 0.4.7 → 0.4.8、versionCode 11 → 12（`app/build.gradle.kts`）。

### Verified（模拟器实测，非推断）

- `assembleDebug --offline` 通过；装机冷启无崩溃（本项目自检失败即崩的惯例下 = 启动自检全过），
  `logcat -b crash` 无 traework2api 记录。
- **模型持久化端到端**：冷启不点任何刷新 → `adb forward` + curl 拉 `/v1/models` = **19 个模型**
  （来自磁盘缓存，prefs 里 `models_json` 实存）；静默补刷后再查仍 200 / 19。
- **端到端聊天**：非流式 `DeepSeek-V4-Flash` 带本地 key POST `/v1/chat/completions` → 200、
  正常回复（真实上游转发）。
- **自启/停止语义**：停止 → `force-stop` → 重开 App = 「服务已停止」且 `should_run=false` 保持；
  启动 → 重开 App = 「服务运行中」自动恢复；无用户意图首启 = 自动启动。
- 产物 `out/TraeWork2API-0.4.8-debug.apk`，SHA256 `D6AB9E9F…34C77`。

### 仍未验证

- 真机 ROM（ColorOS/MIUI）上"进 App 自启"的实际表现：模拟器是原生 Android 行为，
  厂商省电策略可能仍需保活页那几项授权配合。
- 静默补新的离线失败路径只做了代码层确认（quiet 模式不弹不扰、失败不影响下次手动刷新），未断网复测。

---

## [0.4.7] - 2026-10-11

**全量检查一遍后修掉 7 处真缺陷（含 2 处会让控件永久失效 / 账号串号）+ 加版权信息 + 清死文件。**
`versionName` 0.4.6 → **0.4.7**、`versionCode` 10 → **11**。

本轮用户要求「全面检查整个项目查找漏洞 bug、清理无用文件、更新版本号、更新项目记忆」。
检查方式：两个子代理各审一层（网络/凭证层、UI/生命周期层），**报告里的每条我都回到源码逐行核对过**
（子代理报的 13 条里有 3 条经核不成立或不可达，已丢弃，见下）。

### Fixed（按严重度）

1. **【高】长流程中途区域翻面 → CN token 发往 SG host（账号串号）** —— `TraeUpstream.kt`
   `region` / `AGENT_HOST` / `UG_HOST` 是**每次读都重算**的 getter，而 `TraeRegion.current`
   会被 UI 线程改写（切账号 → `syncRegionToActiveAccount`、复制登录链接 → `TraeRegion.set`），
   本文件的方法却跑在服务连接线程上、单次请求可达 180s。`chatStream` 原先在 :614 判协议分支、
   :619 又取一次 host，**两次独立读取之间夹着整个流式窗口** —— 用户此时切账号，一次已按 CN
   协议发出的请求就会把 CN 的 token 发到 SG host。
   修法：**每个对外方法入口把区域快照成局部值**（`val reg = TraeRegion.current`），
   之后 host / 协议分支 / header 全部用 `reg`；`solo()` / `ug()` / `fetchModels` /
   `fetchUsage` / `fetchCheckin` / `claimCheckin` 相应改为**接收 region 参数**而不是自己读全局。
   这是本轮唯一的"数据发错地方"级缺陷，也是唯一需要贯穿改签名的。
   （国际服侧无此问题：`TraeIntlUpstream` 的 host 是硬编码常量 `core-normal.trae.ai`。）

2. **【高】`modelsLoading` 卡死 → 模型页「刷新」永久失效** —— `MainActivity.refreshModels()`
   `fetchModels` 抛异常时线程在 `runOnUiThread` **之前**死掉，`modelsLoading` 永远为 `true`，
   于是下次进来 `if (modelsLoading) return` 直接返回、按钮永久 disabled + 文案卡在「刷新中…」。
   这是唯一会让用户可见控件**永久**失效的失败面。
   修法：`runCatching{...}.getOrNull()`，失败也把标志捎回来复位。
   **同一形态的另外两处一并加固**（`refreshQuota` / `claimCheckin`，后者还把整段包了 try/finally）
   —— 它们当前靠底层 `?: return null` 吞异常而侥幸不触发，但守卫形态本身不安全。

3. **【高】`serviceBusy` 复位挂在视图上 → 概览「启动服务」永久卡在禁用态** ——
   `serviceBusy` 原先只在 `contentHost.postDelayed(…, 500)` 里清零；500ms 内界面被销毁
   （返回 / 划掉最近任务）则 runnable 永不执行、标志残留，概览页显示一个 disabled 的
   「启动中…」按钮且 `toggleService()` 因开头守卫拒绝再进入。
   修法：`onDestroy()` 里复位 `serviceBusy` / `quotaLoading` / `modelsLoading` / `checkinBusy`
   四个 UI 标志（**不是**在这里停网关 —— 那会退回"退出界面即断线"，见该处注释）。

4. **【中】转发异常时客户端收到零字节（表现为"连接被重置"）** —— `LocalFakeServer.handle()`
   `streamingChat` 调用没有任何 try：`prepareBody` 会抛 `JSONException`（`messages` 存在但不是
   数组）、OkHttp 会抛 `IOException`。异常穿到连接线程后只会 `Log.w` 并关 socket，而**流式响应头
   是在 `prepareBody` 之后才写的**，所以客户端已发出请求却连状态行都收不到。
   修法：兜住并回 502 + 可诊断的错误体。

5. **【中】请求体无上界 + socket 无读超时（OOM / Slowloris）** —— `LocalFakeServer`
   `contentLength` 直接来自客户端写的 `Content-Length` 头，`ByteArray(contentLength)` 照着它分配：
   一个 `Content-Length: 2147483647` 就是 2GB 分配，抛的是 **`OutOfMemoryError`（不是 `Exception`，
   `catch (e: Exception)` 抓不到）**，直接杀进程。另 socket 无 `soTimeout`，而请求行/头是逐字节读的，
   建连后慢慢发包即可永久占住一个连接线程（每连接一线程、无上限）。
   修法：`MAX_BODY_BYTES = 8MB` 上界 + 超限回 **413**（不是让它冒泡成重置）、
   `sock.soTimeout = 15_000`。

6. **【中】模型名未校验即进入出站 JSON** —— `TraeUpstream.prepareBody`
   `model` 来自**客户端请求体**，原先只做 trim 就写进 `config_name`/`model` 发往上游。
   `"model":"a\" ,\"x\":\"…"` 这类值能篡改出站 JSON 结构，控制字符还会污染日志。
   修法：按形状收紧 `^[A-Za-z0-9._-]{1,64}$`，不合法**回落默认模型**（不是报错，保持客户端可用）。
   新增自检 10 条钉住该边界（含"注入型 model 必须真的变成默认模型"的真跑断言）。

7. **【中】已在账号页时点「立即登录」界面无回音** —— `openLogin()` 原写
   `if (currentPage != Page.ACCOUNT)`，于是用户**已经**停在账号页时点「立即登录」/「复制国服
   登录链接」什么都不重建，页面继续显示点之前那份「未登录 / 加载中…」快照。
   修法：无条件 `render(Page.ACCOUNT)`。

8. **【低】生命周期卫生** —— 六处 `runOnUiThread` / `postDelayed` 均未查 `isFinishing`/`isDestroyed`：
   刷新中途返回会在已销毁的 Activity 上弹 Toast；`openAutoItem` 会在用户已跳到系统设置页后
   800ms 重建视图树。修法：回调开头加守卫（`contentHost` 未持有静态引用，故无泄漏，只是正确性）。

### Added
- **版权信息**（用户要求）：概览页页尾新增 SOFT 层级「版权信息」卡；「更多」页「版权与免责声明」卡
  内用分隔线追加同样两行。作者 **玖念** / 联系邮箱 **2820184772@qq.com**，邮箱可点复制。
  文案抽成 4 个常量两页共用；排版复用既有 `labelValue`（标签列 `minWidth 96dp`），
  只给它扩了 `monoValue`（邮箱走等宽体）与 `decorate`（整行点击复制）两个可选参数 ——
  **两页走同一个实现，不会走样**。模拟器实测：两页标签左边界均 x=1117、值均 x=1347，严格对齐。

### Changed
- **「更多」页删除「致谢」卡**（用户要求），连带删掉 `Page.MORE` 的副标题「说明与致谢」
  → 改为「外观 · 说明 · 保活」（致谢没了之后原名不副实，正好对应该页现有三块内容）。
- `MainActivity`：删两个**未使用** import（`android.content.Intent`、`android.view.ViewGroup`）。

### Removed（清理无用文件）
- 仓库根目录 3 张我自己的验证截图（`scr_*.png`）—— 属过程产物，且**放错位置**（根目录未 ignore）。
  项目既有的 UI 截图约定位置是 `docs/ui-shots/`（已被 `.gitignore` 忽略）。
- 构建中间产物目录（`.gradle/`、`app/build/`、`build/`、`out/`）经查**均已在 `.gitignore` 中**，
  属正常忽略、**不是垃圾**，未动。

### Discarded（子代理报告经核不成立，如实记录）
- **"`fetchModels` 无 try/catch 会抛出来"**：已核 `TraeUpstream.fetchModels` **自带 try/catch**
  （`catch (e: Exception)` 返回 null）。所以缺陷 2 的真实触发面比报告说的窄，
  但 `runCatching` 仍是正确防御（未来改动可能引入新抛点），故保留。
- **"`gzip` 未处理会导致 SSE 解析失败"**：请求未发 `Accept-Encoding`，OkHttp 因此不会自动加
  gzip，也就不会收到压缩体 —— **当前不可达**。属防御缺口，未改。
- **"`migrated` 非 volatile / `repairMislabeledRegions` 有竞争"**：`TraeAuthStore` 的所有写入口
  （`save`/`switchTo`/`remove`）本就在 `synchronized` 内，且迁移在 `TraeAuthStore.load` 首次调用时
  由主线程串行完成。**未证实可并发触发**，未改。

### Verified（模拟器实测，非推断）
- `assembleDebug --offline` + **`assembleRelease` 两套构建均通过**（release 带 R8 + resource shrink，
  debug 走不到的代码路径，值得单独跑）。
- 装机冷启：`logcat -b crash` **空**、`AndroidRuntime:E` **空** —— 10 个启动自检全过
  （含本轮新增的 10 条模型名边界断言）。
- **端到端**：点「启动服务」→ `/healthz` = `ok`、`/v1/models` = 合法空表；
  无 key 请求 → **401**（鉴权生效）；**非法 model** 非流式请求 → 真的回落成
  `DeepSeek-V4-Flash` 并拿到上游正常回答（`收到`）；合法模型流式 → 正常 `data:` 帧；
  **9MB 请求体 → 413**（修复前是 OOM / 连接重置）。
- 版权信息两页排版用 `uiautomator` bounds 逐项量过（见 Added）。

### 仍未验证
- 本轮生命周期修复（`isFinishing` 守卫、`onDestroy` 复位）**只能靠代码审**：要在"刷新中途
  恰好 500ms 内销毁界面"的时序下才触发，模拟器上无法稳定复现。逻辑是显式早退，风险极低，
  但如实标注**未经运行时实证**。
- 上一轮遗留的 `actionable = true`（未签且可点）按钮外观，仍等次日签到前才能看到。

---

## [0.4.6] - 2026-10-10

**`9074` 的真根因不是「限流」：是设备身份不独立；顺带查清了「权益额度」到底是什么。**
`versionName` 0.4.5 → **0.4.6**、`versionCode` 9 → **10**。

0.4.5 修掉了 `9004`（补 `X-Device-Id`），却把随之而来的 `9074` 判成"上游限流、客户端无解"——
**同一类错误犯了第二次：又把一个业务码读成了状态。** 对照两个已跑通的参考实现后定位到真因。

### 根因

上游按**设备维度**限制签到。参考实现 `luckymiaow/trae-mate` 的 `src-tauri/src/trae_instance.rs:111`
原话：**"多个账号共用同一设备 id 领取会被判『操作太过频繁』(code 9074)"**。

本项目当时只发一个 `X-Device-Id`（且是 32 位 hex），**没有配套的 `X-Market-User-Id` /
`Vscode-Sessionid`** → 上游无从区分设备，等价于"所有请求共用同一个设备身份" → `9074`。

### 改了什么

- `TraeUpstream.kt`
  - `ug(token, url)` → `ug(token, url, uid)`，**头集合逐条对齐参考实现**
    （`checkin.rs::build_headers`）：`User-Agent: VSCode 1.107.1 (TRAE SOLO CN)`、
    `X-Market-Client-Id`、`X-Lgw-Req-Sdk-Type`、`Package-Type: stable_cn`、`X-Lscbd-Aid: 787976`、
    `X-Lscbd-Platform: windows`、`App-Version: 0.1.45`、`X-Tt-Trace-Id`、`X-Request-Id`、
    `Sec-Fetch-Dest/Mode/Site`。旧的 `Trae/<ver>` 那套全部去掉 —— 参考的是实测能签到的一套。
  - 新增**从 uid 稳定派生**的三个设备标识（`deviceIdFor` 15 位数字 / `sessionIdFor` 64 位 hex /
    `marketUserIdFor` UUID v4），算法对齐 `device_map.rs`（SHA-256 计数器流）。
    **同一账号永远同一套（不漂移）、不同账号天然隔离（不互撞）。**
  - 删除 `initDevice` / `deviceId` / `currentDeviceId` / SharedPreferences 持久化 ——
    设备身份改成**纯函数**从 uid 算，不再读盘，也不会跨账号串号。
  - `fetchUsage` / `fetchCheckin` / `claimCheckin` 均加 `uid` 参数。
  - `selfCheck()` 加 6 条断言，**用参考实现的测试向量钉死派生结果**（逐位一致才放行）。
- `TraeAuthApi.kt`：`buildLoginUrl()` 回退成每次随机 `hexStr(16)`（上一版"复用持久化设备号"的
  改动基于已被证伪的假设，一并撤销）。
- `MainActivity.kt`：删 `TraeUpstream.initDevice(this)`；调用点全部改传 `cred.uid`；
  `9074` 文案由"上游限流（参与用户太多）"改为"上游判定操作过于频繁"（原解释是错的）。
- `app/build.gradle.kts`：`buildToolsVersion = "36.0.0"`（本机只装了这个版本，否则 AGP 找不到 35.0.0）。

### 验证

- 派生算法：用 .NET SHA-256 独立复算，与 `device_map.rs` 的 Python 对标向量**逐位相同**
  （`devid15 = 413174708280782`、`sess64 = fbabf7aa…76eae`）。
- `selfCheck()` 在真机启动时全部通过（无 `AndroidRuntime:E`）。
- 上游状态：修复后 status 返回 `checked_in=true`，UI 显示「今日已签到」且按钮置灰。

### Known boundary

`9074` 若在"重查后仍未签"时出现，说明这次真没领到（通常是同设备当天已领或撞车），
由用户稍后再点；**不做自动重试**（简单重试只会徒增请求）。

### 附：查清「权益额度(上限)」是什么，然后把它删了（用户提问，实测回答）

之前 UI 写「权益额度(上限)」，但没人说得清它指什么，且与实际行为对不上
（实测见过 8350 → 5100 —— 一个"上限"不该会掉）。dump 上游原始返回后确认：

```
usage_summary = { consumed_amount: 1931.46, consumption_ratio: 0.37871764705882355, total_amount: 5100 }
user_entitlement_pack_list = [ { display_desc: "下载 TraeWork 桌面端奖励",
                                 quota.credits_limit: 500, expire_time: 1792490544, ... }, ... ]
```

- **`total_amount` = 当前所有未过期积分包的 `credits_limit` 之和**，即**额度池总量**，
  **不是固定上限** —— 会随积分包过期/新增而变（这就是 8350 → 5100 的原因）。
- 交叉验证：`consumed_amount / total_amount` = 1931.46 / 5100 = **0.37871764705882355**，
  与上游自己给的 `consumption_ratio` **逐位相同**，确认这两个字段就是"池内已用 / 池总量"。
- **可用积分 = `total_amount − consumed_amount`** = 3168.54（UI 取整显示 3168）。
- 每个包的明细在 `user_entitlement_pack_list[]`（`quota.credits_limit` + `expire_time`）。

**结论：这个数对用户没用，删掉。** 它既不是"还能用多久"也不是"上限"，只是个会自己跳的
池子总量；用户真正关心的"我还有多少能用"已经由可用积分回答了。所以：

- `MainActivity.kt`：删掉「权益额度」指标块、`accountCap` 字段与两处赋值；
  积分卡现在是「当前可用积分」(大号主数值) +「今日签到」两行，不再并排两块。
- `TraeUpstream.fetchUsage`：返回值由 `Pair<Long, Long>`（池总量, 可用）**收窄为 `Long?`**
  （只取可用积分），KDoc 保留这套实测语义，免得后人再把 `total_amount` 当成"上限度"。

（排查用的临时 `USAGE_DIAG` 日志已删除，未进最终产物。）

### 附：积分卡排版重做（用户："这 UI 你觉得好看吗"）

旧版卡片把「标签 + 签到按钮 + 刷新」挤在同一行，后果是：

1. **主次颠倒** —— 不可点的「今日已签到」和可点的「刷新」都是主色实心，只靠 `alpha 0.5`
   区分，于是**点了没反应的砖块反而最抢眼**，真能点的刷新退到一边。
2. **主数值被压住** —— 那一行被 48dp 高的按钮撑开，左边的「当前可用积分」小标签
   孤零零缩在左上角，和数值 3168 断开。
3. **信息重复** —— 按钮已经写「今日已签到」，下面指标块又写「已签 · +100/日」。

重排为三段：

```
当前可用积分                              [刷新]
3168
[✓ 今日已签到]  每日可领 +100
```

- **刷新**：留在标签行右侧，次要操作。`linkAction` 默认左右内边距只有 14dp，「刷新」两字
  撑出来仅 ~54dp、配 48dp 高就是个正圆，不像按钮 —— 加宽到 24dp 后随文字自适应成胶囊
  （「刷新中…」也不会被截断）。
- **签到三态三种外观**，颜色和尺寸一起表达语义，不再只靠一个 alpha：
  可签 = 主色实心 48dp 按钮；已签 = **success 色 32dp 小 chip（带 ✓）**；其它 = 浅底灰字。
- **签到控件从 `Button` 换成 `TextView` 自绘**：Material Button 的默认 style 自带
  minHeight=48dp 与 inset 阴影，`minimumHeight` 压不下去（实测设了 32dp 出来还是 48dp 的砖），
  换成 TextView + 自绘背景（与 `linkAction` / `chip` 同一套做法）高度才真正可控。
- **奖励说明与状态解耦**：`checkinLabel()` → `checkinRewardLabel()`，只说「每日可领 +100」/
  「该账号未开放签到」，不再重复按钮已经说过的签到状态。

对齐已用 `uiautomator` 的 bounds 逐项核过（平板 3440 宽下）：
左边界统一 1117、右边界统一 2323、已签 chip 与奖励文字垂直中心同为 1055 —— 无错位。
`row` 容器本身是 `Gravity.CENTER_VERTICAL`，所以余下状态（未签 48dp 按钮 + 说明）同样居中。

### 附：产物核验与死代码清理

「权益额度」块删掉后，`metricOf()` 这个专门"小标签在上、数值在下并排展示两个指标"的 helper
就再没有任何调用点了 —— 一并删除（它存在的唯一理由就是那个并排布局）。

对 `out\TraeWork2API-0.4.6-debug.apk` 做了 dex 级核验（解包 `classes*.dex` 扫字符串）：

| 项 | 结果 |
|---|---|
| `versionCode` / `versionName` | `10` / `0.4.6` |
| `X-Device-Id` `X-Market-User-Id` `Vscode-Sessionid` | 均在 |
| `deviceIdFor` `sessionIdFor` `marketUserIdFor` | 均在 |
| `User-Agent: VSCode 1.107.1 (TRAE SOLO CN)` | 在 |
| `checkinRewardLabel` / 「每日可领」/「该账号未开放签到」 | 均在 |
| `metricOf` / `accountCap` /「权益额度」 | 已清除 |
| `USAGE_DIAG` / `TEMP-DIAG` / `initDevice` / `currentDeviceId` | 已清除 |

装机复测：启动无 `AndroidRuntime:E`、`selfCheck()` 全通过。

⚠️ 核验中文时注意：dex 里的字符串是 **MUTF-8**，用 ASCII 读字节流会**假阴性**
（「每日可领」第一次就被误判成"缺失"，改用 `UTF8.GetString` 后才对）。别被这个坑到。

### 附：全量复核（用户要求"再全面检查一遍"）

逐文件审了 diff、补了三处**契约级**断言、并做了**运行时实证**（不只看编译通过）：

1. **派生格式契约**（新增自检）：之前只钉了"值"（与参考实现逐位一致），没钉"形状"。
   上游其实是**按格式认**这三个标识的，格式错了等于没带。现在用真实 uid 形状的种子
   （16 位 CN 号）断言：`x-device-id` 必须 15 位纯数字、`sessionid` 必须 64 位小写 hex、
   `market` 必须是合法 UUID v4（第 13 位 = `4`、第 17 位 ∈ `89ab`、4 个连字符），
   外加"三者互不相同""换 uid 后三者都必须变"（防某个 salt 忘了拼进种子）。

2. **`uid` 不可能为空**：核过 `TraeAuthStore` 的读写两侧都卡了 `isNotBlank`
   （读取 `takeIf { it.isNotBlank() } ?: return@mapNotNull null`），所以 `cred.uid` 不会空。
   这点很关键 —— 若 uid 为空，`deviceIdFor("")` 会给所有账号派生**同一个**设备身份，
   正好就是触发 9074 的成因。

3. **运行时实证**：临时加诊断日志打印**实际发出的请求头**与响应（token 只打长度，不落值），
   跑真实刷新后确认 —— 19 个头全部到位（`X-Device-Id` / `X-Market-User-Id` /
   `Vscode-Sessionid` / `X-Lscbd-Aid` / `X-Tt-Trace-Id` / `X-Request-Id` 等），
   `dev=398959912212659` 与 .NET 独立复算**完全一致**，两个接口均 `http=200`，
   `status` 返回 `{"checked_in":true,"code":0,"credits":100,"did_checked_in":true,"enable":true}`。
   **验完即删**，dex 级复扫确认 `UG_DIAG`/`USAGE_DIAG`/`TEMP-DIAG` 均已清除。

4. **修掉一段过时注释**：`TraeAuthApi.buildLoginUrl()` 的 KDoc 还写着"device_id 复用
   `TraeUpstream` 持久化的那个……"，而代码早已回退成随机 `hexStr(16)`，且
   `initDevice`/`currentDeviceId` 都已删除 —— 注释引用的是不存在的机制，纯误导。
   改为说清"登录参数（随机，此时还没有 uid）"与"ug 的设备身份（从 uid 派生）"是两件事。

5. 顺带清掉删块后失去调用点的 `metricOf()`。

**仍未验证的唯一路径**：`actionable = true`（未签且可点）时的按钮外观。今天账号已签，
真机上跑不到那个分支；代码路径已审（主色实心 + `on_primary` 字 + 48dp ≥ 无障碍 48dp 下限），
但要等明天签到前才能看到实际效果。

---

## [0.4.5] - 2026-09-26

**找到「签到根本签不上」的真根因：`ug()` 从不发 `X-Device-Id`。**
`versionName` 0.4.4 → **0.4.5**、`versionCode` 8 → **9**。

### 决定性实测（真账号 + 模拟器，逐项对照）

| 请求 | HTTP | 返回 |
|---|---|---|
| claim **不带** `X-Device-Id`（空体、`req_source` 都一样） | 200 | `{"code":9004,"message":"The submitted order parameters are incorrect..."}` |
| claim **带上** `X-Device-Id` | 200 | `{"code":9074,"message":"当前参与用户太多，请稍后再试"}` |
| claim 带 `X-Device-Id`，10 秒内连试 5 次 | 200 | **5 次全为 `9074`** |
| status（带/不带设备头） | 200 | 均为 `{"checked_in":false,...,"enable":true}` |

**结论：`9004` 是「设备头缺失 → 参数校验失败」，不是「今日已签到」。**

### 为什么这个 bug 活了这么久

旧注释写着"body 用 `{}` 还是 `{"req_source":1}`、带不带设备头，**返回一字不差**"，据此
**决定不加设备头**。但那次的对照实验是在**账号恰好已签**的状态下做的 —— 三种请求确实都返回
`9004`（一字不差），于是 `9004` 被读成了"已签"，两个错误互相印证：

- 因为当它是"已签"，就不觉得缺参数，于是**不补设备头**；
- 因为不补设备头，claim 永远卡在参数校验（9004），**永远签不上**；
- 而 UI 把 9004 映射成「今日已签到」→ **"没签到却提示签到成功"**。

参考实现说的"空体会被拒成 `9074`"之所以对不上，是因为**它带了设备头**，才能进到业务层；
本项目当时连参数校验都没过。**两份证据其实是同一个真相的两半。**

### Fixed
- **`TraeUpstream.initDevice(context)`（新增）**：启动时读回/首次生成**稳定**的设备号并持久化
  （key `trae_device_id`）。不能每次随机 —— 签到是风控敏感操作，设备号漂移更易被限流。
- **`ug()` 补发 `X-Device-Id` + `X-Machine-Id`**：值为空时**不发该头**（不伪造值去试探上游）。
- **`TraeAuthApi.buildLoginUrl()`**：device_id 改为**复用**上面那个持久化值，
  使登录与后续 ug/claim 用**同一个**设备（原先每次随机、用完即弃）。
- **`MainActivity`**：`onCreate` 里调 `TraeUpstream.initDevice(this)`（必须在任何 ug 请求之前）；
  新增 `9074` 的专用文案「签到失败：上游限流（参与用户太多），请稍后再试」。

### Verified
- 模拟器实机端到端：修复前点签到 → `9004`；修复后同一点击 → **`9074`**（跃迁即设备头生效的铁证）。
- `device id 就绪（len=32）` 出现在启动日志；`AndroidRuntime:E` 为空（自检全过、无崩溃）；
  toast 与卡片状态**一致**（不再自相矛盾）。
- 临时诊断代码（`CR_DIAG`）已整段删除，日志中不再出现。

### Known boundary（未解决，且不在客户端可控范围）
- **补上设备头后仍返回 `9074`「参与用户太多」**：这是上游**服务端限流**。
  实测间隔 3 分钟、10 秒内 5 次连试**全部失败**，简单重试无效，故**不做重试**
  （徒增请求；由用户稍后再点）。**签到功能当前在高峰时段仍然签不上，但错误原因已如实呈现。**
- **`9074` 与"设备号是否与登录时一致"无关 —— 已证伪（2026-09-26 复测）**：
  统一登录设备号并**重新登录**（新 token，UID 与到期时间均刷新）后复测，
  claim **仍返回 `9074`**「当前参与用户太多」。故限流是上游服务端的确定性行为，
  与客户端设备号、请求体内容、重试频率**均无关**。
  设备号一致仍是**正确语义**（该修复保留），但它**不是**限流的成因。

---

## [0.4.4] - 2026-09-26

**修掉「没签到却提示签到成功」的两个入口 + 切号串状态的缓存 bug。**
`versionName` 0.4.3 → **0.4.4**、`versionCode` 7 → **8**。

### 症状与根因（用户截图：toast「今日已签到」+ 卡片「未签」+ 按钮仍可点）

同一张卡上自相矛盾。根因是**判据与显示读了两个不同数据源**：

- **入口一：拿 `claim` 的业务 `code` 当成功判据。** 旧 `claimCheckin()` 写的是
  `when (code) { 0 -> "签到成功"; 9004 -> "今日已签到" }`。而 `ug()` **只在 HTTP 非 2xx /
  解析失败时返回 null** —— 上游在业务被拒时习惯性返回 **HTTP 200 + 业务体**
  （对照 reference `client.go` 的 `doJSON`：只有 `>=400` 才算错）。于是被拒也带着 `code`
  回来 → 报成功。`code=9004`（"今天已签过"）也被直接说成「今日已签到」，
  而卡片/按钮读的是 `status.checked_in`，重查失败或未更新时仍是「未签」→ 矛盾。
- **入口二：切号不清缓存。** `accountBalance/accountCap/accountCheckin` 是"当前账号"的
  快照，但切号 / 删号 / 粘贴登录三处只换 token，不清这三个字段 → 新账号直接继承
  上一个账号的 `checkedIn=true`，即"明明没签到却显示今日已签到"的第二个入口。

### Fixed
- **`TraeUpstream.checkinSucceeded(before, after, code)`（新增）**：成功判据改为
  **合取** —— `code==0` **且** 状态从未签跃迁到已签。两个单一判据都会被骗：
  只看 `code` 会被"业务拒绝 + 200"骗；只看状态跃迁会在**本地状态陈旧**时
  （卡片显示"未签"、其实今天早已签过）把 `code=9004` 的"发现已签"误报成
  "刚签到成功"——而积分并不会变。合取后 `9004` 正确归到「今日已签到」。
- **`MainActivity.claimCheckin()` 重写**：`before` 显式取快照；状态未知时
  **先补查一次 `status` 再决定发不发 claim**（旧守卫 `accountCheckin?.enable == false`
  在 null 时求值为 `null == false` = false，**守卫被静默绕过**）；失败文案区分
  「签到未生效（code=N），今日未签到」与「网络不通」。
- **`invalidateAccountQuota()`（新增）**：切号 / 删号 / 登录成功三处统一清缓存。
- **`refreshCheckinButton()`**：可用性判据收成一条显式 null 检查，不再用
  `x?.f != false`（读起来像守卫、实际只在非 null 时生效，且依赖末尾 `!= null` 兜底）。
- **`refreshQuota()`**：拉失败时**保留旧值**（`?:`），不再把已显示的积分/签到擦回「—」。
- **账号页自动加载门**：判据由「三个字段都为 null」改为只看 `accountCheckin == null`。
  旧写法只要余额先回填成功就整体跳过 → 签到状态可能一直是 null。
- **`checkinActionLabel(loggedIn)` / `checkinLabel()` 文案**：已登录但未拉到状态时
  显示「加载中…」而非误称「未登录」；未开放账号显式显示「未开放」而非「未签」。

### Verified
- 把判据逐字抽出、用工程同款 Kotlin 2.2.20 编译成 JVM 程序实跑，**24 项断言全通过**：
  含"旧版在 `code=9004` + 重查未跟进时确实矛盾"**复现截图**、
  含"中间版本（只看状态跃迁）在缓存陈旧时确实误报'签到成功'"的**证伪**。
- 断言已并入 `TraeUpstream.selfCheck()`（随 App 启动跑）。

### Known boundary
- 上游若在 claim 成功后 `status` 仍返回 `checked_in=false`（接口延迟），
  合取判据会报「签到未生效（code=0）」而非"成功"。**宁可不报喜，不假报成功**；
  用户点「刷新」可复查。未做轮询重试（不引入没要求的复杂度）。

---

## [0.4.3] - 2026-09-25

**模型 Tab 改成「默认空状态，逼用户刷一次」。** `versionName` 0.4.2 → **0.4.3**、`versionCode` 6 → **7**。

### 背景：内置 12 个是「过期的假象」

用户报：打开软件模型 Tab 显示内置 12 个，**必须手动刷新才能拿到上游真实表**，
而那 12 个是硬编码的死清单 —— 用户看到「有 12 个模型」会以为这就是全部，
实际上游早就有 15 个（`Doubao-Seed-Evolving`、`glm-5.3`、`DeepSeek-V4.1-Flash` 等根本不在里面）。
这跟 0.3.0 的初衷（"刷最新"）是矛盾的：**旧清单在冒充新清单**。

### Changed
- **模型 Tab 默认显示空状态**：标题「模型目录尚未加载」+ 说明
  「连接账号后点击「刷新模型目录」，将从上游加载真实可用模型。」+ 大按钮。
  空状态下**隐藏搜索框与列表**（列表都没有，搜索框纯属添乱）。
- **刷新按钮文案**：`刷新模型` → **`刷新模型目录`**（跟空状态说明的文字统一，用同一个常量 `REFRESH_MODELS_LABEL`，改一处两边同步）。
- **计数标签**：`内置清单 · N 个模型` / `已刷新 · N 个模型` → 统一 **`已加载 · N 个模型`**。
- **刷新失败**：toast 由「拉取失败，仍显示内置清单」改为「**拉取失败，请检查网络后重试**」，
  且**保持空状态**（不再拿旧清单冒充）。
- `/v1/models` 未刷新时返回 **`{"object":"list","data":[]}`**（原来返回内置 12 个）。

### Removed
- **`ModelsRepo` 的静态兜底清单整个删掉**（`defaultIds` + `buildStatic()` + `static`）。
  `current()` 未刷新时返回**空数组**（不是 null，调用方直接 `.length()` 即可）。
  现在**只有一个真相来源 = 上游**，静态清单与上游脱节的问题不复存在。

### 顺带修掉的旧毛病（0.3.0 已知限制之一）
- **invisible 模型"复活"**：上游标 `is_invisible_to_user` 的模型（如 `glm-5`）以前刷新后消失、
  **重启又冒出来**（因为回落静态表，而静态表里有它们）。去掉静态表后这个不一致自然消失。

### 关键决策：**不持久化**（明确记录，别当疏漏）
刷新结果只放内存，**重启回空状态，必须重新刷**。理由：用户要的是"刷最新"，不是"离线缓存"；
存盘会让旧表冒充新表 —— 那正是本次要消灭的错觉。
（代价已知：每次重开软件要点一次刷新。这是刻意的取舍，不是 bug。）

### 硬约束（违反即 bug）
1. **空表是合法状态**，不是故障：`/v1/models` 返回空列表是设计意图（没刷就没有模型可选）。
   但 `applyFetched()` 的 `length() > 0` 护栏**必须保留** —— 防止"已刷出的表被一次失败的刷新清空"。
2. **刷新失败绝不留白也不伪造**：保持空状态 + toast 说人话，不静默、不回退旧清单。
3. `ModelsRepo.selfCheck()` 断言已重写：初始必须为空 + 空表不许覆盖 + 非空表能装入 +
   **自检必须自行还原成空**（否则测试数据留在仓库里，App 一起来就显示假模型）。

### 验证（模拟器实测，0.4.3）
- 冷启 `logcat -b crash` **空**（`ModelsRepo` 自检重写后仍全过）。
- **空状态**：模型 Tab 显示「模型目录尚未加载」+ 说明 + 「刷新模型目录」按钮，搜索框与列表已隐藏。
- **未刷新 `/v1/models`** → `{"object":"list","data":[]}`。
- **点刷新** → toast 更新提示，Tab 变「**已加载 · 15 个模型**」，
  `/v1/models` 随即返回真实表（`Doubao-Seed-Evolving` 等）。
- **重启回空状态**：杀进程重进，模型 Tab 又是「尚未加载」，`/v1/models` 又变空 —— 方案 A 生效。
- 过程中自测发现并修掉一个真 bug：空状态卡 `card{}` 忘了 `addView(notLoaded)`，
  导致页面标题下方**整片空白**。修后正常渲染。

---

## [0.4.2] - 2026-09-25

**修通知栏图标不是应用图标。** `versionName` 0.4.1 → **0.4.2**、`versionCode` 5 → **6**。

### Fixed
- **前台服务通知显示的是系统「上传箭头」，而不是 App 图标**（用户报的）。
  根因在 `GatewayService.notification()`：写死 `setSmallIcon(android.R.drawable.stat_sys_upload)`
  —— 那是 **Android 系统自带**的 drawable，跟应用图标毫无关系，所以换 App 图标它永远不变。
  修法：改用 `R.drawable.ic_launcher_foreground` —— 它本来就是「白色双向箭头 + 透明底」，
  **正好符合通知小图标「纯白剪影」的硬要求**（系统只取 alpha 通道自己染色；
  直接拿 `ic_launcher`（靛蓝底）会糊成一个实心方块）。**复用现有资源，没新增 drawable。**
  原注释「不为一条通知新增 drawable」的意图仍然成立 —— 确实没新增。

### 验证
- `dumpsys notification` 显示 `icon=Icon(typ=RESOURCE pkg=com.example.traework2api id=0x7f020004)`：
  **图标来自 App 自己的包**（之前是 `android` 包的系统图标）。
- `aapt2 dump resources` 确认 `0x7f020004` = `drawable/ic_launcher_foreground`。
- 通知图标资源加载无报错（`Couldn't create icon` 等日志为空）；服务正常，`/v1/models` 返回 12 个模型。
- 冷启 `logcat -b crash` 空。

---

## [0.4.1] - 2026-09-25

删掉「更多」页的「账号区域」卡。`versionName` 0.4.0 → **0.4.1**、`versionCode` 4 → **5**。

### Removed
- **「更多」页的「账号区域」卡**（含「登录国际服（Trae SG · 未开发）」按钮）：用户反馈用不到，
  登录走**账号 Tab** 就够了。随之删掉只为它存在的 `openLoginSg()`（删后已无引用，grep 确认）。
  ⚠️ **国际服能力没丢**：账号 Tab 上本就有「复制国际服登录链接（未开发）」，
  `TraeRegion.SG` / `openLogin(SG)` 全部保留 —— 删掉的只是一处**重复入口**。

### 验证
- **更多页现为**：外观 → 关于（应用说明 / 致谢 / 版权声明）→ 保活，页面完整无缺块。
- 冷启 `logcat -b crash` 空（10 个自检全过）。
- `aapt2 dump badging` 确认包内 `versionCode=5`、`versionName=0.4.1`。

---

## [0.4.0] - 2026-09-25

「一键签到」+ **修掉「今日签到」一直显示 `—`**。`versionName` 0.3.0 → **0.4.0**、`versionCode` 3 → **4**。

### 背景：先探测，结果推翻了 GitHub 参考实现

用户要"软件内一键签到"。动手前先用真账号探测（**只读 status + 一次无损 claim**），
结论与网上最有名的参考 `L0NE-6/Trae-AutoCheckin` **对不上**，幸好没照抄：

| 项 | 该参考实现说 | **实测（本账号）** |
|---|---|---|
| 已签时 claim 返回 | `9095` | **`9004`**（"order parameters incorrect"） |
| body 必须带 `req_source` | "空体会被拒成 9074" | **三种 body 返回一字不差，`req_source` 无影响** |
| 必须带设备头 | "缺了会被拒成 9074" | **无影响，不需要** |
| status 字段 | `checked_in`/`credits`/`enable` | 另有 **`did_checked_in`** 与 **`extra_credits`** |

→ 因为实测 `req_source`/设备头无效，**原计划"改 `ug()` 加设备号"整个不用做**，
签到就是复用现成的 `ug()`（它本来就 POST `{}`）。**需求因此变简单了，而不是变复杂。**

### Added
- **`TraeUpstream.EP_CLAIM`** + **`claimCheckin()`**：打 `checkin_credits/claim`，返回业务 code。
- **`TraeUpstream.CheckinStatus`**（`checkedIn`/`credits`/`enable`）+ **`parseCheckin()`**：
  把 `fetchCheckin()` 的返回从 `Pair<Boolean,Long>` 换成带 `enable` 的数据类 ——
  **`enable` 是"该账号是否开放签到"，`false` 时不该发 claim**（reference `scheduler.go:104` 同款判断）。
- **`parseCheckin` 自检**：fixture 直接用**真账号 dump 的原文 JSON**，钉住三个字段独立解析、
  以及"字段缺失要回落而不是抛异常"（上游多给/少给字段不能把页面打崩）。
- **账号页「积分与用量」卡的「签到」按钮**（放在「当前可用积分」标题行，挨着「刷新」）：
  文案随状态变 —— `签到` / `签到中…` / `今日已签到` / `未开放`；
  后三种**置灰禁用**（`isEnabled=false` + alpha 0.5）。
- **签到成功后自动重查积分与状态**：用户最想看的就是"签完变成多少"。

### Fixed
- **「今日签到」永远显示 `—`**（用户报的 bug）。**根因不是解析错，而是从来不自动加载**：
  `accountBalance`/`accountCap`/`accountCheckin` 初始化为 `null`，只有手动点「刷新」才填充，
  所以一进账号页三个数值位都是 `—`（「权益额度」「当前可用积分」同样中招）。
  修法：账号页首次渲染时 `contentHost.post { refreshQuota() }` 自动拉一次；
  用"三个缓存都为 null"做闸，**不会每次切页都打上游**。
  ✅ 实测：进页面直接显示 `2578` / `8350` / `已签 · +150/日`。

### 硬约束（违反即 bug）
1. **已签状态必须从 UI 上堵住**：实测重复 claim **不扣积分、不改坏状态**（已复测），
   但会白发一次请求并回 `9004`。所以 `checkedIn==true` 时按钮**置灰**，`claimCheckin()` 里也有第二道闸。
2. **先看状态再决定发不发 claim**（reference `scheduler.go:100` 的顺序）：
   已签 / `enable=false` 都不发请求。**绝不盲发 claim。**
3. **上游 message 直接展示会看不懂**：`9004` 的原文是英文
   `"The submitted order parameters are incorrect. Please try placing the order again"`，
   文案由本地映射成「今日已签到」，**不透传上游英文**。
4. **只有国服能签到**（`region.canQueryQuota`）：国际服账号点了永远失败，属已知边界。

### 验证（模拟器实测）
- 构建通过；装机 `logcat -b crash -d` **空**。
- **status 真实字段**（只读）：`checked_in=true, code=0, credits=150, enable=true, extra_credits=50`。
- **claim 真实返回**：`code=9004`（今天已签状态下试发，与探测一致）→ 文案映射为「今日已签到」。
- **无害性已复测**：claim 试发后 status 仍 `checked_in=true`、`credits=150`，未扣分未改状态。
- **已签路径**：按钮显示「今日已签到」、`enabled=false`；**硬点它无任何反应、不发请求**。
- **未签路径**（临时把 `checkedIn` 强制为 false 模拟，验完已删）：按钮变「签到」且 `enabled=true`、
  标签「未签」；点击后真实打到上游、`claim code=9004` 回来 —— 主路径端到端跑通。
- **自动加载**：杀进程重进账号页，无需点刷新即显示 `2578` / `8350` / `已签 · +150/日`。
- 临时代码（探测函数、探测按钮、模拟开关、日志）**全部已删并 grep 确认无残留**。

### 已知限制（明确，别当 bug）
- **只做手动签到**：不做定时、不做多账号批量、不做 9074 限流重试
  （那是有 cron 的桌面工具 `TraeWorkAssistant` 的活）。撞上限流会显示失败码。
- 签到成功与否依赖上游 `code==0`，**未做"积分真的到账"的二次断言**（怕一次签到打三次请求）。
- `enable=false` 的具体触发条件未探明（本账号一直是 `true`），只按上游字段如实反映。

---

## [0.3.0] - 2026-09-25

「模型 Tab 增加刷新模型按钮」+ **换上游 function 解锁新模型**。`versionName` 0.2.0 → **0.3.0**、`versionCode` 2 → **3**。

### 背景：任务书 §1.2 的悲观推断被实测推翻

任务书交接时实测「新模型（`DeepSeek-V4.1-Flash` / `GLM-5.3`）在当前 function 下一律 `4001`」，
据此警告「光加刷新按钮，很可能刷出来了也调不通」。本次按要求**先探测再动手**，探测结论是：

- 4001 的**真因不是"模型不可用"**，而是**模型挂在别的 function 下** —— 老代码发的是
  `function=solo_work_lite`，而新模型只在 **`solo_work_remote`** 下存在。
- 实测同一 token 下逐个 function 拉表：`solo_work_lite` 47 个（无新模型）、
  `solo_work_remote` **49 个且包含 `deepseek-v4.1-flash` / `glm-5.3` / `step-5-preview`**。
- 换成 `solo_work_remote` 后**新模型真能聊天**（中文正常、`done` 正常、无 error），
  且**旧 12 个模型逐个实测全部正常、工具调用无回归** —— 所以换过来是"白捡"。

### Added
- **`TraeUpstream.fetchModels()`（新）**：打 `POST {agentHost}/api/ide/v1/get_detail_param` 拉真实模型表
  （请求体照抄 reference `FetchModels`），复用既有 `Builder.solo()` 头（**一行都不用加**）。
- **`TraeUpstream.parseModels()`（新）**：`config_info_list` → `/v1/models` 形状；
  `name` 取 `display_config.display_name`（空回落 id）、`context_length` 取
  `model_detail_list[0].max_input_tokens`（取不到回落 131072）。
- **`TraeUpstream.isChatModel()`（新）**：过滤上游表里的**非聊天项**。
  上游表混着 `custom_model_*` 占位、`summary` / `file_search_agent` / `browser_use_subagent`
  等内部 agent，它们当 config_name 发过去会 4001，摆在模型 Tab 里只会让用户选错。
  **判据全部改用上游自己的字段**（见下方 Fixed），过滤后 **15 个**。

### Fixed（用户实测反馈后修正，2026-09-25）
用户指出**「我自己接入的第三方 API 模型为什么出现在 Trae 内置模型列表里」** —— 真 bug，已修。

- **根因**：第一版 `isChatModel()` **只用名字黑名单猜**，而第三方模型的名字
  （`mistral-small-4` / `glm-4.5-air` / `gemini-3.1-pro` / `oc/muse-spark-…`）
  **长得跟官方模型一样**，黑名单根本挡不住 → 6 个第三方模型混进了列表：
  `mistral-small-4`、`oc/muse-spark-1.3-contributor`、`gemini-3.1-pro`（显示名「肖恩ai-…」）、
  `agnes-2.5-flash`、`deepseek-v4-flash-0731`（显示名「ZZ …」）、`glm-4.5-air`，
  外加两个 `TRAE-DeepSeek-V4-Flash`（也是用户自己接的）。
- **真因排查**：把上游 49 项的字段全 dump 出来，发现上游**本来就有权威标记**：
  `config_source`（**1=官方内置 / 3=用户接入第三方**）与
  `display_config.is_custom_model`。第三方那批**全是 `config_source=3` + `is_custom_model=true`**，
  两个字段完全一致地分开了两批 —— 之前完全没用上。
- **修复**：判据改为读上游字段（`config_source==1` 且 `is_custom_model!=true`），
  名字黑名单只留作兜底。
- **顺带修掉另一个真 bug**：`is_invisible_to_user` 之前也被忽略 ——
  上游自己标"不对用户展示"的项（`glm-5` / `DeepSeek-V4-Flash` / `DeepSeek-V4-Pro` /
  `summary` / `sagitta`…）会露出来。**这正是之前列表里出现两个同名
  `DeepSeek-V4-Flash` 的原因**（一条 invisible、一条可见，只按名字过滤会把两条都留下）。
- ⚠️ 注意取舍：`glm-5` / `glm-5-turbo` / `DeepSeek-V4-Flash` / `DeepSeek-V4-Pro` 这 4 个
  **旧静态清单里有、但上游标了"不可见"**，因此刷新后**会从列表消失**。
  这是**跟着上游走的正确结果**（它们在新 function 下已不是给终端用户选的），
  但**重启回静态表时会又出现** —— 这是"静态兜底"与"上游真表"的固有差异，已知、可接受。
  `DEFAULT_MODE = "DeepSeek-V4-Flash"` 不受影响（它不查列表有效性）。
- 结果：**49 → 15 个**，全是 Trae 官方内置且可直呼的模型。
- **`TraeUpstream.selfCheck()`（新）**：钉住解析（空 `config_name` 跳过、name/context 回落、
  空表返回 null）**+ 过滤器两侧边界**（真模型不许被误过滤、内部项必须挡住）。
- **`ModelsRepo.selfCheck()`（新）**：表非空 + **空表不许覆盖静态表**。
- **模型 Tab「刷新模型」按钮**：手动拉取并**原地更新**（`modelsRefreshApply` 句柄），
  旁边一个计数标签（「内置清单 · 12 个模型」/「已刷新 · 15 个模型」）让用户确信按钮真起作用了。

### Changed
- **`TraeUpstream.FUNCTION`：`solo_work_lite` → `solo_work_remote`**（本次核心改动）。
  这是全局生效的转发常量，**旧模型实测无回归**（见验证）。
- **`ModelsRepo`：由「不可变静态清单」改为「静态兜底 + 可选动态表」** ——
  把阶段6 砍掉的拉取能力捡回来。`current()` 永远非空：
  `private var dynamic` 为 null（没刷过/刷失败/未登录）时回落静态表。
  **`DEFAULT_MODE` 绝不跟着动态表变**（仍是 `DeepSeek-V4-Flash`，用户要求"别默认用贵的"）。
- `ModelsRepo` / `MainActivity` 的注释同步更新（原文写着"此清单固定不变，不做真模型拉取替换"，
  已过时）。

### 硬约束（违反即 bug，都已在代码里注释）
1. **静态表必须保留兜底**：`/v1/models` 与模型 Tab 都读 `current()`，
   返回空数组会让**所有客户端看不到任何模型**（比少一个新模型严重得多）。
2. **空表/解析失败一律拒绝覆盖**（`applyFetched` 的 `length() > 0` 闸）。
3. **第一版不做持久化**：重启回静态表（用户要的是"刷最新"，不是"离线缓存"）。

### Fixed / 顺手守住的坑
- 刷新**不能用 `render()`/`redraw()`**：那会 `removeAllViews()` 重建内容区，
  **搜索框内容与滚动位置全丢**（项目踩过，见 MEMORY「积分刷新」）。
  做法是把卡片容器的重建登记成 `modelsRefreshApply` 句柄，只清空重塞卡片容器。
- 重塞后**必须同步 TextWatcher 的 `cards` map**：否则刷新后搜索过滤会作用在已失效的旧 View 上
  （表现：搜索框像坏了）。已把过滤收成 `applyFilter()`，重塞后重跑一次。

### 验证（模拟器实测，全部真跑）
- `.\gradlew.bat assembleDebug --offline` 通过；装机 `logcat -b crash -d` **为空**
  （10 个启动自检全过：原 8 个 + `TraeUpstream.selfCheck` + `ModelsRepo.selfCheck`）。
- **刷新真拉到数据**：`/v1/models` 与 UI 计数一致（`uiautomator dump` 读到「已刷新 · 15 个模型」）。
  初版过滤有 bug 时是 29；用户指出第三方混入后改用上游字段过滤，现为 **15**（见 Fixed）。
- **`/v1/models` 跟着变是零改动**：它读的就是 `ModelsRepo.current()`（任务书预判正确）。
- **新模型刷新后真能聊天**（这是本任务的目的）：`deepseek-v4.1-flash` 经网关返回
  「我是由深度求索公司创造的AI助手，乐于用中文为你解答问题并提供帮助。」+ `[DONE]`、无 error。
- **无回归**：`DeepSeek-V4-Flash` 中文流式正常（「1+1等于2。」）；工具调用仍
  `finish_reason:"tool_calls"`、`get_weather` 保留、`reasoning_content:null` 污染 0 次；
  旧 12 个模型在新 function 下逐个实测全部 OK。
- **刷新后搜索仍有效**：输 `zzzz` → 空态卡出现、无模型卡可见；清空 → 卡片回来。
- **重启回静态表**（非持久化符合预期）：重启 App 后显示「内置清单 · 12 个模型」。
- **失败不清空**：断网时点刷新 → 日志 `拉模型表异常: UnknownHostException`、
  清单仍是 12 个（**没被清空**）、系统日志确认 toast 弹出（非静默失败）。
- **自检真的能抓错**（不只验证"通过"）：故意把 `applyFetched` 的 `length() > 0` 闸改坏 →
  启动即崩，崩溃日志给出精确消息 `自检失败：空表覆盖了静态表`（`ModelsRepo.kt:70`）；改回后正常。
- ⚠️ 探测过程中的一个坑：新模型一度回**英文**，我差点误判成"新 function 有问题" ——
  真因是 **PowerShell 管道把中文 body 变成了问号**（§4.10 记过的老坑）。用 UTF-8 文件
  push 后中文正常。**测中文一定要先写文件再 push。**

### 已知限制（明确，别当 bug）
- **模型表过滤用的是黑名单**：上游若新增词形不在模式里的内部 agent，会漏进列表。
  代价可接受（多一项而已，不炸），升级路径见 `isChatModel` 注释。
- 静默失败已排除，但**拉取失败只 toast 一次**，不重试、不自动重拉（用户要的是手动刷新）。
- 上游表里有**重名项**（两个 `DeepSeek-V4-Flash`，display_name 不同）：UI 的 `cards` map 以 id 为键，
  重名会被后一个覆盖 → 该类模型在**搜索过滤**时以最后一条为准。实测不影响刷新与聊天。

---

## [0.2.0] - 2026-09-24

首个「国服可用 + UI 完整」的版本。`versionName` 0.1.0 → **0.2.0**、`versionCode` 1 → **2**
（本版之前那批 `[未发布]` 条目一并归到这里）。

### 版本号与打包（本次改动）

#### Added
- **`build-apk.ps1`（新，工程根）**：构建 debug APK 并按版本号命名到 `out\`，
  产出 `out\TraeWork2API-<versionName>-debug.apk`（**`out/` 已加入 `.gitignore`**）。
  - **版本号只有一个来源**：脚本用正则从 `app\build.gradle.kts` 读 `versionName`，
    不在脚本里写死 —— 两处写死早晚会对不上。
  - 拷贝前先删同名旧文件：APK 被占用时 `Copy-Item` 会**静默失败**，
    留下一个旧 APK 冒充新产物（比报错更糟）。
  - ⚠️ **脚本刻意全用英文**：本机 `powershell.exe` 是 **5.1**，它按 **GBK** 读 `.ps1`，
    UTF-8 中文注释会被拆成能破坏字符串引号的字节 → 直接**语法报错、脚本跑不起来**
    （本次实测踩到）。中文说明放在 `docs\` 与本文件里。

#### Changed
- `app/build.gradle.kts`：`versionName = "0.1.0"` → `"0.2.0"`，`versionCode = 1` → `2`。
- `docs\真机保活验证清单.md`：APK 名同步为 `out\TraeWork2API-0.2.0-debug.apk`
  （原文写的 `0.1.0` 且那个 `out\` 当时**并不存在**，现在脚本能真产出），并说明用 `build-apk.ps1` 生成。
- 界面版本号无需改代码：`MainActivity` 的 `versionName` 是 `by lazy { PackageManager... }`，
  自动跟着 `versionName` 走（**这处 plumbing 早就有了，本次只是让值不再是 0.1.0**）。

#### 验证（模拟器实测）
- `.\build-apk.ps1` → `BUILD SUCCESSFUL`，产出 `out\TraeWork2API-0.2.0-debug.apk`（1.5 MB）。
- **版本号真的进了 APK**（不只看脚本输出）：`aapt2 dump badging` →
  `versionCode='2' versionName='0.2.0'`。
- 装机后 `logcat -b crash -d` 为空（8 个启动自检全过）。
- **界面显示正确**：`uiautomator dump` 的「更多 → 关于」卡里读到文案顺序
  `应用说明 | … | 版本 | 0.2.0 | 致谢`。
- **端到端无回归**：点「启动服务」→ `healthz=200` / `models=200` →
  真实流式聊天请求返回 `"content":"版本验证通过"`、`[DONE]` ×1、**error 帧 0**。

---

## [0.2.0] - 2026-09-24

### UI 全面重做：多风格（4 套）× 独立亮暗，运行期可切换

用户要求：不再模仿 WorkBuddy，换一套自己的设计语言；并在「更多」里加**外观风格**二级页，
可选**多套风格**（配色 + 圆角/间距形态都不一样）与**独立的亮/暗**（跟随系统 / 浅色 / 深色），
选择持久化、切换立刻生效。

#### Added
- **`AppStyle.kt`（新）**：风格表 + 运行期取色 + 亮暗落地 + 启动自检。
  - `Style` = 中文名 + 圆角三档（卡片/控件/胶囊）+ 间距节奏（页面/卡片内边距 + 卡片间距
    + 顶栏内边距 + 内容最大宽度）+ 高低两种圆角的每套 **亮/暗两份色表**（19 个语义键）。
  - 4 套风格：**靛蓝**（默认，沿用原 `wb_*` 色板 / 中圆角 / 标准间距）、
    **石墨**（冷灰中性 / 方正小圆角 6dp / 紧凑间距 / 无阴影）、
    **苔绿**（自然绿 / 大圆角 24dp / 舒展间距）、
    **落日**（暖橙 / 大圆角 20dp / 宽松内边距）。
  - `color(name)`：按“当前风格 + 当前亮暗”查表取色；**取不到回退 `on_surface`**（绝不返回透明）。
  - `Mode` = 跟随系统 / 浅色 / 深色；`applyNightOverride(ctx)` 用
    `createConfigurationContext` 覆写 `uiMode`，使 `values-night`、平台对话框、光标一起跟。
  - `selfCheck()`：钉住①每套风格亮/暗色表齐全 ②色值必须是 `#RRGGBB` 且不透明
    ③11 组对比度 ≥ 4.5:1（正文/说明/主色/4 个语义 chip）。
- **「外观风格」二级页**（`更多` → 「打开外观风格」）：4 张风格卡（左侧色样预览用**该风格自己**
  的主色与圆角画，右侧选中项 = 主色 2dp 描边 + 「✓ 使用中」）+ 亮暗三选一（圆形单选标记）。
- **「更多」页新增「外观」入口卡**，显示当前风格与亮暗（不进二级页也知道现在在用什么）。

#### Changed
- **取色从「资源 id」改成「语义名运行期查表」**（本轮核心）：
  `color(R.color.wb_primary)` → `color("primary")`，全站 33 处。
  原因：`R.color.*` 是编译期常量，只能区分 `values/` 与 `values-night/`，**换不了风格**。
- **圆角/间距 token 从 companion 常量改成跟随风格的属性**（`RADIUS_*` / `GAP` / `PAGE_PAD_*` /
  `CARD_PAD` / `CONTENT_MAX_DP` 现在读 `AppStyle.current`），否则切风格只有颜色变、形态不变。
- `shape()` 新增 `strokeDp` 参数（选中卡要 2dp 描边）；`action()` 描边态改用语义名。
- `linkAction` 触控高度 40dp → **48dp**（无障碍最低要求）。
- 新增 `redraw()` 并在 token 加载、服务启停后调用它，替代 `render(currentPage)`：
  **修掉“停在二级页时被后台回调踢回 Tab 页”的 bug**（实测：切完风格重建后，token 加载完成
  又 render 一次，人就被送回「更多」）。
- `onSaveInstanceState` 记当前 Tab + 二级页；`attachBaseContext` 在建控件前加载外观偏好。
  切风格/切亮暗走 `recreate()` —— 颜色/圆角/间距散在几十个控件（含 chip、图标 tint），
  逐个回刷既长又易漏，重建一定是完整正确的一套。

#### 保留（未动）
- 业务逻辑、5 Tab 与二级页结构、7 个原启动自检、`res/values/colors.xml` +
  `values-night/colors.xml`（现在只代表**默认风格**，供启动主题与 6 个矢量图标使用）。

#### 验证（模拟器实测，非推断）
- `gradlew.bat assembleDebug --offline` 通过；`logcat -b crash -d` 为空（含新增风格表自检）。
- 平板横屏（3440×1440）+ 手机尺寸窗口（411dp 宽 × 867dp）各一轮；截图在 `docs/ui-shots/`。
- 4 套风格 × 亮/暗 的概览页各一张；苔绿浅色下 5 个 Tab + 二级页全套。
- 持久化：`am force-stop` 后重开仍是所选风格与亮暗（用「更多」页「当前：X · Y」文案断言）。
- 跟随系统：`cmd uimode night yes/no` 切换系统夜间，App 跟着变。
- ⚠️ 模拟器被厂商锁死横屏（`wm size` 与 `user_rotation` 均无法转成真竖屏），
  “手机竖屏”用等效的 411dp 宽窗口代替，**未在真机上验证**。

### 视觉语言深化：卡片层次 / 状态双编码 / 页面框架 / 图标重画

上一轮把"多风格"的骨架搭好了，但页面的视觉语言还是旧骨架（大白条顶栏 + 同质卡片），
看起来像"四套配色"而不是"一套新语言"。本轮补上这一层。

#### Added
- **卡片三层次 `CardTone`**（`NORMAL` / `SOFT` / `EMPHASIS`）：
  - `NORMAL` = `surface` + 1dp 描边 + 风格 elevation（常规内容卡）；
  - `SOFT` = `surface_container` 无描边无阴影（说明 / 空态：服务未启动·后台常驻中、使用引导、
    未登录、暂无记录）；
  - `EMPHASIS` = `primary_container` 无描边无阴影（本页最该看的那块：概览的**服务地址卡**）。
  - 有底色的面板不加阴影 —— 靠颜色分层，再叠阴影会显脏。
- **状态双编码**：`dot(tone, on)` + `statusChip(value, tone, on)`，
  圆点**实心 = 成立 / 空心 = 未成立**，用在概览服务状态、账号转发状态、记录 OK/ERR 上。
  （满足任务书 §5.2「色彩 + 图标/形状双重编码」，色盲也能分辨。）
- `AppStyle.CONTRAST_PAIRS` 新增 5 组：`on_surface` / `on_surface_variant` 压在
  `primary_container`、`surface_container` 上（强调卡/柔和卡里的文字），以及 `primary` 压
  `surface_container` —— 底色不是 `surface` 的卡单独钉一遍对比度。

#### Changed
- **顶栏与底栏底色从 `surface` 改为 `background`**（与页面同色），1dp 分隔线保留。
  这样"凸起"的只有卡片，层次由卡片承载；旧版三处同色导致整屏一样平。
- `chip()` 从 `TextView` 改为**横向 `LinearLayout`**（要容纳状态点），
  `lp(-2,-2)` 的 wrap 钉在容器上（横幅 bug 的修复不能丢）。
- `linkAction` 新增 `overContainer` 参数：强调卡内部（卡底本身是 `primary_container`）时
  按钮底改 `surface`，否则和卡同色、只剩一行字飘着。
- 删掉已无引用的 `chipDanger`（概览的"服务已停止"改用 `statusChip` 带空心点）。
- **落日·暗色的 `primary_container` 由 `#7A2E10` 调深到 `#6E2607`**：
  原值下"说明文字 / 强调卡底"只有 4.53:1，太贴下限；改后 5.19:1，其余组合都 >6。

#### 重画图标（矢量，仍无位图）
- `ic_dashboard`（2×2 圆角方块）、`ic_account`（头+肩）、`ic_models`（数据圆柱）、
  `ic_history`（表盘+指针）、`ic_more`（三点）：统一 **24dp 视口 + 1.7dp 描边 + 圆头圆角**，
  颜色仍是占位资源、实际由 `setTint()` 按当前风格刷。

#### 桌面图标改成自适应图标（用户拍板：双向箭头 + 靛蓝底）
原图标是 108dp 满幅方块（硬编码 `#4F46E5` + 一个「W」形标记），且**没做自适应图标** ——
Android 8+ 会当 legacy 图标塞进遮罩里再缩小一圈，看起来总比别人的图标小。
- `mipmap-anydpi-v26/ic_launcher.xml`（新）：adaptive-icon = background + foreground + monochrome；
- `drawable/ic_launcher_background.xml`（新）：满幅纯靛蓝；
- `drawable/ic_launcher_foreground.xml`（新）：白色「双向箭头」（请求出去 / 响应回来），
  图形宽约 54/108 = 画布 50%，**完全落在中间 72×72 安全区内**，任何遮罩都不会被切；
- `mipmap-anydpi/ic_launcher.xml`（新）：API 24–25 回落用的满幅方形（图形更大）；
- 删除 `drawable/ic_launcher.xml`（旧的「W」标记）；manifest 改 `@mipmap/ic_launcher`。
- `monochrome` 复用前景层，支持 Android 13+ 的「主题图标」（系统取 alpha 按壁纸配色）。
- ⚠️ 桌面图标**不能跟着 App 内风格切**（要挂多个 `activity-alias` 动态启用，属黑魔法），
  所以固定靛蓝当招牌色。

#### 验证（模拟器实测 + 像素取样）
- `gradlew.bat assembleDebug --offline` 通过；`logcat -b crash -d` 为空。
- 4 套风格 × 亮/暗 的概览页各一张；靛蓝深色下另截账号页 / 更多页；截图 `docs/ui-shots/v2-*.png`。
- **像素取样确认**（不靠肉眼，缩略图分不出 `#F7F7FC` 与 `#FFFFFF`）：
  顶栏 `#F7F7FC`（=background）、柔和卡 `#F0F0F8`（=surface_container）、
  强调卡 `#E6E7FF`（=primary_container）、状态点为"红环 + 白心"（空心生效）。
- **桌面图标**：`aapt2 dump badging` 显示 icon 解析到 `res/mipmap-anydpi-v26/ic_launcher.xml`
  （真的用上了自适应图标，没退回 legacy）；再从系统「应用信息」页截图，确认渲染为
  **靛蓝圆角方形 + 白色双向箭头**，图形大小正常（没被 legacy 那样缩小）。
  ⚠️ API 24–25 的回落分支（`mipmap-anydpi/`）**没法验证** —— 手上只有 API 32 的模拟器，
  且 MuMu 的桌面是它自己的精简桌面、不显示本应用，最终呈现仍以真机为准。

### 收尾四件：二级页返回 / 搜索空态 / 弹窗配色 / 更多页层次

多风格与视觉语言做完后巡了一遍还剩什么，挑出四处「现在的界面确实有小毛病」的补掉。

#### Added
- **二级页顶栏的「← 返回」**（`backAction`）：二级页原来**只有**系统返回键这一个出口，
  纯小白不一定知道那个键，容易卡在「保活设置 / 外观风格」页上。
  返回键放在标题**上方**（不是左侧）—— 左侧会把标题挤得与内容区左边缘错位。
- **模型页搜索无结果时的空态卡**（`SOFT`）：原来过滤只是把卡片 `GONE`，
  用户打错一个字就是**整页空白**，会以为 App 坏了。
- **`confirmDialog()`：统一风格的确认弹窗**。原来 4 个弹窗（国际服登录 / 切未开发区域账号 /
  删除账号 / 粘贴回调输入）都用 `AlertDialog.Builder(this).setTitle(...)`，走的是**平台主题**，
  配色来自 `colorAccent`（写死在 `values/colors.xml` 的靛蓝）—— 切到苔绿/落日/石墨之后，
  弹窗还是靛蓝高亮 + 系统灰底，和 App 完全脱节。
  现在标题/正文/按钮全部自己画，窗口底也换成当前风格的 `surface` + 圆角。
- `action()` 新增 `danger` 参数：删除账号的确定键走 `error` 色描边
  （破坏性操作不该长得和普通"确定"一样）。不给实心红底 —— 色板没有 `on_error`，
  浅色的 error 配白字在深色风格下会看不清。

#### Changed
- 「更多」页的应用说明 / 致谢 / 版权与免责声明改用 `CardTone.SOFT`（说明性质），
  与「外观」「保活」两个带操作的入口卡（`NORMAL`）区分开 —— 原来同一个 App 里两套判断标准。
- 粘贴回调的输入框补上 `surface_container` 底 + `RADIUS_CONTROL` 圆角，
  不再用平台那根下划线。

#### 验证（模拟器实测）
- 构建 `assembleDebug --offline` 通过；连续操作后 `logcat -b crash -d` 为空。
- 「← 返回」：二级页可见，点它回到「更多」✓（截图 `check-01-subpage-back.png`）。
- 搜索空态：输入 `zzzz` → 空态卡出现 ✓（`check-02-search-empty.png`）。
- 弹窗配色：切到「落日」后弹窗的描边键与实心键都是**落日橙**、窗口底是暖白圆角 ✓
  （`check-03-dialog-sunset.png`）。
- 更多页层次：应用说明卡变柔和层、外观卡仍是描边卡 ✓（`check-04-more-soft-cards.png`）。
- 另外实测排掉两个怀疑点：模型页搜索框高 **49dp**（达标）；
  系统字号 **1.3 倍**下文字正常换行、没被固定高度控件裁切（`check-font13-overview.png`）。

### 再加三件：占比条 / 端点复制 / 加载态

#### Added
- **记录页「模型消耗汇总」每行加占比条**（`shareBar`）：原来只有「总 N · 输出 M」两列数字，
  扫不出谁吃得多。条形按**相对最大的那组**画（不是占总量）—— 模型一多，占总量的话每条都只剩一小截，
  反而看不出差别。用 weight 分两段实现，不引任何依赖；`max<=0` 有除零保护。
- **概览「使用引导」的 3 个端点各配「复制」**：复制的是**完整 URL**
  （`http://127.0.0.1:8788/healthz` 这种，可直接贴浏览器/curl），提示里也会把 URL 念出来。
- **两处反馈空档**：
  - 「刷新积分」时数值位显示「…」、按钮变「刷新中…」；
  - 启停服务时状态 chip 与按钮同时变「启动中…/停止中…」，按钮置灰禁用（防连点）。

#### Changed
- 积分刷新从"重建页面"改为**原地更新**（新增 `quotaApply` 句柄）：
  `render()` 会 `removeAllViews()` 重建内容区，**滚动位置被重置到页首** ——
  实测后果是"积分与用量"卡在视口外，加载态的「…」一次都没被看见。
  现在只改那几个 TextView，页面不重建 → 滚动位置不丢、也不闪。
- `metric(label, value)` → `metricOf(label, valueView)`：值控件改由调用方持有，
  否则没法原地改数值（`metric` 已无引用，直接替换）。
- `render()` 里顺手清掉 `quotaApply`，避免旧页面的控件被句柄一直持有。

#### 验证（模拟器实测）
- 端点复制：点「使用引导」最后一行的复制，去模型页搜索框粘贴 → 得到
  `http://127.0.0.1:8788/healthz` ✓（`check-06-endpoints.png`）。
- 启停加载态：点「启动服务」的瞬间截到 chip 与按钮同时显示「启动中…」、按钮置灰；
  3 秒后 chip 变「服务运行中」；收尾点「停止服务」→「服务已停止」✓（`check-07a-*.png`）。
- 积分刷新：截到「刷新中…」+ 三个「…」，且**页面仍停在「积分与用量」卡上**；
  完成后原地变成 2436 / 8200 / 已签·+150/日，滚动位置依旧没丢 ✓（`check-07b-*.png`）。
- **记录页占比条（真实数据验证）**：原本以为 `UsageStore` 是空的、还打算请用户发一次请求去造数据，
  结果打开记录页发现**历史记录一直都在**（glm-5.2 总 248627 / DeepSeek-V4-Flash 总 1696）。
  上一轮我直接下了"没数据"的结论、没去看页面 —— 记录在这里更正。
  实测两组量级差 150 倍：长条铺满、短条缩成一个小点，一眼看出谁吃得多 ✓
  （`check-05-records-before.png`）。**最终没花用户任何额度。**
- 短条**不做最小宽度钳制**：那会把"极小"画得比实际大；具体数字就在同一行，够用了。
- ⚠️ 仍**没验证**的是**空态**（无记录时那句「暂无记录」）—— 现在存储里有数据，
  要测它就得先清掉用户的用量记录，不做。

---

## [0.2.0] - 2026-09-23

### 新增 UI 全面重做任务书（仅文档，未改代码）

用户要求：UI 全面重做（不再模仿 WorkBuddy），但**UI 由另一个 AI 负责**，
本会话只负责**写需求与提示词**，不动 `MainActivity.kt`。

#### Added
- **`docs\UI重做任务书.md`（新）**：给 UI AI 的完整需求 + 可复制的提示词。
  - 硬约束：零新依赖（仅 okhttp 4.12.0）、零布局 XML、颜色必须走 `values`/`values-night` 资源。
  - 信息架构保持不变（5 Tab + 保活二级页），并列出**易被误删的功能性细节**：
    API Key 默认打码、服务默认关闭的空态说明、国际服「未开发」标注与确认弹窗、
    `chip()` 里的 `lp(-2,-2)`（修 chip 被拉满的 bug）、底栏点击区挂外层容器。
  - 设计要求：浅色/深色双份、手机竖屏+平板横屏、触控 ≥48dp、≥5 档字号、状态一眼可见、
    对比度 ≥4.5:1；鼓励重新定义色板与视觉语言。
  - 现成验证流程（构建/装机/`uiautomator dump`/截图/`cmd uimode night`/`wm size`）+ 6 条历史踩坑。

#### 依据（本会话实测核对，非照抄文档）
- 构建 `gradlew.bat assembleDebug --offline` **通过**；装机版 `versionName 0.1.0`。
- `logcat -b crash -d` 为空；`uiautomator dump` 确认概览页渲染正常（服务停止态正确）。
- 依赖确认：`app/build.gradle.kts` 只有 okhttp 4.12.0；`res\layout` 目录**确实不存在**。
- 启动自检**实为 7 个**（第 116–134 行），此前文档脚注里写的「六个」已过时，任务书中按 7 个写。
- 底栏坐标实测：y≈1243，中心 x≈344/1032/1720/2408/3096。

---

## [0.1.0] - 2026-09-23

### 保活设置独立成页 + 一键配置

用户要求：「保活功能单独弄个设置，最好有个按钮自动让用户设置保活」。

#### Added
- **`KeepAlive.kt`（新）**：保活体检 + 一键配置。
  - `check(ctx)`：逐项状态（电池优化白名单 / 通知权限 / 通知渠道 / 精确闹钟 / 两项需自查）
  - `rom()` / `romFor(...)`：ROM 识别，**先看 ROM 特征属性再回落品牌名**
  - `romGuide(rom)`：各 ROM 的实际菜单路径
  - `openBatteryWhitelist` / `openExactAlarm` / `openAppNotificationSettings`
- **保活设置二级页**（`更多` → 「打开保活设置」）：总状态卡 → 一键配置 → 逐项清单 →
  本机 ROM 引导（含「复制这些路径」）。

#### Changed
- 「更多」页新增**保活入口卡**（带 `N 项待开启` 提示）。
- 概览页原有「检查保活设置」按钮（弹对话框）改为**跳转到新的保活设置页**。

#### Removed
- `MainActivity` 里三个旧函数（被 `KeepAlive` + 新页面取代）：
  `keepAliveIssues()` / `showKeepAliveDialog()` / `requestIgnoreBatteryOptimizations()`。

#### 关键设计：为什么不叫「一键保活」
Android **没有**打开厂商私有页面（自启动/省电策略/后台弹出）的公开接口，任何 App 都做不到
替用户勾选。所以把项分成：
- **可一键**（有公开 Intent）：电池优化白名单、精确闹钟、通知权限
- **只能引导**（厂商私有）：自启动、省电策略 → 给本机 ROM 的路径让用户照着点

界面照这个分类展示，用户看到的是「能点的按钮 + 剩下几步照做」，而不是一个假装全能却
静默失败的按钮。**一次只跳一个系统页面**（连弹会互相顶掉）。

#### 改了哪些文件
| 文件 | 改动 |
|---|---|
| `app/src/main/java/com/example/traework2api/KeepAlive.kt` | 新增 |
| `app/src/main/java/com/example/traework2api/MainActivity.kt` | 新增 `keepAlivePage()` + 二级页路由（`showKeepAlive` / `onBackPressed`）；「更多」加入口；删三个旧函数 |

#### 验证（实测）
- 「更多」页显示「后台保活设置 · 2 项待开启」；进页后标准项自动检出
  电池优化白名单 ✓ / 通知权限 ✓，2 项厂商私有项显示「需手动」。
- ROM 识别在模拟器（Samsung、无厂商属性）**正确回落到「其它 Android」**，非盲目默认。
- **返回键**从保活页回「更多」而不退出 App。
- 回归：聊天流式、服务启停正常；`logcat -b crash` 为空。
- 自检新增 ROM 分支断言，含**一加跑 ColorOS 时靠属性纠正**这一交叉场景。

---

## [0.1.0] - 2026-09-23

### 支持 stream:false 非流式聚合

#### Added
- **`LocalFakeServer.aggregateChunks()`** + `stream:false` 分支支持。
  **为什么**：上游（Trae）只认流式、内部也只能流式拿数据，以前客户端发 `stream:false`
  拿到的**仍是 SSE**，严格按 OpenAI 规范解析的客户端会报错。现在聚合回一个标准
  `chat.completion` 一次性返回。

#### Changed
- `streamingChat()` 在**输出端**分叉：`stream:true` 照旧走 SSE（**行为完全没变**）；
  `stream:false` 不写 SSE 头，帧先攒着、结束后聚合一次性写 JSON。
- ⚠️ 关键顺序：`wantsStream` 必须在 **`prepareBody` 之前**读 ——
  `prepareBody` 会把 `stream` **原地改成 true**（上游只认流式），改完就看不到客户端原意了。

#### 聚合规则（每条都有踩坑理由）
- `delta.content` / `delta.reasoning_content` **逐帧拼接**（只取最后一帧会丢字）
- `delta.tool_calls` 按 `index` 累积：`name` 取首个非空、`arguments` **逐帧拼接**
  （OpenAI 分片发送；只取最后一帧会得到半截 JSON）
- `finish_reason` 取**最后一个非空**值（中途帧是空串）
- 有 `tool_calls` 时补 `content:""` 并把 `finish_reason` 归一为 `tool_calls`

#### Added（自检）
- `LocalFakeServer.selfCheck()` 覆盖聚合：逐帧拼接、`reasoning_content`、
  `finish_reason` 取值、`usage` 带出、**工具调用分片合并**
  （钉住"必须合并成 1 条且参数拼全"，防止退化成覆盖）。

#### 改了哪些文件
| 文件 | 改动 |
|---|---|
| `app/src/main/java/com/example/traework2api/LocalFakeServer.kt` | 新增 `aggregateChunks()`；`streamingChat()` 加非流式分支；自检 |

#### 验证（实测）
- 普通非流式 → 完整 `chat.completion`：`content:"非流式"`（逐帧拼对）、
  `reasoning_content` 保留、`usage` 带出、`object` 是 `chat.completion`。
- 非流式 + 工具调用 → `arguments` 拼成**合法 JSON** `{"city": "北京"}`、
  `finish_reason:"tool_calls"`、`content:""`。
- **回归**：流式（`delta.content` + `[DONE]`）、chunked（Chatbox 方式）、
  `/v1/models` 免鉴权、启动自检全部正常，`logcat -b crash` 为空。

---

## [0.1.0] - 2026-09-23

### 修复 chunked 请求体（Chatbox 空气泡）+ 移除内置 WebView 登录

#### Fixed
- **Chatbox 发消息只得到空气泡（严重，等于用不了）**。真凶：**Chatbox 用
  `Transfer-Encoding: chunked` 发请求**（不带 `Content-Length`），而网关只读 `Content-Length`
  → body 读成空串 → 上游没有 `messages`、不生成任何内容 → 客户端空气泡。
  实测日志铁证：`POST /v1/chat/completions (len=0, chunked=true, TE=chunked, …)`。
  **为什么之前没发现**：`curl` 默认发 `Content-Length`，永远踩不到这条路径 ——
  教训是**别只用 curl 验收 HTTP 服务**。修复：新增 `readChunkedBody()` 解析分块体
  （按字节拼接，中文一字多字节不能按字符切；兼容 chunk 扩展与末块）。

#### Removed
- **`LoginWebActivity.kt` 整个文件** + manifest 声明 + `openLogin()` 开窗逻辑
  + `REQ_LOGIN` + `onActivityResult()`（用户要求"只要链接登录就行"）。
  **为什么**：它依赖页面里的 **JS 请求回调**（不是导航），`WebViewClient` 拦不到；
  那条 JS 还会被页面第三方 SDK 超时打断 → 部分网络下必失败。

#### Changed
- `openLogin()` 改为**跳账号页 + 复制登录链接**（三个登录入口共用）。
- 登录卡标题：「登录（推荐：浏览器 + 粘贴回调）」→ **「登录（浏览器 + 粘贴回调）」**
  —— 不再是"推荐"，而是唯一方式。
- `TraeAuthApi` 类注释同步（回调不再由 WebView 拦截）。

#### Added
- `LocalFakeServer.selfCheck()` 覆盖 `readChunkedBody`：分块解析 + 中文多字节切块。
- `TraeAuthApi.selfCheck()` 覆盖**回调链接解析**：登录现在只有这一条路，
  链接解析坏了 = 用户彻底进不去。钉住：无 `refreshToken` 不解析、有则解出、
  **非本机地址不算合法回调**。

#### 改了哪些文件
| 文件 | 改动 |
|---|---|
| `app/src/main/java/com/example/traework2api/LocalFakeServer.kt` | 新增 `readChunkedBody()`；识别 `Transfer-Encoding: chunked`；自检 |
| `app/src/main/java/com/example/traework2api/MainActivity.kt` | 删 `openLogin` 开窗/`REQ_LOGIN`/`onActivityResult`；改跳账号页+复制链接；登录卡文案 |
| `app/src/main/java/com/example/traework2api/TraeAuthApi.kt` | 注释同步；自检补回调链接解析 |
| `app/src/main/java/com/example/traework2api/LoginWebActivity.kt` | **删除** |
| `app/src/main/AndroidManifest.xml` | 删 `.LoginWebActivity` 声明 |
| `交接文档.md` | 新增 §5.16；§2 文件表标注删除 |

#### 验证（全部实测）
- 原始 socket 发 chunked 请求 → 正常返回 `delta.content`（修前是空气泡）。
- **Chatbox 实机发消息正常回复**（用户确认）。
- `dumpsys package` 的 Activity Resolver Table **只剩 `MainActivity` 一个 Activity**
  → WebView 登录窗真的没了（不只是没入口）。
- 登录卡三按钮正常渲染；主链路（chunked 聊天）无回归；`logcat -b crash` 为空。

#### 已知未修
- **`max_tokens` 仍未处理**：实测传 `22` 上游照样跑 128 token。
  与本次空气泡**无关**（用户未设上限），但客户端设的输出上限目前不生效 —— 待定。

---

### UI 视觉重构（不碰业务逻辑）

**范围**：只动视觉层与资源。`render()` 的 Tab 路由、各页数据读取
（`TraeAuthStore` / `TraeUpstream` / `UsageStore` / `ModelsRepo`）一行未动。
未引入任何依赖（项目仍只有 okhttp 4.12.0）、未引入任何布局 XML。

#### Added
- **design token 收口到 `MainActivity.companion`**：圆角三档（`RADIUS_CARD` 16 / `RADIUS_CONTROL` 12 /
  `RADIUS_PILL`）、间距（`GAP` 12、`PAGE_PAD_*`、`CARD_PAD`）、字号（`FS_TITLE` 22 / `FS_METRIC` 24 /
  `FS_CARD_TITLE` 17 / `FS_BODY` 15 / `FS_VALUE` 14 / `FS_CAPTION` 13 / `FS_CHIP` 12）、
  内容限宽 `CONTENT_MAX_DP = 640`。页面里不再写尺寸字面量。
- **内容限宽居中**：`scroll()` 与顶部栏内层统一走 `contentWidth()`。
  平板横屏（3440×1312）下内容限 640dp 居中，不再让一行文字横跨整个屏幕；手机竖屏（屏宽 < 640dp）不受影响。
- 新增 helper：`mono()`（等宽：服务地址 / 模型 id / 时间戳）、`metric()`（指标块：标签在上数值在下）、
  `divider()`（1dp 分隔线）、`searchInput()`。
- 新增 chip 语义封装：`chipOk` / `chipWarn` / `chipDanger` / `chipInfo`，替代调用处手配颜色对。
- 顶栏、底栏各加 1dp 分隔线（原来只靠背景色差，分层不清）。
- 概览页「服务地址」升级为强调卡：等宽字体 + 主色 + 一键复制。
- 记录页时间戳改等宽字体并右对齐，一列扫下来是对齐的。
- 更多页「应用说明」卡显示版本号（取自 `PackageManager`，不依赖 AGP 的 BuildConfig 开关）。

#### Changed
- **底部导航选中态重做**：由「1/5 屏宽的整块色板」改为
  「外层 `LinearLayout` 撑满 1/5 宽（保证点击区）+ 内层 `TextView` 包住图标与文字，胶囊贴在内层」。
  胶囊宽度由内容决定，手机竖屏与平板横屏都合适。点击监听挂在外层容器上。
- **本地 API Key 默认打码**，点「显示 / 隐藏」切换（防截图与旁人泄露），复制按钮保留。
- `modelsPage()` 收口到 `scroll {}`（原先自己抄了一遍 `20,16,20,24` 内边距，改 `scroll` 时会漏掉它）。
- `labelValue()` 左列由死宽 `96dp` 改 `minWidth = 96dp`，长标签自动撑开不再被挤。
- `section()` 由 16sp 深色改 14sp 灰字加字距 —— 原先与卡片标题（17sp）几乎分不出层级。
- 「当前可用积分」由 caption 小字改为 24sp 主色数值；权益额度 / 今日签到改为并排指标块。
- 卡片间距统一走 `card()` 默认 `GAP = 12`（原先调用处手传 8 / 10 / 12 混用）。
- 三处重复的 `getSystemService(CLIPBOARD_SERVICE)` + `setPrimaryClip` 收口到 `copyToClipboard()`。

#### Fixed
- **chip 在竖直容器里被拉成整条横幅**：实测 `bounds=[43,246][3397,314]`，横跨整屏。
  在 `chip()` 内显式 `layoutParams = lp(-2, -2)` 钉死为 wrap。
- **改色需要改两处**：`tw_*` 与 `wb_*` 两套色值完全相同，改主题色时漏一处就会主题与界面不同步。
  现已合并为 `wb_*` 一套，主题 `Theme.TraeWork2API` 也改读 `wb_*`。
- 顶部栏与内容区在限宽后左边缘错位（顶栏未限宽）——已让顶栏内层同样走 `contentWidth()` 对齐。
- `onCreate` 底栏注释写着「4 Tab」，实际由 `Page.entries` 驱动共 5 项 —— 注释已更正。

#### Removed
- `values/colors.xml` 与 `values-night/colors.xml` 中的 `tw_*` 共 7 个重复色值。
- `values/styles.xml` 中三条零引用死样式（已 grep 确认全工程零引用）：
  `WbText.Caption` / `WbBottomNavItem` / `WbStatusChip`。
- `WbText.Title` 从 XML 搬进代码（`FS_TITLE` + `sans-serif-medium`），
  现 XML 只剩主题样式，字号只有一个来源。

#### 改了哪些文件
| 文件 | 改动 |
|---|---|
| `app/src/main/java/com/example/traework2api/MainActivity.kt` | design token、helper 组件库、五个页面视觉结构 |
| `app/src/main/res/values/colors.xml` | 删 `tw_*`，只留 `wb_*` |
| `app/src/main/res/values-night/colors.xml` | 同上（深色值） |
| `app/src/main/res/values/styles.xml` | 删三条死样式，主题改读 `wb_*` |
| `app/src/main/res/values-night/styles.xml` | 主题改读 `wb_*` |
| `docs/UI现状清单.md` | 重写为「设计规范 + 原 11 条不一致逐条处置对照表」 |

#### 验证（全部实测，非推断）
- 离线构建通过：`.\gradlew.bat assembleDebug --offline`。
- 装机后 `logcat -b crash -d -t 20` 输出为空（五个启动自检全过）。
- **浅色 5 页**逐页截图确认；**深色**实测概览页 / 账号页（卡片、chip、胶囊、主色文字均正常）。
- **手机竖屏**（`wm size 1080x2340` + `wm density 420`）与**平板横屏**（3440×1312）各跑一轮，
  两种屏幕下底栏胶囊、内容限宽、chip 宽度均正确。

### 服务默认关闭（安全默认值）

**范围**：只改「本地服务什么时候开始监听」。转发逻辑、鉴权、账号、UI 组件库均未动。

#### Changed
- **删掉 `onCreate` 里的自动启动**：原来 `LocalFakeServer` 构造完直接 `it.start()`，
  等于**装上并每次启动就监听 8788**（`0.0.0.0`）。现在只构造、不启动。
  **为什么**：这是个长期驻留的本地端口，默认不监听 = 用户没主动开时不会有任何端口暴露；
  也让"暴露网关"这件事变成用户**显式**的选择。
- **概览页新增「服务未启动」空态卡**（仅未运行时显示）：写清"默认关闭、点「启动服务」才监听、
  不开启时客户端连不上"。**为什么**：否则用户看到服务地址却连不上，会以为坏了。
- **每次启动 App 都是关闭态**（不持久化"上次是开的"）。**为什么**：用户要求"必须手动开启"；
  持久化会把"上次开过"变成隐式自动启动，与意图相反。

#### Added
- `MainActivity.kt` 中针对该行为的注释（`onCreate` 与概览页），
  明确写**不要**把 `it.start()` 加回去 —— 那是本设计的反方向。

#### Fixed
- 无（本次不是修 bug，是改默认值）。

#### 改了哪些文件
| 文件 | 改动 |
|---|---|
| `app/src/main/java/com/example/traework2api/MainActivity.kt` | 删 `onCreate` 的 `it.start()`；概览页加未启动空态卡 |
| `docs/UI现状清单.md` | 概览页结构补「服务未启动」空态卡 |
| `交接文档.md` | 新增 §5.14（含实测证据与排查坑） |

#### 验证（全部实测，非推断）
- 装机后**不点启动**：`curl /healthz` → `curl_exit=7`（连接被拒）；
  `/proc/net/tcp6` 中 `:2254` **无 LISTEN（st=0A）**。
- 点「启动服务」→ `http=200`；`/proc/net/tcp6` 出现 `[::]:2254 st=0A LISTEN`（uid 10034 = 本 App）。
- 点「停止服务」→ 再次连不上；**再点启动正常**（端口可复用，无 EADDRINUSE）。
- **杀进程重开 → 回到关闭态**，概览页正确显示「服务未启动」。
- 手动开启后 **CN 聊天无回归**（流式 `delta.content` + `[DONE]` 正常）。
- `logcat -b crash -d -t 15` 为空；五个启动自检全过。

### 保活（前台服务）+ 默认模型改便宜

用户要求：「要加保活功能」+「不要用太贵的模型，要积分便宜的模型」。

#### Added
- **`Gateway.kt`（新）** —— 网关业务持有者：构建 `LocalFakeServer`、装配 cred/failover provider、
  持有 `tokenLock`。**只用 `applicationContext`**（provider 捕获 Activity 会变成长驻内存泄漏）。
- **`GatewayService.kt`（新）** —— Android 保活机制，**两层共 9 项**（见下）。
- `Gateway.selfCheck()`：钉住**本地 API Key 稳定且非空**（一旦变成"每次取值都变"，
  所有已配置的客户端全 401，且现象是"昨天能用今天不能"，极难定位）。

**保活第一层（标准 Android，原生系统够用）**：前台服务 + 常驻通知、`PARTIAL_WAKE_LOCK`、
`START_STICKY`、`stopWithTask="false"`。

**保活第二层（国产 ROM 适配，真机命门）** —— 参考 `reference/WorkBuddy2API-Android` 全套对齐。
**为什么必须加**：厂商省电策略会**无视 START_STICKY 直接强杀**前台服务，只有技术层不够。
- **`onTaskRemoved`**：划掉最近任务时立刻拉回；Android 12+ 禁止后台启动前台服务，
  被拦时立刻挂 **5 秒精确闹钟**兜底（闹钟唤醒属系统回调，不受该限制）。
- **AlarmManager 看门狗（15 分钟）**：只有 `setExactAndAllowWhileIdle` 能在 Doze 下唤醒进程。
  间隔**别调小** —— 更密会被 ColorOS 判为异常唤醒而拦截，反而更不可靠。
- **`should_run` 持久化用户意图**：区分"用户关了"vs"被杀了"，
  否则看门狗/onTaskRemoved 会把服务拉回来 → "我都关了它怎么又自己开了"。
- **电池优化白名单引导** + **保活体检面板**（界面侧）：品牌 ROM 的正门是白名单，
  WorkBuddy 原话"真正的保命线是电池优化白名单"，比所有技术手段都管用。
- 唤醒锁从**无限期**改为 **10 分钟超时 + 看门狗续期**：长时间死锁会被 ROM 判为
  "异常耗电目标"**优先清理**，与保活初衷相反。

#### Changed
- **server 不再归 `MainActivity`**：`onDestroy` 不再 `stop()`（并加注释说明别补回去）。
  **为什么**：保活的全部意义就是"Activity 没了它还得活"。
- `tokenLock` 由 Activity 字段改为 `Gateway.locked { }`，MainActivity 的主动续期**共用同一把锁**
  （refresh token 是轮换的，两个来源并发续期会让先换到的那个失效）。
- **`TraeUpstream.DEFAULT_MODE`：`glm-5.2` → `DeepSeek-V4-Flash`**（用户要求"别默认用贵的"）。
  只影响**请求没带 model** 的情况；客户端显式指定不受影响。
- 概览页：运行时新增「后台常驻中」说明卡（停止路径：点「停止服务」或通知栏「停止」）。

#### Removed
- `MainActivity.getOrCreateLocalApiKey()`（挪进 `Gateway`，避免两处各存一份 key 逻辑）。

#### 改了哪些文件
| 文件 | 改动 |
|---|---|
| `app/src/main/java/com/example/traework2api/Gateway.kt` | 新增 |
| `app/src/main/java/com/example/traework2api/GatewayService.kt` | 新增 |
| `app/src/main/java/com/example/traework2api/MainActivity.kt` | 去掉 server/tokenLock，改走 Gateway + GatewayService；概览页空态/常驻态 |
| `app/src/main/java/com/example/traework2api/TraeUpstream.kt` | `DEFAULT_MODE` 改 `DeepSeek-V4-Flash` |
| `app/src/main/AndroidManifest.xml` | 7 个权限 + `GatewayService` 声明（`specialUse` / `stopWithTask=false`） |
| `交接文档.md` | 新增 §5.15（含实测证据、未验到项、已知取舍） |
| `docs/UI现状清单.md` | 概览页结构补「后台常驻中」卡 +「检查保活设置」入口 |

#### 验证（全部实测）
- 启动后 `isForeground=true foregroundId=8788`；`dumpsys power` 看到
  `PARTIAL_WAKE_LOCK 'traework2api:gateway-wakelock'`；通知 id=8788 在列。
- **看门狗确实排上了**：`dumpsys alarm` 可见
  `tag=*walarm*:com.example.traework2api.WATCHDOG`、`type=ELAPSED_WAKEUP`、
  `exactAllowReason=permission`、`whenElapsed≈+15min`，并带
  `temporaryAppAllowlistDuration=10000`（系统给的 10 秒唤醒白名单 —— 正是 Doze 下能拉起服务的原因）。
- **按 Home** → `healthz` 200。
- **`am kill` 杀不掉它**（前台服务把进程提到不可回收优先级 —— 这本身就是保活生效的证据）。
- **`kill -9 <pid>`（真杀）→ 约 5 秒后系统重建**（pid 26030→26356、`healthz` 200），
  日志可见新进程打出 `GatewayService: 唤醒锁已持有` → START_STICKY 的 null-intent 重启；
  重建后看门狗**重新排上**，且 pending 只有 1 条（`FLAG_UPDATE_CURRENT` 正确替换，**无重复闹钟**）。
- **点「停止服务」**：`curl_exit=7`；service records=0；通知 0；`should_run=false`；
  日志 `看门狗已取消`，`dumpsys alarm` 中该条只剩 `reason=alarm_cancelled` 的**历史**记录、
  **pending 列表已无 WATCHDOG** → **不会被"关了又自己开"**。
  唤醒锁：`dumpsys power` **活跃**列表 size=1（只剩系统锁）→ **无泄漏**。
- **`should_run` 默认 false**（装机后该 prefs 文件根本不存在）→ 杀进程重开仍是关闭态。
- **保活体检闭环**：对话框显示 `✗ 未加入电池优化白名单` + 3 项 ✓ →
  点「去开白名单」跳到系统 `RequestIgnoreBatteryOptimizations` 弹窗 → 点「允许」→
  `dumpsys deviceidle whitelist` 出现 `user,com.example.traework2api,10034` →
  回 App 按钮变成 **「保活设置：全部正常」**。
- `model:""` 的空请求实测落到 `DeepSeek-V4-Flash`（记录页 `in 7 · out 245`）；
  `model:"DeepSeek-V4-Flash"` 显式请求也正常返回。
- `logcat -b crash` 为空。

#### 没验到的（如实说）
- `stopWithTask="false"` + `onTaskRemoved` 的「划掉最近任务」路径**没能用 adb 稳定驱动**
  （`am` 无 `task remove`；`input keyevent 187` 在该模拟器上打不开最近任务）。
  代码与声明（含精确闹钟兜底）都已就位，但属**未实测** ——
  **真机首次使用请自己划一次最近任务确认**。

#### 已知取舍
- **保活强度 = 耗电**：第二层（唤醒锁 + 看门狗）本质是拿续航换存活率。
  用户明确要求"真机长期跑"，故按 WorkBuddy 全套实现；若日后嫌耗电，
  最小回退是把看门狗间隔调大、或去掉唤醒锁（代价是 MIUI 上可能被冻结）。
- `Notification.Builder.addAction/setPriority` 有弃用告警：本项目**无 androidx**，
  只能用平台 API（与 WorkBuddy 一致），警告无害。
- **`/v1/models` 列表没删贵模型**（仍是"菜单"，选哪个由客户端决定；用户没要求删）。
- **未做悬浮球**（WorkBuddy 的可选加固）：其源码自己写明"挡不住厂商强杀"，
  收益最低而代码量最大（500 行自绘悬浮窗 + 悬浮窗权限），故跳过。

---

## 记录约定

- 每次动代码后**在本文件顶部对应版本下追加**，不覆盖历史。
- 只用 Added / Changed / Fixed / Removed 四类，写清「为什么」而不只是「做了什么」。
- 有实测证据的写进「验证」小节；只是推断的**别写成已验证**。
- 顺手把 `versionName` / `versionCode` 一起改了的话，记得同步本文件的标题。
