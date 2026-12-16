package com.briqt.moke.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.json.JSONArray

private val Context.networkDataStore: DataStore<Preferences> by preferencesDataStore(name = "moke_networks")

/** Encrypted network settings. Failed reads and failed encryption never replace the stored data. */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val encrypt: (String) -> String,
    private val decrypt: (String) -> String,
) {
    constructor(context: Context) : this(context.networkDataStore, CredentialCrypto::encrypt, CredentialCrypto::decrypt)

    private val key = stringPreferencesKey("networks_json")
    private val reads = MutableStateFlow(0)
    private val decoded: Flow<DecodedHosts> = reads.flatMapLatest {
        dataStore.data.map { decode(it[key]) }
            .catch { emit(DecodedHosts("[]", true)) }
    }.flowOn(Dispatchers.IO)

    val state: Flow<ListState<NetworkEntry>> = decoded.map { d ->
        if (d.unreadable) ListState.Unreadable else ListState.Ready(parseNetworks(d.json))
    }

    /** 节点订阅：与网络列表同一个 DataStore，二者在同一个事务里改。 */
    private val subscriptionsKey = stringPreferencesKey("subscriptions_json")
    val subscriptions: Flow<ListState<Subscription>> = reads.flatMapLatest {
        dataStore.data.map { decode(it[subscriptionsKey]) }
            .catch { emit(DecodedHosts("[]", true)) }
    }.flowOn(Dispatchers.IO).map { d ->
        if (d.unreadable) ListState.Unreadable else ListState.Ready(parseSubscriptions(d.json))
    }

    /** 一次读改写：网络与订阅都可读才执行；[block] 改了哪份就只重写哪份，加密失败不写任何东西。 */
    private class Txn(var networks: List<NetworkEntry>, var subscriptions: List<Subscription>)

    private suspend fun <T> transact(block: (Txn) -> StoreResult<T>): StoreResult<T> = withContext(Dispatchers.IO) {
        try {
            var result: StoreResult<T> = StoreResult.Failed(StoreFailure.UNREADABLE)
            dataStore.edit { prefs ->
                val networks = decode(prefs[key])
                val subscriptions = decode(prefs[subscriptionsKey])
                if (networks.unreadable || subscriptions.unreadable) return@edit
                val before = Txn(parseNetworks(networks.json), parseSubscriptions(subscriptions.json))
                val txn = Txn(before.networks, before.subscriptions)
                val outcome = block(txn)
                if (outcome is StoreResult.Failed) { result = outcome; return@edit }
                val encodedNetworks = if (txn.networks == before.networks) null
                    else encodeNetworks(txn.networks, encrypt) ?: run { result = StoreResult.Failed(StoreFailure.ENCRYPTION); return@edit }
                val encodedSubscriptions = if (txn.subscriptions == before.subscriptions) null
                    else encodeSubscriptions(txn.subscriptions, encrypt) ?: run { result = StoreResult.Failed(StoreFailure.ENCRYPTION); return@edit }
                encodedNetworks?.let { prefs[key] = it }
                encodedSubscriptions?.let { prefs[subscriptionsKey] = it }
                result = outcome
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            StoreResult.Failed(StoreFailure.IO)
        }
    }

    /**
     * 保存订阅本身；[nodes] 非空时一并合并获取到的节点（只新增 [addKeys] 里的，其余规则见 [mergeSubscription]）。
     * 合并时 [Subscription.updatedAt] 取 [fetchedAt]。
     */
    suspend fun commitSubscription(
        subscription: Subscription,
        editing: Boolean,
        nodes: List<SubscriptionNode>? = null,
        addKeys: Set<String> = emptySet(),
        fetchedAt: Long = 0L,
    ): StoreResult<Pair<Subscription, SubscriptionMerge?>> = transact { txn ->
        val entry = if (nodes != null) subscription.copy(updatedAt = fetchedAt) else {
            val stored = txn.subscriptions.firstOrNull { it.id == subscription.id }
            subscription.copy(updatedAt = stored?.updatedAt ?: subscription.updatedAt, usage = stored?.usage ?: subscription.usage)
        }
        when (val prepared = prepareSubscriptionEdit(txn.subscriptions, entry, editing)) {
            is StoreResult.Failed -> prepared
            is StoreResult.Saved -> {
                txn.subscriptions = prepared.value.items
                val merge = nodes?.let { mergeSubscription(txn.networks, prepared.value.saved, it, addKeys) }
                merge?.let { txn.networks = it.items }
                StoreResult.Saved(prepared.value.saved to merge)
            }
        }
    }

    /** 更新订阅：只刷新已保存的节点，消失的做标记；不新增任何节点。 */
    suspend fun refreshSubscription(
        id: String,
        nodes: List<SubscriptionNode>,
        fetchedAt: Long,
        /** 这次获取时服务端给的流量与到期时间；没给就清掉旧的，免得显示过时的到期日。 */
        usage: SubscriptionUsage? = null,
        /** 获取用的地址；获取期间订阅地址被改了就不合并（那是旧地址的内容），返回 [StoreFailure.CONFLICT]。null = 不检查。 */
        expectedUrl: String? = null,
    ): StoreResult<SubscriptionMerge> = transact { txn ->
        val subscription = txn.subscriptions.firstOrNull { it.id == id } ?: return@transact StoreResult.Failed(StoreFailure.MISSING)
        if (expectedUrl != null && subscription.url.trim() != expectedUrl.trim()) return@transact StoreResult.Failed(StoreFailure.CONFLICT)
        val merge = mergeSubscription(txn.networks, subscription, nodes)
        txn.networks = merge.items
        txn.subscriptions = txn.subscriptions.map { if (it.id == id) it.copy(updatedAt = fetchedAt, usage = usage) else it }
        StoreResult.Saved(merge)
    }

    /** 删除订阅；它的节点保留为独立代理。 */
    suspend fun removeSubscription(id: String): StoreResult<Unit> = transact { txn ->
        txn.subscriptions = txn.subscriptions.filterNot { it.id == id }
        txn.networks = detachSubscription(txn.networks, id)
        StoreResult.Saved(Unit)
    }

    fun refresh() { reads.update { it + 1 } }
    private fun decode(raw: String?): DecodedHosts = decodeHosts(raw, decrypt)

    suspend fun commit(entry: NetworkEntry, editing: Boolean): StoreResult<NetworkEntry> = withContext(Dispatchers.IO) {
        try {
            var result: StoreResult<NetworkEntry> = StoreResult.Failed(StoreFailure.UNREADABLE)
            dataStore.edit { prefs ->
                val decoded = decode(prefs[key])
                if (decoded.unreadable) return@edit
                when (val prepared = prepareNetworkEdit(parseNetworks(decoded.json), entry, editing)) {
                    is StoreResult.Failed -> result = prepared
                    is StoreResult.Saved -> {
                        val encrypted = encodeNetworks(prepared.value.items, encrypt)
                        if (encrypted == null) result = StoreResult.Failed(StoreFailure.ENCRYPTION) else {
                            prefs[key] = encrypted
                            result = StoreResult.Saved(prepared.value.saved)
                        }
                    }
                }
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            StoreResult.Failed(StoreFailure.IO)
        }
    }

    /** Advance the durable tailnet identity before an explicit login or identity reset. */
    suspend fun advanceTailnetIdentity(id: String): StoreResult<NetworkEntry> = withContext(Dispatchers.IO) {
        try {
            var result: StoreResult<NetworkEntry> = StoreResult.Failed(StoreFailure.UNREADABLE)
            dataStore.edit { prefs ->
                val decoded = decode(prefs[key])
                if (decoded.unreadable) return@edit
                val current = parseNetworks(decoded.json)
                val old = current.firstOrNull { it.id == id }
                if (old == null) { result = StoreResult.Failed(StoreFailure.MISSING); return@edit }
                if (old.kind != NetworkKind.TAILSCALE || old.revision == Int.MAX_VALUE) {
                    result = StoreResult.Failed(StoreFailure.INVALID)
                    return@edit
                }
                val saved = old.copy(revision = old.revision + 1)
                val encrypted = encodeNetworks(current.map { if (it.id == id) saved else it }, encrypt)
                if (encrypted == null) result = StoreResult.Failed(StoreFailure.ENCRYPTION) else {
                    prefs[key] = encrypted
                    result = StoreResult.Saved(saved)
                }
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            StoreResult.Failed(StoreFailure.IO)
        }
    }

    suspend fun remove(id: String): StoreResult<Unit> = withContext(Dispatchers.IO) {
        try {
            var result: StoreResult<Unit> = StoreResult.Failed(StoreFailure.UNREADABLE)
            dataStore.edit { prefs ->
                val decoded = decode(prefs[key])
                if (decoded.unreadable) return@edit
                val current = parseNetworks(decoded.json)
                if (current.none { it.id == id }) { result = StoreResult.Saved(Unit); return@edit }
                val encrypted = encodeNetworks(current.filterNot { it.id == id }, encrypt)
                if (encrypted == null) result = StoreResult.Failed(StoreFailure.ENCRYPTION) else {
                    prefs[key] = encrypted
                    result = StoreResult.Saved(Unit)
                }
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            StoreResult.Failed(StoreFailure.IO)
        }
    }

    suspend fun save(list: List<NetworkEntry>): Boolean = withContext(Dispatchers.IO) {
        val encrypted = encodeNetworks(list, encrypt) ?: return@withContext false
        try {
            var written = false
            dataStore.edit { prefs ->
                if (decode(prefs[key]).unreadable) return@edit
                prefs[key] = encrypted
                written = true
            }
            written
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    suspend fun update(transform: (List<NetworkEntry>) -> List<NetworkEntry>?): Boolean = withContext(Dispatchers.IO) {
        try {
            var written = false
            dataStore.edit { prefs ->
                val current = decode(prefs[key])
                if (current.unreadable) return@edit
                val next = transform(parseNetworks(current.json)) ?: return@edit
                prefs[key] = encodeNetworks(next, encrypt) ?: return@edit
                written = true
            }
            written
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }
}

internal fun parseNetworks(json: String): List<NetworkEntry> = runCatching {
    val arr = JSONArray(json)
    (0 until arr.length()).map { NetworkEntry.fromJson(arr.getJSONObject(it)) }
}.getOrDefault(emptyList())

internal fun encodeNetworks(list: List<NetworkEntry>, encrypt: (String) -> String): String? {
    val arr = JSONArray()
    list.forEach { arr.put(it.toJson()) }
    return runCatching { encrypt(arr.toString()) }.getOrNull()
}
