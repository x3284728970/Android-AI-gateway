package dev.aigw.core.provider.trae

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.provider.AggregatedChatCall
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.CreditInfo
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.FailedChatCall
import dev.aigw.core.provider.LineTransformStream
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderActionResult
import dev.aigw.core.provider.ProviderCapability
import dev.aigw.core.provider.ProviderHooks
import dev.aigw.core.provider.ProviderModel
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.QuotaPack
import dev.aigw.core.provider.StreamFailureChatCall
import dev.aigw.core.provider.StreamingChatCall
import dev.aigw.core.provider.UpstreamError
import dev.aigw.core.provider.WebLoginSupport
import dev.aigw.core.provider.WebLoginTicket
import dev.aigw.core.provider.isStreamingBody
import dev.aigw.core.provider.queryParam
import dev.aigw.core.provider.requestedModelOf
import dev.aigw.core.store.KeyValueStore
import dev.aigw.core.util.newCompletionId
import java.util.concurrent.ConcurrentHashMap

/**
 * Trae 国内版 SOLO 通道。
 *
 * 上游是私有协议（`llm_utils_chat` + 自定义 SSE 事件），所以这里承担最重的转换：
 * 请求体由 [TraePayload] 改写，响应流由 [SoloSseParser] + [OpenAiSseTranslator] 翻译成 OpenAI SSE，
 * 非流式则由 [OpenAiAggregator] 聚合。对网关来说它和别的 provider 没有区别。
 */
