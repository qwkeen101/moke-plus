package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.data.AuthType
import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.localized
import com.briqt.moke.net.NetworkFailover
import com.briqt.moke.net.NetworkSocketFactory
import com.briqt.moke.net.NodeLatency
import com.briqt.moke.net.worthFailover
import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.DirectConnection
import net.schmizz.sshj.userauth.keyprovider.PKCS8KeyFile
import net.schmizz.sshj.userauth.password.PasswordFinder
import net.schmizz.sshj.userauth.password.PasswordUtils
import java.io.IOException
import java.io.StringReader
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 建连 + 认证 + 跳板 + TOFU 的唯一实现。
 *
 * 终端（SSH）、mosh 引导与控制通道、SFTP 三条路径需要的是同一件事：按 [Host] 连上去并认证，
 * 必要时先连跳板机再经其 `direct-tcpip` 转发。此前这段逻辑在 `SshTransport` 与 `MoshTransport`
 * 里各有一份，加上文件功能就会变成第三份——凭据处理出一点差异就是安全问题。
 *
 * [onNotice] 收 TOFU 告警等人类可读提示：终端把它写进屏幕，没有终端的调用方（文件传输）应把它
 * 接到任务失败原因上——**不能静默吞掉**，主机密钥变更必须让人看见。
 */
