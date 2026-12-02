package com.qwenpaw.chat.widget

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 打字机外壳：把「网络推来的文本」和「UI 渲染节奏」解耦。
 *
 * 服务端虽然逐字推流，但 TCP/移动网络会把 SSE 事件攒成 100~500ms 一批到达
 * （实测 109 条增量集中在 1.1s 内，末尾还有一次近 200 字的大跳变），
 * 直接按事件渲染会看到"几段蹦出来"。这里的做法是：
 *
 * - [setTarget] 只负责把目标换成「到目前为止的完整文本」（幂等，可丢帧）；
 * - 一个常驻协程按固定节奏把游标往目标推，落后越多每帧追得越多；
 * - 追平即退出，不空转；[finish] 直接落位，避免收尾还在慢慢追。
 *
 * 线程约定：所有方法都必须在主线程调用，[onFrame] 也在主线程回调。
 *
 * @param intervalMs 每帧间隔（默认 24ms ≈ 42fps）
 * @param thresholds 落后字数的分级阈值（需从大到小）
 * @param steps 对应每帧推进的字数（长度 = thresholds.size + 1，最后一项是最小步长）
 */
class Typewriter(
    private val scope: CoroutineScope,
    private val intervalMs: Long = DEFAULT_INTERVAL_MS,
    private val thresholds: IntArray = DEFAULT_THRESHOLDS,
    private val steps: IntArray = DEFAULT_STEPS,
    private val onFrame: (String) -> Unit
) {

    /** 目标全文（网络侧最新状态） */
    private var target: String = ""

    /** 已经显示到第几个字符（UI 侧游标） */
    private var shown: Int = 0

    private var job: Job? = null

    val isRunning: Boolean get() = job?.isActive == true

    /**
     * 更新目标文本。只更新目标，不直接渲染——真正上屏由内部协程按节奏推进。
     * 已有协程在跑时直接复用，不重复启动。
     */
    fun setTarget(full: String) {
        target = full
        // 目标被整体替换（非前缀追加）时把游标收回，避免 substring 越界
        if (shown > full.length) shown = full.length
        if (isRunning) return
        if (shown >= full.length) return // 已追平，无需起协程
        job = scope.launch { run() }
    }

    /**
     * 收尾：立即显示全文并停止追赶。
     * 用于 completed / error / 兜底场景，保证最终内容一定正确、不落后于服务端。
     */
    fun finish(full: String) {
        job?.cancel()
        job = null
        target = full
        shown = full.length
        onFrame(full)
    }

    /** 新一轮消息开始：停止并清空游标 */
    fun reset() {
        job?.cancel()
        job = null
        target = ""
        shown = 0
    }

    private suspend fun run() {
        val startedAt = System.currentTimeMillis()
        while (scope.isActive && shown < target.length) {
            val remaining = target.length - shown
            shown = (shown + stepFor(remaining)).coerceAtMost(target.length)
            onFrame(target.substring(0, shown))
            delay(intervalMs)
        }
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "reveal done $shown chars in ${System.currentTimeMillis() - startedAt}ms")
        }
    }

    /** 落后越多每帧追得越多，既保证不落后太远，也避免收尾拖沓 */
    private fun stepFor(remaining: Int): Int {
        for (i in thresholds.indices) {
            if (remaining > thresholds[i]) return steps.getOrElse(i) { steps.last() }
        }
        return steps.last()
    }

    companion object {
        private const val TAG = "StreamTrace"
        private const val DEFAULT_INTERVAL_MS = 24L

        /** 落后字数 > 240 / 90 / 30 时分别每帧推 6 / 4 / 2 字，其余每帧 1 字 */
        private val DEFAULT_THRESHOLDS = intArrayOf(240, 90, 30)
        private val DEFAULT_STEPS = intArrayOf(6, 4, 2, 1)
    }
}
