package com.qwenpaw.chat.ui

import com.qwenpaw.chat.model.PendingApproval
import com.qwenpaw.chat.network.ApprovalService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 审批轮询器：对话进行中盯着 `GET /api/console/push-messages`，一旦出现本会话的待审批就回调 UI。
 *
 * 为什么只在「服务端正在跑这一轮」时轮询：pending 只在 Agent 阻塞等裁决期间存在（内存态 300s），
 * 而 Agent 阻塞时 SSE 连接一直不结束，所以轮询窗口和发消息窗口基本重合。
 *
 * 节奏取 2500ms，与服务端 console 前端一致：更快没有收益，更慢会让用户等到超时才发现。
 */
class ApprovalWatcher(
    private val service: ApprovalService,
    private val sessionId: String,
    private val scope: CoroutineScope,
    private val onPending: (PendingApproval) -> Unit
) {

    private var job: Job? = null

    /** 已裁决 / 已在面板里的 request_id，避免同一请求反复弹面板 */
    private val handled = mutableSetOf<String>()

    /** 开始轮询（已在跑则忽略），立刻先拉一次，别让用户白等 2.5 秒 */
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.Main) {
            while (isActive) {
                poll()
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    /** 停止轮询（一轮对话结束、页面销毁时调用） */
    fun stop() {
        job?.cancel()
        job = null
    }

    /** 单次检查：进入会话时兜底用，覆盖「上一次退出时还挂着审批」的情况 */
    fun checkOnce() {
        scope.launch(Dispatchers.Main) { poll() }
    }

    /** 请求已被用户裁决，之后的轮询不再重复弹面板 */
    fun markHandled(requestId: String) {
        handled.add(requestId)
    }

    private suspend fun poll() {
        val list = service.getPendingApprovals().getOrNull() ?: return
        val target = list.firstOrNull { pending ->
            val id = pending.request_id
            !id.isNullOrBlank() && id !in handled && belongsToCurrentSession(pending)
        } ?: return
        onPending(target)
    }

    /**
     * 归属判定：服务端总返回所有会话的 pending，客户端自己筛。
     * - root_session_id 命中当前会话（正常情况，含子 agent 的 sub-* 会话）
     * - 或 session_id 直接命中（当前会话本身就是子会话时）
     * - root_session_id 缺失时放过，宁可多问一次也不要让 Agent 干等到 300s 超时
     */
    private fun belongsToCurrentSession(pending: PendingApproval): Boolean {
        val root = pending.root_session_id
        if (root.isNullOrBlank()) return true
        return root == sessionId || pending.session_id == sessionId
    }

    companion object {
        private const val POLL_INTERVAL_MS = 2500L
    }
}