class SshConnector(
    context: Context,
    private val onNotice: (String) -> Unit = {},
) {
    private val appContext = context.applicationContext

    /**
     * 改走备用网络、或因备用更快而先走备用时的一行提示。终端把它写进屏幕；没有屏幕的调用方
     * （文件传输等）不接也行——这不是错误，不能当成失败原因。
     */
    @Volatile var onRouteNotice: (String) -> Unit = {}

    /**
     * 新建一个未连接的客户端（含 TOFU 校验器）。[heartbeat] 供长连接用，短连接不必。
     *
     * [awaitsTrust]=首连要弹指纹确认：主机密钥校验发生在握手中间、会同步等用户点按钮，而 sshj
     * 的握手 promise 默认 30s 就超时——用户认真核对指纹的时间远比这长。这种连接把握手超时放宽到
     * 略大于确认弹窗自身的超时，否则"仔细核对完再点信任"必然连不上。
     */
    fun newClient(
        heartbeat: Boolean = false,
        awaitsTrust: Boolean = false,
        network: NetworkEntry? = null,
        /** 经网络时实际拨的地址（mosh 引导用 tailnet 内已解析的 IP）；主机密钥仍按主机名校验与记录。 */
        dialHost: String? = null,
        /** 指纹命名空间（见 KnownHosts.idOf）：主机配置的网络 id；改走备用网络时仍用主网络的。 */
        namespace: String? = network?.id,
    ): SSHClient {
        val config = DefaultConfig().apply {
            if (heartbeat) keepAliveProvider = KeepAliveProvider.HEARTBEAT
        }
        val client = if (network == null) SSHClient(config) else object : SSHClient(config) {
            // 经网络时目标名保持未解析，交给网络（MagicDNS / 代理）解析，本机不查 DNS。
            override fun makeInetSocketAddress(hostname: String, port: Int): InetSocketAddress =
                InetSocketAddress.createUnresolved(dialHost ?: hostname, port)
        }
        return client.apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            if (awaitsTrust) transport.timeoutMs = TRUST_PROMPT_TIMEOUT_MS
            if (heartbeat) configureClientHeartbeat(this)
            if (network != null) {
                socketFactory = NetworkSocketFactory((appContext as MokeApplication).networks, network)
            }
            addHostKeyVerifier(MokeHostKeyVerifier(KnownHosts(appContext), appContext, onNotice, namespace))
        }
    }

    /** 这台主机的密钥还没被信任过，因而这次连接会停下来等用户确认。 */
    private fun awaitsTrust(host: Host, namespace: String?): Boolean =
        !HostKeyPrompt.autoTrust && KnownHosts(appContext).stored(KnownHosts.idOf(host.host, host.port, namespace)) == null

    /**
     * 连上 [host] 并完成认证；[jumpHost] 非空时先连它、再经 direct-tcpip 到目标。
     * [network] 是**第一跳**的网络（见 `resolveRoute`）：有跳板机时只有跳板机那条连接走它，
     * 目标经跳板机的 direct-tcpip 到达。
     *
     * 返回值里的 [Connected.jump] 必须与 [Connected.client] 一起关闭——跳板连接是目标连接的
     * 载体，先关它目标连接立刻断。
     *
     * 第一跳主机配了备用网络时（见 NetworkFailover）：[network] 在网络层不通、或连 SSH 版本串都没收到，
     * 就接着走备用；开了「自动走延迟低的」且备用明显更快时先走备用。实际走的网络见 [Connected.network]。
     */
    fun connect(
        host: Host,
        jumpHost: Host?,
        network: NetworkEntry? = null,
        heartbeat: Boolean = false,
        /** 见 [newClient]；只用于不经跳板机、直接经网络的连接。 */
        dialHost: String? = null,
        authOwner: TailscaleSshAuth.Owner? = null,
        /** false = 只走 [network]，不按主机的备用网络切换（mosh 的 UDP 中继已经定好了走哪条）。 */
        failover: Boolean = true,
    ): Connected {
        // Validate before creating either client (including KnownHosts / socket-factory side effects).
        if (!validTailscaleSshRoute(host, jumpHost, network)) {
            throw IOException(appContext.localized(R.string.tailscale_ssh_auth_invalid_route))
        }
        val firstHop = jumpHost ?: host
        // 指纹按主机配置的网络记：改走备用连的还是同一台服务器，换条路就要求重新确认只会让人麻木；
        // 备用若真被引到了别的机器，指纹对不上照样会拦下。
        val namespace = network?.let { firstHop.networkId.ifBlank { it.id } }
        val candidates = if (failover) NetworkFailover.candidates(firstHop, network, ::probe) else listOf(network)
        if (candidates.size > 1 && candidates.first() != network) {
            candidates.first()?.let { onRouteNotice(appContext.localized(R.string.net_prefer_backup, it.name)) }
        }
        for ((index, candidate) in candidates.withIndex()) {
            val firstHopClient = AtomicReference<SSHClient?>()
            try {
                return connectOnce(host, jumpHost, candidate, namespace, heartbeat, dialHost, authOwner, firstHopClient)
            } catch (t: Throwable) {
                val next = candidates.getOrNull(index + 1) ?: throw t
                // 换路只看网络这一层：网络报错，或第一跳连 SSH 版本串都没收到（节点握手成功、流却不通）。
                // 认证失败、主机密钥被拒都发生在收到版本串之后，不会换路。
                val unreached = candidate != null &&
                    runCatching { firstHopClient.get()?.transport?.serverVersion }.getOrNull() == null
                if (!t.worthFailover() && !(unreached && t is IOException)) throw t
                onRouteNotice(appContext.localized(R.string.net_failover_to, candidate?.name.orEmpty(), next.name))
            }
        }
        throw IllegalStateException("no network candidate")
    }

    /** 建连前现测节点延迟（只在开了「自动走延迟低的」且没有新鲜结果时）。 */
    private fun probe(e: NetworkEntry): NodeLatency =
        (appContext as MokeApplication).networks.measureLatency(e, NetworkFailover.QUICK_TEST_MS)

    private fun connectOnce(
        host: Host,
        jumpHost: Host?,
        network: NetworkEntry?,
        namespace: String?,
        heartbeat: Boolean,
        dialHost: String?,
        authOwner: TailscaleSshAuth.Owner?,
        firstHopClient: AtomicReference<SSHClient?>,
    ): Connected {
        val direct = if (jumpHost == null) network else null
        val directNamespace = namespace.takeIf { direct != null }
        val client = newClient(heartbeat, awaitsTrust(host, directNamespace), direct, dialHost.takeIf { direct != null }, directNamespace)
        if (jumpHost == null) firstHopClient.set(client)
        val (_, jump) = connectSshOwned(
            target = client,
            createJump = jumpHost?.let { h ->
                { newClient(heartbeat, awaitsTrust(h, namespace), network, namespace = namespace).also { firstHopClient.set(it) } }
            },
            connectJump = { it.connect(jumpHost!!.host, jumpHost.port) },
            authenticateJump = { authenticate(it, jumpHost!!, authOwner) },
            connectTarget = { j ->
                if (j == null) client.connect(host.host, host.port)
                else client.connectVia(j.newDirectConnection(host.host, host.port))
            },
            authenticateTarget = { authenticate(it, host, authOwner) },
            disconnect = { it.disconnect() },
        )
        if (heartbeat) {
            configureClientHeartbeat(client)
            jump?.let(::configureClientHeartbeat)
        }
        return Connected(client, jump, network)
    }

    /** 短生命周期连接：块执行完即断开（mosh 控制通道、一次性 SFTP 操作）。 */
    fun <T> use(host: Host, jumpHost: Host?, network: NetworkEntry?, dialHost: String? = null, block: (SSHClient) -> T): T {
        val c = connect(host, jumpHost, network, dialHost = dialHost)
        try {
            return block(c.client)
        } finally {
            c.close()
        }
    }

    /** 认证。私钥全程在内存中加载，绝不落临时文件；Tailscale SSH 只发送 none，不尝试任何凭据或回退。 */
    fun authenticate(client: SSHClient, h: Host, authOwner: TailscaleSshAuth.Owner? = null) {
        when (h.authType) {
            AuthType.TAILSCALE_SSH -> try {
                TailscaleSshAuth.authenticate(client, h.username, h.displayName, authOwner)
            } catch (failure: TailscaleSshAuthFailure) {
                val message = when (failure.kind) {
                    TailscaleSshAuthFailureKind.CANCELLED -> appContext.localized(R.string.tailscale_ssh_auth_cancelled)
                    TailscaleSshAuthFailureKind.TIMED_OUT -> appContext.localized(R.string.tailscale_ssh_auth_timed_out)
                    TailscaleSshAuthFailureKind.REJECTED -> if (failure.detail.isBlank()) {
                        appContext.localized(R.string.tailscale_ssh_auth_rejected)
                    } else {
                        appContext.localized(R.string.tailscale_ssh_auth_rejected_detail, failure.detail)
                    }
                }
                // Do not attach the raw sshj cause; disconnect errors can contain check URLs.
                throw TailscaleSshAuthException(failure.kind, message)
            }
            AuthType.PASSWORD -> client.authPassword(h.username, h.password)
            AuthType.KEY -> {
                val normalizedPem = com.briqt.moke.data.normalizeKeyPem(h.privateKeyPem)
                if (EncryptedPkcs8.matches(normalizedPem)) {
                    // 加口令的 PKCS#8 不走 sshj 自己的解密（Android 上会空指针），见 EncryptedPkcs8。
                    val passChars = h.passphrase.toCharArray()
                    val plain = try {
                        EncryptedPkcs8.decryptToPem(normalizedPem, passChars)
                    } finally {
                        passChars.fill('\u0000')
                    }
                    val kp = PKCS8KeyFile().apply { init(StringReader(plain)) }
                    client.authPublickey(h.username, kp)
                } else {
                    val kp = client.loadKeys(normalizedPem, null, keyPasswordFinder(h.passphrase))
                    client.authPublickey(h.username, kp)
                }
            }
        }
    }

    /** 一次连接的全部句柄。[close] 幂等，顺序固定为先目标后跳板。[network] 是第一跳实际走的网络（可能是备用）。 */
    class Connected(val client: SSHClient, val jump: SSHClient?, val network: NetworkEntry? = null) : AutoCloseable {
        private val closed = AtomicBoolean()
        private val socketsClosed = AtomicBoolean()

        /** Unblock a transport write before asking sshj to send CHANNEL_CLOSE / DISCONNECT. */
        @Synchronized
        internal fun abortSockets() {
            if (!socketsClosed.compareAndSet(false, true)) return
            runCatching { client.socket?.close() }
            runCatching { jump?.socket?.close() }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            abortSockets()
            runCatching { client.disconnect() }
            runCatching { jump?.disconnect() }
        }
    }

    /** 经 SSH 跳板机发起一条原始 TCP 隧道（`direct-tcpip`），供跳板后的 Telnet 等流式连接复用。 */
    class DirectTunnel(val channel: DirectConnection, val jump: SSHClient) : AutoCloseable {
        private val closed = AtomicBoolean()
        private val socketsClosed = AtomicBoolean()

        @Synchronized
        internal fun abortSockets() {
            if (!socketsClosed.compareAndSet(false, true)) return
            runCatching { jump.socket?.close() }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            abortSockets()
            runCatching { channel.close() }
            runCatching { jump.disconnect() }
        }
    }

    fun openDirectTunnel(
        targetHost: String,
        targetPort: Int,
        jumpHost: Host,
        network: NetworkEntry? = null,
        heartbeat: Boolean = true,
        authOwner: TailscaleSshAuth.Owner? = null,
        onJumpCreated: ((SSHClient) -> Unit)? = null,
    ): DirectTunnel {
        if (jumpHost.authType == AuthType.TAILSCALE_SSH &&
            !(jumpHost.port == 22 && jumpHost.jumpHostId.isBlank() &&
                network?.kind == NetworkKind.TAILSCALE && jumpHost.networkId.isNotBlank() && network.id == jumpHost.networkId)
        ) {
            throw IOException(appContext.localized(R.string.tailscale_ssh_auth_invalid_route))
        }
        val namespace = network?.let { jumpHost.networkId.ifBlank { it.id } }
        val candidates = NetworkFailover.candidates(jumpHost, network, ::probe)
        if (candidates.size > 1 && candidates.first() != network) {
            candidates.first()?.let { onRouteNotice(appContext.localized(R.string.net_prefer_backup, it.name)) }
        }
        for ((index, candidate) in candidates.withIndex()) {
            val jump = newClient(heartbeat, awaitsTrust(jumpHost, namespace), candidate, namespace = namespace)
            onJumpCreated?.invoke(jump)
            try {
                jump.connect(jumpHost.host, jumpHost.port)
                authenticate(jump, jumpHost, authOwner)
                if (heartbeat) configureClientHeartbeat(jump)
                val channel = jump.newDirectConnection(targetHost, targetPort)
                return DirectTunnel(channel, jump)
            } catch (t: Throwable) {
                runCatching { jump.socket?.close() }
                runCatching { jump.disconnect() }
                val next = candidates.getOrNull(index + 1) ?: throw t
                val unreached = candidate != null && runCatching { jump.transport?.serverVersion }.getOrNull() == null
                if (!t.worthFailover() && !(unreached && t is IOException)) throw t
                onRouteNotice(appContext.localized(R.string.net_failover_to, candidate?.name.orEmpty(), next.name))
            }
        }
        throw IllegalStateException("no network candidate")
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 15000
        const val HEARTBEAT_INTERVAL_SECONDS = 30

        /** 首连等用户确认指纹时的握手超时（略大于 HostKeyPrompt 自己的 120s）。 */
        private const val TRUST_PROMPT_TIMEOUT_MS = 150_000
    }
}

