package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.data.ConnectionBinding
import com.briqt.moke.data.ConnectionAccess
import com.briqt.moke.data.AuthType
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.localized
import com.briqt.moke.net.NetworkFailover
import com.briqt.moke.net.NodeLatency
import com.briqt.moke.net.worthFailover

/** Native SSH connections share route checks, credentials and host trust with control sessions. */
class SshConnector internal constructor(
    context: Context,
    private val access: ConnectionAccess,
    private val onNotice: (String) -> Unit = {},
) {
    constructor(context: Context, onNotice: (String) -> Unit = {}) : this(
        context, (context.applicationContext as MokeApplication).connectionAccess, onNotice,
    )

    private val appContext = context.applicationContext
    private val knownHosts = (appContext as? MokeApplication)?.knownHosts ?: KnownHosts(appContext)

    /**
     * 改走备用网络、或因备用更快而先走备用时的一行提示。终端把它写进屏幕；没有屏幕的调用方
     * （文件传输等）不接也行——这不是错误，不能当成失败原因。
     */
    @Volatile var onRouteNotice: (String) -> Unit = {}

    /**
     * 第一跳主机配了备用网络时（见 [NetworkFailover]）：主网络在网络层不通就接着走备用；开了「自动走延迟低的」
     * 且备用明显更快时先走备用。路由、主机指纹仍按主机配置的主网络核对与记录——换条路连的还是同一台服务器。
     */
    internal fun connect(
        binding: ConnectionBinding,
        dialHost: String? = null,
        authOwner: TailscaleSshAuth.Owner? = null,
        heartbeat: Boolean = false,
        /** false = 只走 [via]（或路由的网络），不按主机的备用网络切换。 */
        failover: Boolean = true,
        /** 第一跳实际要走的网络；null = 路由配置的网络（mosh 的 UDP 中继改走备用后，SSH 也固定走它）。 */
        via: NetworkSummary? = null,
    ): RustSshConnection {
        val (host, jump, network) = binding.route
        if (!validTailscaleSshRoute(host, jump, network)) {
            throw SshIdentityException(appContext.localized(R.string.tailscale_ssh_auth_invalid_route))
        }
        check(!host.isTelnet)
        val direct = network.takeIf { jump == null }
        val trustWait = knownHosts.awaitsTrust(host, direct) || (jump != null && knownHosts.awaitsTrust(jump, network))
        return overNetworks(jump ?: host, network, failover, via) { candidate ->
            RustSshHooks(appContext, access, binding, knownHosts, dialNetwork = candidate, onNotice = onNotice)
                .connect(dialHost.takeIf { direct != null }, trustWait, authOwner, heartbeat)
        }
    }

    /** 依次在 [NetworkFailover.candidates] 上尝试 [attempt]；只有网络这一层的失败才换下一条。 */
    private fun <T> overNetworks(
        firstHop: HostSummary,
        network: NetworkSummary?,
        failover: Boolean,
        via: NetworkSummary?,
        attempt: (NetworkSummary?) -> T,
    ): T {
        val candidates: List<NetworkSummary?> = when {
            network == null -> listOf(null)
            via != null -> listOf(via)
            failover -> NetworkFailover.candidates(firstHop, network, ::probe)
            else -> listOf(network)
        }
        if (candidates.size > 1 && candidates.first() != network) {
            candidates.first()?.let { onRouteNotice(appContext.localized(R.string.net_prefer_backup, it.name)) }
        }
        for ((index, candidate) in candidates.withIndex()) {
            try {
                return attempt(candidate)
            } catch (t: Throwable) {
                val next = candidates.getOrNull(index + 1) ?: throw t
                if (!t.worthFailover(viaNetwork = candidate != null)) throw t
                onRouteNotice(appContext.localized(R.string.net_failover_to, candidate?.name.orEmpty(), next?.name.orEmpty()))
            }
        }
        throw IllegalStateException("no network candidate")
    }

    /** 建连前现测节点延迟（只在开了「自动走延迟低的」且没有新鲜结果时）。 */
    private fun probe(e: NetworkEntry): NodeLatency =
        (appContext as MokeApplication).networks.measureLatency(e, NetworkFailover.QUICK_TEST_MS)

    internal class DirectTunnel(
        val channel: RustDirectStream,
        private val jump: RustSshConnection,
    ) : AutoCloseable {
        override fun close() {
            try {
                channel.close()
            } finally {
                jump.close()
            }
        }
    }

    /** Authenticate only the SSH hop, keeping the original Telnet binding for every route check. */
    internal fun openDirectTunnel(
        binding: ConnectionBinding,
        authOwner: TailscaleSshAuth.Owner,
    ): DirectTunnel {
        val (target, jump, network) = binding.route
        require(target.isTelnet && jump != null && !jump.isTelnet)
        if (!validTailscaleSshRoute(jump, null, network)) {
            throw SshIdentityException(appContext.localized(R.string.tailscale_ssh_auth_invalid_route))
        }
        return overNetworks(jump, network, failover = true, via = null) { candidate ->
            val connection = RustSshHooks(appContext, access, binding, knownHosts, dialNetwork = candidate, onNotice = onNotice)
                .connect(null, knownHosts.awaitsTrust(jump, network), authOwner, heartbeat = true)
            // Cover the interval between authentication and publishing the open tunnel.
            val release = authOwner.onCancel(connection::close)
            try {
                access.check(binding)
                DirectTunnel(connection.openDirectTcpip(target.host, target.port), connection)
            } catch (failure: Throwable) {
                connection.close()
                throw failure
            } finally {
                release()
            }
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 15_000
    }
}

internal fun KnownHosts.awaitsTrust(host: HostSummary, network: NetworkSummary?): Boolean =
    !HostKeyPrompt.autoTrust && stored(KnownHosts.idOf(host.host, host.port, network?.id)) == null

/** Tailscale SSH must itself be the first hop, through its selected tailnet, on the SSH service port. */
internal fun validTailscaleSshRoute(host: HostSummary, jump: HostSummary?, network: NetworkSummary?): Boolean {
    fun firstHop(h: HostSummary): Boolean = h.port == 22 && h.jumpHostId.isBlank() &&
        network?.kind == NetworkKind.TAILSCALE && h.networkId.isNotBlank() && network.id == h.networkId
    return (host.authType != AuthType.TAILSCALE_SSH || (jump == null && firstHop(host))) &&
        (jump == null || jump.authType != AuthType.TAILSCALE_SSH || firstHop(jump))
}
