package com.briqt.moke.net

import com.briqt.moke.data.NetworkEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** 一次端到端测速的结果（经节点取 generate_204）。 */
sealed interface NodeLatency {
    data object Testing : NodeLatency
    data class Ok(val millis: Int) : NodeLatency
    data object Timeout : NodeLatency
    /** 不可达：连不上节点、认证或证书失败、节点拒绝… [code] 是 netbridge 的错误码。 */
    data class Failed(val code: String) : NodeLatency
}

/** 列表排序：有毫秒数的从快到慢，然后是超时、不可达，没测过的最后。 */
fun NodeLatency?.sortKey(): Long = when (this) {
    is NodeLatency.Ok -> millis.toLong()
    NodeLatency.Timeout -> Int.MAX_VALUE.toLong() + 1
    is NodeLatency.Failed -> Int.MAX_VALUE.toLong() + 2
    NodeLatency.Testing, null -> Int.MAX_VALUE.toLong() + 3
}

/** 测速限流：同时最多 [MAX_CONCURRENT] 个，其余排队；阻塞的 Go 调用在 IO 线程上跑。 */
class NodeLatencyTester(private val measure: (NetworkEntry) -> NodeLatency) {
    private val slots = Semaphore(MAX_CONCURRENT)

    suspend fun test(entry: NetworkEntry): NodeLatency = slots.withPermit {
        withContext(Dispatchers.IO) { measure(entry) }
    }

    companion object {
        const val MAX_CONCURRENT = 10
    }
}
