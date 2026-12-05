package dev.aigw.core.gateway

import dev.aigw.core.InMemoryKeyValueStore
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderModel
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.UpstreamError
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 模型目录 401 的凭证自愈回归。
 *
 * 背景：额度接口早就做了「401 → 强制刷新 → 重试一次」，模型目录没有。
 * Cline / CodeBuddy 这类有刷新链的供应商，目录 401 本可以当场自愈，却直接把
 * 「登录态已过期」抛到模型页；而真正过期的那一个账号在界面上仍显示「可用」，
 * 用户既不知道该重登哪个号，模型页还会连带刷不出模型。
 *
 * 这里锁住三层语义：
 * - 目录报 [ProviderModelCatalogView.sessionDead] 时先强制刷一次凭证再重试；
 * - 刷得出来：用新凭证拿到目录并回存账号池，账号保持可用；
 * - 刷不出来：账号被标「凭证失效（disabled）」，原因就是目录报的文案，界面才能提示重登。
 */
class ModelCatalogSessionDeadTest {

    private class DeadCatalogProvider(private val renews: Boolean) : Provider {
        override val id: String = "deadcat"
        override val displayName: String = "目录失效测试"
        override val authKind: AuthKind = AuthKind.NONE

        val refreshCalls = AtomicInteger(0)
        val expiredCalls = AtomicInteger(0)

        override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
            if (account == null) return ProviderModelCatalogView(emptyList(), false, "")
            if (account.secret == "new-secret") {
                return ProviderModelCatalogView(listOf(ProviderModel("fresh-1", "刷新后模型")), false, "")
            }
            expiredCalls.incrementAndGet()
            return ProviderModelCatalogView(emptyList(), true, "登录态已过期，请重新登录", sessionDead = true)
        }

        override fun resolveModel(requested: String): String = requested

        override fun classify(status: Int, body: String) = UpstreamError(ErrorKind.SERVER, body)

        override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall =
            throw UnsupportedOperationException()

        override fun refreshAccount(account: ProviderAccount, skewSeconds: Long): ProviderAccount? {
            refreshCalls.incrementAndGet()
            return if (renews) ProviderAccount(id, account.uid, account.nickname, "new-secret") else null
        }
    }

    private fun engineWith(provider: Provider): GatewayEngine {
        val engine = GatewayEngine(InMemoryKeyValueStore())
        engine.registry.register(provider)
        return engine
    }

    @Test
    fun `目录 401 强制刷新后自愈并用新凭证回存`() {
        val provider = DeadCatalogProvider(renews = true)
        val engine = engineWith(provider)
        engine.pool.upsert(ProviderAccount("deadcat", "u1", "账号1", "old-secret"))

        val catalog = engine.modelsStreaming(forceRefresh = true, onChunk = {})

        assertEquals(1, provider.refreshCalls.get(), "目录报失效时必须强制刷新一次")
        val ours = catalog.models.filter { it.providerId == "deadcat" }.map { it.model.id }
        assertEquals(listOf("fresh-1"), ours, "刷新后应拿到新目录")
        assertEquals("new-secret", engine.pool.account("deadcat", "u1")?.secret, "刷新结果应回存账号池")
        assertFalse(engine.pool.status("deadcat", "u1")!!.disabled, "能自愈的账号不该被禁用")
    }

    @Test
    fun `目录 401 刷不出来时账号标记凭证失效`() {
        val provider = DeadCatalogProvider(renews = false)
        val engine = engineWith(provider)
        engine.pool.upsert(ProviderAccount("deadcat", "u1", "账号1", "old-secret"))

        engine.modelsStreaming(forceRefresh = true, onChunk = {})

        // 一次常规保鲜（skew 内）失败 + 一次目录 401 后的强制刷新
        assertEquals(2, provider.refreshCalls.get())
        val status = engine.pool.status("deadcat", "u1")!!
        assertTrue(status.disabled, "刷不出新凭证时必须把账号标成失效，否则界面一直显示可用")
        assertTrue(status.reason.contains("登录态已过期"), "失效原因应透传目录的报错文案，实际：${status.reason}")
        assertFalse(status.usable)
    }
}