class TraeProvider(
    private val store: KeyValueStore,
    private val version: () -> TraeVersion,
    private val hooks: ProviderHooks = ProviderHooks(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    /**
     * `create_agent_task` 的 AES-256-GCM 根密钥（32 字节），**由使用者自行提供**。
     * 缺省为 null：该通道不可用，AUTO 模式下退回 `llm_utils_chat`。
     */
    private val agentTaskKey: (() -> ByteArray?)? = null,
    private val chatTransport: TraeChatTransport = TraeChatTransport.AUTO,
    /** 区域 → agent host；缺省用 [TraeRegion.agentHost]，仅供测试指向本地 stub。 */
    private val agentHost: ((TraeRegion) -> String)? = null,
) : Provider, WebLoginSupport, dev.aigw.core.provider.RegionAwareSupport {

    override val id: String = ID
    override val displayName: String = "Trae"
    override val authKind: AuthKind = AuthKind.WEBVIEW_CALLBACK
    override val capabilities: Set<ProviderCapability> =
        setOf(ProviderCapability.CREDIT_REFRESH, ProviderCapability.CHECKIN)

    // 国内 / 国际两套客户端：上游 host 不同（trae.cn vs trae.ai），按账号区域取用。
    // 网关多线程并发调用 openChat/listModels，reconfigure() 也会并发 clear()，
    // 故必须用 ConcurrentHashMap（普通 HashMap 并发读写会死循环/丢数据）。
    // 缓存键一律用 **host** 而不是区域枚举：国际版还分新加坡/美区两套域名，
    // 用区域当键会让两套账号共用一个 client（后建的那个覆盖先建的 host）。
    private val chatClients = ConcurrentHashMap<String, TraeChatClient>()
    private val authClients = ConcurrentHashMap<TraeRegion, TraeAuthClient>()
    private val checkinClients = ConcurrentHashMap<String, TraeCheckinClient>()
    private val catalogs = ConcurrentHashMap<String, TraeModelCatalog>()

    private fun chatClient(region: TraeRegion, userRegion: String = ""): TraeChatClient {
        val host = TraeUpstream.of(region, userRegion).chatHost
        return chatClients.computeIfAbsent(host) { TraeChatClient(version(), host) }
    }

    private fun chatClient(region: TraeRegion, userRegion: String = ""): TraeChatClient {
        val host = agentHost?.invoke(region) ?: TraeUpstream.of(region, userRegion).chatHost
        return chatClients.computeIfAbsent(host) {
            TraeChatClient(
                version = version(),
                host = host,
                agentTaskKey = { agentTaskKey?.invoke() },
                clock = { nowMillis() / 1000 },
            )
        }
    }

    /** `create_agent_task` 会话号轮换（同一 session_id 最多 3 轮）。 */
    private val agentTaskSessions = TraeAgentTask.Sessions()

    // TraeAuthClient 读取账号自身的 apiHost，不按区域分实例
    private val authClientSingleton: TraeAuthClient get() = authClients.computeIfAbsent(TraeRegion.CN) { TraeAuthClient(version()) }

    @Suppress("UNUSED_PARAMETER")
    private fun authClient(region: TraeRegion): TraeAuthClient = authClientSingleton

    private fun checkinClient(region: TraeRegion, userRegion: String = ""): TraeCheckinClient {
        val host = TraeUpstream.of(region, userRegion).ugHost
        return checkinClients.computeIfAbsent(host) { TraeCheckinClient(version(), host, region) }
    }

    private fun catalog(region: TraeRegion, userRegion: String = ""): TraeModelCatalog {
        val host = TraeUpstream.of(region, userRegion).chatHost
        return catalogs.computeIfAbsent(host) { TraeModelCatalog(chatClient(region, userRegion), nowMillis) }
    }

    /** 客户端版本号变更后重建各客户端，并让模型目录缓存失效。 */
    fun reconfigure() {
        chatClients.clear()
        authClients.clear()
        checkinClients.clear()
        catalogs.clear()
    }

    // ------------------------------------------------------------------ 区域

    /** Trae 两种发行版：国内 trae.cn / 国际 trae.ai。 */
    override fun regions(): List<String> = TraeRegion.entries.map { it.id }

    override fun regionOf(account: ProviderAccount): String? {
        val trae = parseOrNull(account) ?: return TraeRegion.CN.id
        return TraeRegion.infer(trae.domain, trae.apiHost).id
    }

    private fun regionOfAccount(account: ProviderAccount?): TraeRegion {
        val trae = account?.let { parseOrNull(it) } ?: return TraeRegion.CN
        return TraeRegion.infer(trae.domain, trae.apiHost)
    }

    /** 已经解析成 [TraeAccount] 时直接用它的域名判区域，避免再解析一遍。 */
    private fun regionOfAccount(account: TraeAccount?): TraeRegion =
        TraeRegion.infer(account?.domain, account?.apiHost)

    // ------------------------------------------------------------------ 模型

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        val trae = account?.let { parseOrNull(it) }
        val region = regionOfAccount(account)
        val catalog = catalog(region, trae?.userRegion.orEmpty())
        val models = catalog.models(trae)
        return ProviderModelCatalogView(
            models = models.map { model ->
                // get_detail_param 的 display_contact_config 带当前账号/活动下的实时倍率，
                // 优先使用它；旧账号或上游缺字段时再回退本地维护表，避免新模型显示空白。
                val bundled = ModelRates.rateOf(model.id)
                val live = model.liveRate
                ProviderModel(
                    id = model.id,
                    name = model.name,
                    contextWindow = model.contextWindow,
                    extra = buildMap {
                        if (live != null) {
                            put("rate", formatLiveRate(live))
                            put("rateSummary", "当前实付 ${formatLiveRate(live)}")
                            put("rateOrigin", "live")
                            put("rateSource", "上游接口")
                        } else if (bundled != null) {
                            put("rate", bundled.baseLabel())
                            put("rateSummary", bundled.summaryLabel())
                            bundled.discountLabel()?.let { put("rateDiscount", it) }
                            bundled.discountTag?.let { put("rateDiscountTag", it) }
                            put("rateNote", bundled.note)
                            put("rateOrigin", "bundled")
                        }
                    },
                )
            },
            fromFallback = catalog.fromFallback,
            error = catalog.lastError,
        )
    }

    private fun formatLiveRate(value: Double): String =
        "${"%.2f".format(java.util.Locale.US, value).trimEnd('0').trimEnd('.')}×"

    override fun invalidateModelCache() {
        for (catalog in catalogs.values) catalog.invalidate()
    }

    override fun resolveModel(requested: String): String {
        val model = requested.trim()
        if (model.isEmpty() || model == "auto") return TraeConstants.DEFAULT_CONFIG_NAME
        // 去掉 `xxx__dev` 这类内部后缀；查不到目录就原样交给上游判定
        return model.substringBefore("__")
    }

    override fun isInternalModel(id: String): Boolean = TraeModelCatalog.isInternal(id)

    /**
     * 上游域名后缀（代理分流的判定依据），从区域定义推导，避免手写清单与区域脱节。
     *
     * 只列网关自己会出站访问的 host（agent / 额度 / 鉴权）：登录页由系统浏览器打开，不走这里。
     */
    override fun hosts(): List<String> = TraeRegion.entries
        .flatMap { regionHosts(it) }
        .distinct()

    override fun hosts(region: String?): List<String> {
        val target = TraeRegion.entries.firstOrNull { it.id.equals(region?.trim(), ignoreCase = true) }
            ?: return hosts()
        return regionHosts(target)
    }

    private fun regionHosts(region: TraeRegion): List<String> =
        // 国际版有两套站点（新加坡 / 美东），同一份凭证两种都可能打到；
        // 只列一套会让代理分流绕过开关，所以两套都列。
        listOf("", "US-East").flatMap { userRegion ->
            val up = TraeUpstream.of(region, userRegion)
            listOf(up.chatHost, up.ugHost, up.authHost)
        }
            .map { it.removePrefix("https://") }
            .distinct()

    // ------------------------------------------------------------------ 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        var trae = parseOrNull(account) ?: return FailedChatCall(401, "账号凭证无法解析")
        // 只有 refreshToken 的账号（国际版回调常见）：先用 ExchangeToken 换出 accessToken，
        // 并通知账号池持久化——refreshToken 每次交换都会轮换，不回写下次就失效。
        // 之前这里直接拿空 accessToken 去请求，用户看到的就是「上游接口不存在/401」。
        if (trae.accessToken.isEmpty() && trae.refreshToken.isNotEmpty()) {
            val renewed = try {
                authClient(regionOfAccount(account)).exchangeToken(trae)
            } catch (e: TraeHttpException) {
                return FailedChatCall(e.status, "国际版凭证换取 token 失败：${e.body.ifEmpty { e.message.orEmpty() }}")
            }
            trae = renewed
            hooks.onAccountUpdated(toProviderAccount(renewed))
        }
        val model = resolveModel(requestedModelOf(openAiBody))
        val region = regionOfAccount(account)
        val client = chatClient(region, trae.userRegion)
        val prefersAgentTask = region == TraeRegion.CN &&
            !TraeAgentTask.containsImage(openAiBody) &&
            client.agentTaskAvailable()

        fun legacy(): ChatCall = openLegacy(trae, openAiBody, model, client)
        fun agentTask(): ChatCall = openAgentTask(trae, openAiBody, model, client)

        when (chatTransport) {
            TraeChatTransport.LEGACY -> return legacy()
            TraeChatTransport.AGENT_TASK -> return agentTask()
            TraeChatTransport.AUTO -> {
                if (prefersAgentTask) {
                    val task = agentTask()
                    if (!isEndpointRejectedCall(task)) return task
                    val fallback = legacy()
                    if (!isEndpointRejectedCall(fallback)) return fallback
                    fallback.close()
                    return task
                }
                return legacy()
            }
        }
    }

    /** 这一通道的失败是否属于 4011 / `access_rejected` 类（决定 AUTO 下是否回退另一通道）。 */
    private fun isEndpointRejectedCall(call: ChatCall): Boolean = when (call) {
        is StreamFailureChatCall -> call.failure.kind == ErrorKind.ENDPOINT_REJECTED
        is FailedChatCall -> call.status >= 400 && TraeErrors.isEndpointRejected(call.status, call.errorBody)
        else -> false
    }

    /** 现有 `llm_utils_chat` 明文通道。 */
    private fun openLegacy(trae: TraeAccount, openAiBody: String, model: String, client: TraeChatClient): ChatCall {
        val call = try {
            client.openStream(trae, openAiBody)
        } catch (e: TraeHttpException) {
            return FailedChatCall(e.status, e.body)
        }
        if (call.status >= 400) return FailedChatCall(call.status, call.errorBody)
        // 上游 200 但没回 SSE（签名失效时常直接回 JSON 错误体）：errorBody 已带诊断信息
        val stream = call.stream ?: return FailedChatCall(call.status, call.errorBody)

        if (isStreamingBody(openAiBody)) {
            val parser = SoloSseParser()
            val translator = OpenAiSseTranslator(newCompletionId(), model)
            val transformed = LineTransformStream(
                source = stream,
                transform = transform@{ line ->
                    val event = parser.feed(line) ?: return@transform emptyList()
                    report(event, trae.uid)
                    translator.translate(event)
                },
                onFinish = { translator.close() },
            )
            return StreamingChatCall(call.status, transformed) { call.close() }
        }

        val parser = SoloSseParser()
        val aggregator = OpenAiAggregator(newCompletionId(), model)
        try {
            stream.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val event = parser.feed(line) ?: continue
                    aggregator.accept(event)
                }
            }
        } catch (e: Exception) {
            return FailedChatCall(200, e.message ?: "读取上游流失败")
        } finally {
            call.close()
        }
        aggregator.soloCredits?.let { hooks.onBilling(id, trae.uid, it) }
        val failure = aggregator.failure
        if (failure != null) {
            return StreamFailureChatCall(
                200,
                UpstreamError(failure.kind.toErrorKind(), failure.userMessage(), failure.code),
            )
        }
        return AggregatedChatCall(200, aggregator.build().toString())
    }

    /**
     * `create_agent_task` 通道：AES-256-GCM 加密请求体 + 桌面客户端形态头。
     *
     * 流程：按 conversation 取稳定 session_id（每 3 轮轮换）→ 加密发送 → 预读缓冲；
     * 收到 `4000105` 且尚未产出任何内容时，同账号换新 session_id 重发一次（最多一次）。
     */
    private fun openAgentTask(
        trae: TraeAccount,
        openAiBody: String,
        model: String,
        client: TraeChatClient,
    ): ChatCall {
        if (!client.agentTaskAvailable()) {
            return FailedChatCall(400, "未配置 create_agent_task 密钥（需 32 字节根密钥，由使用者自行提供）")
        }
        val conversationId = TraeAgentTask.conversationIdOf(openAiBody)
        val declared = TraeAgentTask.declaredToolNames(openAiBody)
        val streaming = isStreamingBody(openAiBody)
        var sessionId = agentTaskSessions.allocate(conversationId)
        var sessionRetried = false
        while (true) {
            val plain = TraeAgentTask.buildRequest(
                openAiBody = openAiBody,
                account = trae,
                model = model,
                sessionId = sessionId,
                conversationId = conversationId,
                nowMillis = nowMillis(),
            ) ?: return FailedChatCall(400, "请求体无法转换为 create_agent_task")
            val call = try {
                client.openAgentTaskStream(trae, plain.toString())
            } catch (e: Exception) {
                return FailedChatCall(0, e.message ?: "连接上游失败")
            }
            val stream = call.stream
            if (call.status == 0 || call.status >= 400 || stream == null) {
                val raw = call.errorBody
                val status = call.status
                call.close()
                return FailedChatCall(status, raw)
            }

            val reader = stream.bufferedReader(Charsets.UTF_8)
            val parser = AgentTaskSseParser()
            val translator = AgentTaskTranslator(newCompletionId(), model, declared)
            var preFailure: Pair<Long, String>? = null
            val preChunks = ArrayList<String>()
            try {
                while (true) {
                    val line = reader.readLine()
                    val event = if (line == null) parser.flush() else parser.feed(line)
                    if (event == null) {
                        if (line == null) break
                        continue
                    }
                    val error = event.failureOrNull()
                    if (error != null) {
                        if (translator.hasVisibleContent) {
                            // 已产出内容后遇到错误：不再重放，把错误帧交给客户端
                            preChunks.addAll(translator.accept(event))
                            break
                        }
                        preFailure = error
                        break
                    }
                    preChunks.addAll(translator.accept(event))
                    if (translator.hasVisibleContent || translator.isDone) break
                }
            } catch (e: Exception) {
                call.close()
                return FailedChatCall(200, e.message ?: "读取上游流失败")
            }

            val failure = preFailure
            if (failure != null) {
                val (code, message) = failure
                if (code == TraeAgentTask.SESSION_EXHAUSTED_CODE && !sessionRetried && !translator.hasVisibleContent) {
                    // 4000105（missing history count exceeded）且尚未产出内容：同账号换新 session 重发一次
                    call.close()
                    sessionRetried = true
                    sessionId = agentTaskSessions.forceNext(conversationId)
                    continue
                }
                // 尚未产出内容就报错：交上层分类（可触发通道回退/换号），不把半截流交给客户端
                call.close()
                val kind = errorKindOf(code, message)
                return StreamFailureChatCall(200, UpstreamError(kind, agentTaskErrorMessage(kind, message), code))
            }

            if (streaming) {
                val pump = AgentTaskTailPump(parser, translator)
                val transformed = BufferedLineStream(
                    reader = reader,
                    transform = { line -> pump.transform(line) },
                    onFinish = { pump.onFinish() },
                    initial = preChunks,
                )
                return StreamingChatCall(call.status, transformed) { call.close() }
            }

            val tail = AgentTaskTailPump(parser, translator)
            val chunks = StringBuilder()
            preChunks.forEach { chunks.append(it) }
            try {
                chunks.append(tail.drainRest(reader).joinToString(""))
            } catch (e: Exception) {
                return FailedChatCall(200, e.message ?: "读取上游流失败")
            } finally {
                call.close()
            }
            val tailFailure = tail.failure
            if (tailFailure != null) {
                val (code, message) = tailFailure
                val kind = errorKindOf(code, message)
                return StreamFailureChatCall(200, UpstreamError(kind, agentTaskErrorMessage(kind, message), code))
            }
            val aggregated = aggregateAgentTaskSse(chunks.toString(), model)
            return AggregatedChatCall(200, aggregated)
        }
    }

    override fun refreshAccount(account: ProviderAccount, skewSeconds: Long): ProviderAccount? {
        val trae = parseOrNull(account) ?: return null
        val refreshed = authClientSingleton.refreshIfNeeded(trae, skewSeconds) ?: return null
        return toProviderAccount(refreshed)
    }

    /** 粘贴 JSON 凭证导入：补齐设备指纹后换 token 并拉取用户信息。 */
    override fun importCredentials(raw: String): ProviderAccount {
        // 网页「桌面模式登录」回传的是 {"cookie":"..."}，不是凭证 JSON。
        // 走 Cookie → GetUserToken 换会话 token；两个国际区各试一次（凭证里没有区域信息）。
        val cookieOnly = runCatching {
            JsonParser.parseString(raw).asJsonObject.get("cookie")?.takeIf { it.isJsonPrimitive }?.asString
        }.getOrNull()
        if (!cookieOnly.isNullOrEmpty()) {
            var lastError: Exception? = null
            for (userRegion in listOf("US-East", "SG")) {
                val seed = TraeAccount(
                    uid = "",
                    accessToken = "",
                    refreshToken = "",
                    expiresAt = 0L,
                    nickname = "",
                    enterpriseId = "",
                    machineId = TraeLogin.newMachineId(),
                    deviceId = TraeLogin.randomDeviceId(),
                    domain = TraeRegion.INTL.id,
                    apiHost = "",
                    userRegion = userRegion,
                )
                val renewed = try {
                    authClient(TraeRegion.INTL).fetchTokenByCookie(seed, cookieOnly)
                        .copy(userRegion = userRegion)
                } catch (e: Exception) {
                    lastError = e
                    continue
                }
                var filled = renewed
                if (filled.uid.isEmpty() && filled.accessToken.isNotEmpty()) {
                    filled = filled.withIdentity(
                        dev.aigw.core.util.jwtClaim(filled.accessToken, "user_id", "userId", "uid", "sub"),
                        "",
                        "",
                    )
                }
                val withInfo = authClient(TraeRegion.INTL).getUserInfo(filled)
                if (withInfo.uid.isEmpty()) {
                    lastError = IllegalStateException("Cookie 有效但拿不到 uid")
                    continue
                }
                return toProviderAccount(withInfo)
            }
            // 只报关键键的存在性：完整键列表有三十多个，糊满一屏反而看不清
            val keys = TraeLogin.parseCookie(cookieOnly).keys
            val important = listOf("sessionid", "sid_tt", "sid_guard", "uid_tt")
                .joinToString(", ") { key -> "$key=" + if (keys.any { it.equals(key, true) }) "有" else "无" }
            throw IllegalStateException(
                "Cookie 登录失败：${lastError?.message ?: "上游未返回 token"}（关键 Cookie：$important）",
            )
        }
        // 直接粘贴 IDE 的 JWT（DevTools 里 Authorization: Cloud-IDE-JWT eyJ... 或裸串）：
        // 其他反代（autumnsentiment/Trae2api-cn）的 manual 模式就是这条路，也是手机上最能拿到的凭证。
        val bareJwt = raw.trim()
            .removePrefix("Cloud-IDE-JWT").removePrefix("cloud-ide-jwt")
            .removePrefix("Authorization:").removePrefix("Bearer").trim()
            .takeIf { it.startsWith("eyJ") && it.count { c -> c == '.' } == 2 }
        if (bareJwt != null) {
            var lastError: Exception? = null
            for (userRegion in listOf("US-East", "SG")) {
                val seed = TraeAccount(
                    uid = "",
                    accessToken = bareJwt,
                    refreshToken = "",
                    expiresAt = 0L,
                    nickname = "",
                    enterpriseId = "",
                    machineId = TraeLogin.newMachineId(),
                    deviceId = TraeLogin.randomDeviceId(),
                    domain = TraeRegion.INTL.id,
                    apiHost = "",
                    userRegion = userRegion,
                )
                try {
                    var info = authClient(TraeRegion.INTL).getUserInfo(seed)
                    if (info.uid.isEmpty()) {
                        info = info.withIdentity(
                            dev.aigw.core.util.jwtClaim(bareJwt, "user_id", "userId", "uid", "sub"),
                            "",
                            "",
                        )
                    }
                    if (info.uid.isEmpty()) throw IllegalStateException("JWT 里没有 user_id")
                    // 真正验证能不能调模型：这一步过了才算可用
                    chatClient(TraeRegion.INTL, userRegion).fetchModels(info)
                    return toProviderAccount(info)
                } catch (e: Exception) {
                    lastError = e
                }
            }
            throw IllegalStateException("这个 JWT 用不了：${lastError?.message ?: "未知错误"}")
        }
        var account = ensureDeviceIds(TraeAccount.parse(raw))
        val region = TraeRegion.infer(account.domain, account.apiHost)
        if (account.refreshToken.isNotEmpty()) account = authClient(region).exchangeToken(account)
        // getUserInfo 可能因区域/host 不通而拿不到 uid；accessToken 本身是 JWT，claim 里有 sub。
        // 不补这条，导入会失败在「无法确定 uid」，明明 token 是好的。
        if (account.uid.isEmpty() && account.accessToken.isNotEmpty()) {
            account = account.withIdentity(
                dev.aigw.core.util.jwtClaim(account.accessToken, "user_id", "userId", "uid", "sub"),
                "",
                "",
            )
        }
        account = authClient(region).getUserInfo(account)
        if (account.uid.isEmpty()) {
            throw IllegalStateException(
                "无法确定账号 uid（GetUserInfo 未返回，token 里也没有 user_id）。请确认凭证完整。",
            )
        }
        // 导入前先探一次模型目录：网页会话 token（浏览器 UserScript 抓的那种）能过
        // GetUserInfo，但没有 IDE 权限——打 get_detail_param 一律 401 code 1001。
        // 这种号塞进池子只会在模型页顶一个红错误，不如当场说清楚。
        val probeError = runCatching { chatClient(region, account.userRegion).fetchModels(account) }
            .exceptionOrNull()
        if (probeError is TraeHttpException && probeError.status == 401) {
            throw IllegalStateException(
                "这份凭证没有模型调用权限（上游 401 code ${probeError.upstreamCode}）。" +
                    "浏览器插件抓的是网页会话 token，只能读账号信息，不能对话。" +
                    "请改用桌面客户端登录（需要 refreshToken），或在「粘贴凭证」里导入带 refreshToken 的 JSON。",
            )
        }
        return toProviderAccount(account)
    }

    // ------------------------------------------------------------------ 设备指纹

    /** 当前账号用于 `x-device-id` 的设备指纹。 */
    fun deviceIdOf(account: ProviderAccount): String = parseOrNull(account)?.deviceId.orEmpty()

    /**
     * 校验设备 ID 格式；返回空串表示合法。
     *
     * 官方客户端的 `x-device-id` 是纯数字（15~16 位），非数字值会被上游以 9074 拒绝签到。
     */
    fun validateDeviceId(value: String): String {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return "设备 ID 不能为空"
        if (!TraeLogin.looksLikeDeviceId(trimmed)) {
            return "设备 ID 应该是纯数字（15~16 位）。你填的看起来不是 device_id，" +
                "注意别把它和 64 位的 machine_id 搞混。"
        }
        return ""
    }

    /** 用新的设备 ID 生成新 secret（保留机器码）。 */
    fun withDeviceId(account: ProviderAccount, deviceId: String): String {
        val trae = parseOrNull(account) ?: return account.secret
        return trae.copy(deviceId = deviceId.trim()).toJson().toString()
    }

    /** 重新生成一套官方格式的指纹（machine_id 64 位 hex + device_id 纯数字），返回新 secret。 */
    fun regenerateDeviceIds(account: ProviderAccount): String {
        val trae = parseOrNull(account) ?: return account.secret
        return trae.copy(
            machineId = TraeLogin.newMachineId(),
            deviceId = TraeLogin.randomDeviceId(),
        ).toJson().toString()
    }

    override fun classify(status: Int, body: String): UpstreamError {
        val kind = TraeErrors.fromStatus(status, body)
        val exception = TraeHttpException(status, kind, body, TraeErrors.extractCode(body))
        return UpstreamError(kind.toErrorKind(), exception.message ?: "上游错误", exception.upstreamCode)
    }

    // ------------------------------------------------------------------ 额度 / 动作

    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        val trae = parseOrNull(account) ?: return null
        return try {
            val usage = checkinClient(regionOfAccount(account), trae.userRegion).entUsage(trae)
            // 命中权益包列表还不够：包内字段缺失时 limit/remain 都是 0，报 known=true 就成了「额度真是 0」
            if (usage.parsed && usage.limit > 0) {
                CreditInfo(usage.remain, known = true, detail = "权益包剩余 ${usage.remain} / ${usage.limit}")
            } else {
                val reason = if (usage.parsed) "上游返回的权益包没有可解析的额度" else "上游未返回可解析的额度"
                CreditInfo(0, known = false, detail = reason)
            }
        } catch (e: TraeHttpException) {
            CreditInfo(0, known = false, detail = e.message ?: "刷新额度失败")
        } catch (e: Exception) {
            CreditInfo(0, known = false, detail = e.message ?: "刷新额度失败")
        }
    }

    /** 签到只对国内版存在：国际版没有签到制度（前端 JS 里 checkin 零命中），选目标时先排掉。 */
    override fun supportsAction(account: ProviderAccount, action: String): Boolean =
        action != ACTION_CHECKIN || regionOfAccount(account) != TraeRegion.INTL

    override fun performAction(
        account: ProviderAccount,
        action: String,
        payload: JsonObject,
    ): ProviderActionResult = when (action) {
        ACTION_CHECKIN -> {
            // 国际版没有签到制度（前端 JS 里 checkin 零命中）；正常由 supportsAction 拦下
            if (regionOfAccount(account) == TraeRegion.INTL) {
                ProviderActionResult.failure("国际版没有签到制度")
            } else {
                checkin(account)
            }
        }
        else -> ProviderActionResult.unsupported(action)
    }

    /** Trae 的额度包明细（账单口径，不随 SOLO 消耗变化）。 */
    override fun creditPacks(account: ProviderAccount): List<QuotaPack> {
        val trae = parseOrNull(account) ?: return emptyList()
        return try {
            checkinClient(regionOfAccount(account), trae.userRegion).entUsage(trae).details.map {
                QuotaPack(
                    name = it.name,
                    group = it.group,
                    limit = it.limit,
                    used = it.used,
                    remain = it.remain,
                    expireAt = it.expireAt,
                )
            }
        } catch (e: Exception) {
            // 拉不到额度包就返回空表，但要留原因：空表与「真的没有额度包」长得一样
            hooks.onLog("Trae 拉取额度包失败：${e.message ?: "未知错误"}")
            emptyList()
        }
    }

    /**
     * 单个账号签到：先查状态 → 未签到则领取 → 9074（设备指纹/限流被拒）退避后重试一次。
     * 额度刷新由网关在动作成功后另行调用 [creditInfo] 完成。
     */
    private fun checkin(account: ProviderAccount): ProviderActionResult {
        val trae = parseOrNull(account) ?: return ProviderActionResult.failure("账号凭证无法解析")
        return try {
            val status = checkinClient(regionOfAccount(account), trae.userRegion).status(trae)
            if (status.checkedIn) return ProviderActionResult.success("今日已签到")
            // 上游明确说活动未开启就别发 claim：拿了也是「活动暂不可用」(9090)，用户看不出所以然
            if (status.enabled == false) return ProviderActionResult.failure("签到活动未开启")
            val outcome = claimWithRetry(trae)
            if (outcome == ClaimOutcome.ALREADY_CHECKED_IN) {
                ProviderActionResult.success("今日已签到")
            } else {
                ProviderActionResult.success("签到成功")
            }
        } catch (e: TraeHttpException) {
            ProviderActionResult.failure(traeErrorMessage(e))
        } catch (e: Exception) {
            ProviderActionResult.failure(e.message ?: "签到失败")
        }
    }

    private fun claimWithRetry(account: TraeAccount): ClaimOutcome = try {
        checkinClient(regionOfAccount(account), account.userRegion).claim(account)
    } catch (e: TraeHttpException) {
        if (e.upstreamCode != CHECKIN_BUSY_CODE) throw e
        Thread.sleep(CHECKIN_RETRY_DELAY_MS)
        checkinClient(regionOfAccount(account), account.userRegion).claim(account)
    }

    // ------------------------------------------------------------------ 登录

    /** 进行中的登录 traceId → 设备指纹与所选区域；同一进程内回调直接命中，限容防止长期累积。 */
    private val pending = object : LinkedHashMap<String, PendingLogin>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PendingLogin>): Boolean =
            size > MAX_PENDING
    }

    /** 一次未完成的登录：设备指纹必须与登录时一致，区域决定后续换 token 打哪个站点。 */
    private class PendingLogin(
        val machineId: String,
        val deviceId: String,
        val region: TraeRegion,
    )

    /** pending 指纹的持久化键；进程被杀后由 [resolveMachine] 从 store 找回。 */
    private fun pendingKey(traceId: String): String = "login/pending/trae/$traceId"

    override fun beginWebLogin(callbackUrl: String, region: String): WebLoginTicket {
        val target = TraeRegion.of(region)
        // 对齐官方客户端指纹格式：machine_id 是 64 位 hex，device_id 是纯数字
        val machineId = TraeLogin.newMachineId()
        val deviceId = TraeLogin.randomDeviceId()
        val traceId = TraeLogin.machineTraceId(machineId, deviceId)
        synchronized(pending) {
            pending[traceId] = PendingLogin(machineId, deviceId, target)
        }
        // 同时落盘：进程被杀或回调晚到时，仍能拿回与登录一致的设备指纹与区域
        store.write(
            pendingKey(traceId),
            JsonObject().apply {
                addProperty("machineId", machineId)
                addProperty("deviceId", deviceId)
                addProperty("region", target.id)
                addProperty("at", nowMillis())
            }.toString(),
        )
        return WebLoginTicket(
            traceId,
            TraeLogin.buildLoginUrl(machineId, deviceId, callbackUrl, region = target),
            callbackUrl,
        )
    }

    override fun completeWebLogin(callbackUrl: String): ProviderAccount {
        val callback = TraeLogin.parseCallback(callbackUrl)
        val traceId = queryParam(callbackUrl, "loginTraceID")
        val machine = resolveMachine(traceId)
        // 区域以用户点登录时选的那个为准：回调里不一定带 loginHost，猜错就会把换 token
        // 的请求发到另一家站点（国际版账号打到 api.trae.com.cn 必然失败）。
        val region = resolveCallbackRegion(callbackUrl)
        var account = TraeAccount(
            uid = callback.uid,
            accessToken = callback.accessToken,
            refreshToken = callback.refreshToken,
            expiresAt = callback.expiresAt,
            nickname = callback.nickname,
            enterpriseId = callback.enterpriseId,
            machineId = machine?.machineId ?: TraeLogin.newMachineId(),
            deviceId = machine?.deviceId ?: TraeLogin.randomDeviceId(),
            domain = region.id,
            apiHost = region.oauthHost,
        )
        if (account.refreshToken.isNotEmpty()) account = authClient(region).exchangeToken(account)
        // 网页「桌面模式登录」只给 Cookie：拿它换会话 token（官方网页就是这么做的）
        if (account.accessToken.isEmpty() && account.refreshToken.isEmpty() && callback.cookie.isNotEmpty()) {
            account = try {
                authClient(region).fetchTokenByCookie(account, callback.cookie)
            } catch (e: TraeHttpException) {
                throw IllegalStateException(
                    "Cookie 换 token 失败（HTTP ${e.status}）：${e.body.take(160).ifEmpty { e.message.orEmpty() }}。" +
                        "Cookie 键：${TraeLogin.cookieKeys(callback.cookie).joinToString(",")}",
                )
            }
        }
        if (account.uid.isEmpty() && account.accessToken.isNotEmpty()) {
            account = account.withIdentity(
                dev.aigw.core.util.jwtClaim(account.accessToken, "user_id", "userId", "uid", "sub"),
                "",
                "",
            )
        }
        account = authClient(region).getUserInfo(account)
        if (account.uid.isEmpty()) throw IllegalStateException("无法确定账号 uid，请确认登录已完成")
        return toProviderAccount(account)
    }

    /**
     * 找回登录时用过的设备指纹。
     * 找不回来意味着凭证的设备指纹与注册设备不一致（UG 接口会以 9074 拒绝签到），
     * 所以只做查找，不静默换新的。
     */
    private fun resolveMachine(traceId: String?): PendingLogin? {
        if (traceId.isNullOrEmpty()) return null
        synchronized(pending) { pending[traceId] }?.let { return it }
        val raw = store.read(pendingKey(traceId)) ?: return null
        val obj = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() ?: return null
        val machineId = obj.get("machineId")?.asString.orEmpty()
        val deviceId = obj.get("deviceId")?.asString.orEmpty()
        if (machineId.isEmpty() || deviceId.isEmpty()) return null
        // 旧版本落盘的 pending 没有 region：按国内版处理，与当时的登录行为一致
        val region = TraeRegion.of(obj.get("region")?.asString)
        return PendingLogin(machineId, deviceId, region)
    }

    // ------------------------------------------------------------------ 工具

    private fun report(event: SoloEvent, uid: String) {
        when (event) {
            is SoloEvent.NotifyUsage -> event.ideCredits?.let { hooks.onBilling(id, uid, it) }
            is SoloEvent.Failure -> {
                val error = SoloStreamError(event.code, event.message)
                hooks.onAccountError(
                    id,
                    uid,
                    UpstreamError(error.kind.toErrorKind(), error.userMessage(), event.code),
                )
            }
            else -> Unit
        }
    }

    /**
     * 用回调链接判定该走哪个站点：优先取登录时选的区域，取不到再看回调参数。
     *
     * 回调里不一定带 `loginHost`，而换 token 的站点选错就是登录失败，
     * 所以这层判定单独暴露给测试锁定。
     */
    internal fun resolveCallbackRegion(callbackUrl: String): TraeRegion {
        val traceId = queryParam(callbackUrl, "loginTraceID")
        resolveMachine(traceId)?.let { return it.region }
        // 旧版回调里会把租户域名放在 host 参数；loginHost 缺省时用它判区域
        val hosts = listOfNotNull(
            queryParam(callbackUrl, "loginHost"),
            queryParam(callbackUrl, "host"),
        ).filter { it.isNotEmpty() }
        return TraeRegion.infer(hosts.firstOrNull(), hosts.getOrNull(1))
    }

    private fun toProviderAccount(account: TraeAccount): ProviderAccount =
        ProviderAccount(id, account.uid, account.nickname, account.toJson().toString())

    private fun parseOrNull(account: ProviderAccount): TraeAccount? =
        runCatching { TraeAccount.parse(account.secret) }.getOrNull()

    companion object {
        const val ID = "trae"

        /** 「签到」这个 provider 专属动作的名字，UI 组件与 provider 约定一致。 */
        const val ACTION_CHECKIN = dev.aigw.core.provider.ACTION_CHECKIN

        private const val MAX_PENDING = 40
        private const val CHECKIN_BUSY_CODE = 9074L
        private const val CHECKIN_RETRY_DELAY_MS = 8_000L
    }
}

