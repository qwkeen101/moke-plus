package com.briqt.moke.net

import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import java.util.concurrent.ConcurrentHashMap

/**
 * 主机第一跳的「主网络 + 备用网络」。
 *
 * - 故障切换：主网络（代理 / 节点）在网络层不通时，同一次连接接着走备用；
 * - 自动走延迟低的（[Host.preferFasterNetwork]）：备用明显更快时，新连、重连先走备用，不通再回主网络。
 *
 * 建连发生在连接线程上（终端、mosh、SFTP、tmux 都可能在没有界面时连），所以网络列表镜像与测速
 * 结果都放在**进程作用域**，与 HostKeyPrompt.autoTrust 的做法一样。
 * 只有代理（kind = PROXY）参与：tailnet 的目标地址只在那个 tailnet 里有意义，换网络没有意义。
 * 延迟只对 VLESS / Hysteria2 / Trojan 节点测得出；HTTP / SOCKS 代理只做故障切换。
 */
object NetworkFailover {
    /** 网络列表的镜像（MokeApplication 维护）；读不到时为空，此时没有备用可用。 */
    @Volatile var entries: List<NetworkEntry> = emptyList()

    /** 测速结果多久内算新鲜。 */
    const val FRESH_MS = 5 * 60_000L

    /** 建连前现测时的超时：测不出来就按原顺序连，不为测速多等。 */
    const val QUICK_TEST_MS = 3_000

    private class Sample(val latency: NodeLatency, val atMs: Long)

    // 按运行实例（id + revision）记：节点参数改了，旧结果自然作废。
    private val samples = ConcurrentHashMap<String, Sample>()

    private fun key(e: NetworkEntry) = "${e.id}.r${e.revision}"
    private fun nowMs() = System.nanoTime() / 1_000_000

    /** 记一次测速结果（列表里手动测的、建连前现测的都记）。 */
    fun record(e: NetworkEntry, latency: NodeLatency) {
        if (latency == NodeLatency.Testing) return
        samples[key(e)] = Sample(latency, nowMs())
    }

    /** [FRESH_MS] 内的结果；没有为 null。 */
    fun recent(e: NetworkEntry): NodeLatency? = samples[key(e)]?.takeIf { nowMs() - it.atMs <= FRESH_MS }?.latency

    /**
     * 这次建连依次尝试的网络（第一项最先走）。[network] 不是 [firstHop] 配置的主网络时（例如 mosh 已经
     * 在备用上开好了 UDP 中继）只走它自己。[measure] 用来现测没有新鲜结果的节点，阻塞调用。
     */
    fun candidates(firstHop: Host, network: NetworkEntry?, measure: ((NetworkEntry) -> NodeLatency)? = null): List<NetworkEntry?> {
        val primary = network ?: return listOf(null)
        val backup = backupFor(firstHop, primary, entries) ?: return listOf(primary)
        if (!firstHop.preferFasterNetwork) return listOf(primary, backup)
        if (measure != null) measureMissing(listOf(primary, backup), measure)
        return if (backupClearlyFaster(recent(primary), recent(backup))) listOf(backup, primary) else listOf(primary, backup)
    }

    /** 并行现测还没有新鲜结果的节点，最多等 [QUICK_TEST_MS] 再多一点。 */
    private fun measureMissing(list: List<NetworkEntry>, measure: (NetworkEntry) -> NodeLatency) {
        val missing = list.filter { it.isNode && recent(it) == null }
        if (missing.isEmpty()) return
        val threads = missing.map { e ->
            Thread({
                record(e, runCatching { measure(e) }.getOrElse { NodeLatency.Failed("INTERNAL") })
            }, "moke-net-probe").apply { isDaemon = true; start() }
        }
        val deadline = nowMs() + QUICK_TEST_MS + 1_000L
        for (t in threads) {
            val left = deadline - nowMs()
            if (left > 0) t.join(left)
        }
    }

    /** 测试用。 */
    internal fun clear() = samples.clear()
}

/** [firstHop] 配置了、且现在还在的备用代理；[primary] 不是它配置的主网络、或不是代理时为 null。 */
internal fun backupFor(firstHop: Host, primary: NetworkEntry, all: List<NetworkEntry>): NetworkEntry? {
    if (primary.kind != NetworkKind.PROXY || primary.id != firstHop.networkId) return null
    val id = firstHop.backupNetworkId.takeIf { it.isNotBlank() && it != primary.id } ?: return null
    return all.firstOrNull { it.id == id && it.kind == NetworkKind.PROXY }
}

/** 至少快这么多才算「明显」。 */
internal const val MIN_GAIN_MS = 100

/**
 * 备用明显更快：主网络测得不通（超时 / 不可达）而备用通；或两者都通，备用至少快 [MIN_GAIN_MS]
 * 且快 30% 以上。没测过的不算——宁可按用户排的顺序走。
 */
internal fun backupClearlyFaster(primary: NodeLatency?, backup: NodeLatency?): Boolean = when {
    backup !is NodeLatency.Ok -> false
    primary is NodeLatency.Timeout || primary is NodeLatency.Failed -> true
    primary is NodeLatency.Ok -> primary.millis - backup.millis >= MIN_GAIN_MS && backup.millis * 10 <= primary.millis * 7
    else -> false
}

/**
 * 这次失败出在网络（代理 / 节点）这一层，换一条网络可能就通了。目标端口拒绝、tailnet 登录、
 * 用户取消不切；SSH 认证、主机密钥这些不是网络错误，本来就不会走到这里。
 */
internal fun Throwable.worthFailover(): Boolean {
    val e = networkException() ?: return false
    return e.code !in NO_FAILOVER_CODES
}

private val NO_FAILOVER_CODES = setOf("TARGET_REFUSED", "CANCELLED", "NEEDS_LOGIN", "LOGIN_EXPIRED", "NEEDS_MACHINE_AUTH")