/**
 * Sets the SSH keepalive interval before `connect()` so `SSHClient.onConnect()` starts its
 * keepalive daemon thread on both jump and target connections, and starts it defensively if
 * called on an already-connected client.
 */
internal fun configureClientHeartbeat(client: SSHClient) {
    runCatching {
        val ka = client.connection.keepAlive
        ka.keepAliveInterval = SshConnector.HEARTBEAT_INTERVAL_SECONDS
        if (client.isConnected && !ka.isAlive && ka.state == Thread.State.NEW) {
            ka.start()
        }
    }
}

/** Tailscale SSH must itself be the first hop, through its selected tailnet, on the SSH service port. */
internal fun validTailscaleSshRoute(host: Host, jump: Host?, network: NetworkEntry?): Boolean {
    fun firstHop(h: Host): Boolean = h.port == 22 && h.jumpHostId.isBlank() &&
        network?.kind == NetworkKind.TAILSCALE && h.networkId.isNotBlank() && network.id == h.networkId
    return (host.authType != AuthType.TAILSCALE_SSH || (jump == null && firstHop(host))) &&
        (jump == null || jump.authType != AuthType.TAILSCALE_SSH || firstHop(jump))
}

/** A nonempty key passphrase is opaque, including leading, trailing or exclusively whitespace. */
internal fun keyPasswordFinder(passphrase: String): PasswordFinder? =
    if (passphrase.isEmpty()) null else PasswordUtils.createOneOff(passphrase.toCharArray())