/** 把不符合官方格式的设备指纹就地修正（machine_id 64 位 hex、device_id 纯数字）。 */
internal fun ensureDeviceIds(account: TraeAccount): TraeAccount {
    var result = account
    if (result.machineId.length != 64) result = result.copy(machineId = TraeLogin.newMachineId())
    if (!TraeLogin.looksLikeDeviceId(result.deviceId)) result = result.copy(deviceId = TraeLogin.randomDeviceId())
    return result
}

/** 把上游异常转成一句人话；少数码需要补充「怎么做」。 */
internal fun traeErrorMessage(e: TraeHttpException): String = when (e.upstreamCode) {
    9074L -> "签到被拒：设备指纹未通过校验，去账号详情点「重新生成」后重试"
    4001L -> "模型或客户端版本不被上游接受（可在供应商设置里上调版本号）"
    // 9090 是上游活动发放链路的「活动暂不可用」码（另一条链路对应 9069）：不是请求错，是活动侧当下领不到
    9090L -> "签到活动暂不可用（活动侧原因），稍后再试"
    else -> {
        // 上游 message 往往很含糊（如「活动暂不可用」），把它对应的业务码一并给出才能定性
        val base = e.message ?: "上游错误"
        if (e.upstreamCode != 0L) "$base（code=${e.upstreamCode}）" else base
    }
}

internal fun TraeErrorKind.toErrorKind(): ErrorKind = when (this) {
    TraeErrorKind.MODEL_LIMIT -> ErrorKind.MODEL_LIMIT
    TraeErrorKind.PLAN_LIMIT -> ErrorKind.QUOTA
    TraeErrorKind.SOFT_RATE -> ErrorKind.SOFT_RATE
    TraeErrorKind.ENDPOINT_REJECTED -> ErrorKind.ENDPOINT_REJECTED
    TraeErrorKind.NOT_FOUND -> ErrorKind.NOT_FOUND
    TraeErrorKind.SESSION_DEAD -> ErrorKind.SESSION_DEAD
    TraeErrorKind.SERVER -> ErrorKind.SERVER
    TraeErrorKind.CLIENT -> ErrorKind.CLIENT
}
