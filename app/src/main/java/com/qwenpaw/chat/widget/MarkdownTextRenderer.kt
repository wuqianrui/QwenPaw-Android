package com.qwenpaw.chat.widget

import android.widget.TextView
import io.noties.markwon.Markwon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Markdown 渲染器：把解析放到后台线程，避免流式输出时每帧重解析整段文本卡主线程。
 *
 * 背景：打字机每 24ms 出一帧，如果每帧都在主线程 `markwon.setMarkdown(全文)`，
 * 几百字还好，但长回答（带表格/代码块）单次解析可能 10~20ms，直接吃掉一帧以上 → 掉帧。
 *
 * 这里做两件事：
 * 1. **解析下沉**：`parse` + `render` 都在 [Dispatchers.Default] 执行，主线程只做 `setParsedMarkdown`；
 * 2. **合并请求**：同一时刻只允许一个解析任务在跑，期间的请求只更新 `pending`（最新覆盖旧的），
 *    解析完再取最新一份继续 —— 既不会排队堆积，也不会因为"每帧都取消上一个任务"导致一帧都渲染不出来。
 *
 * 每个 ViewHolder 持有一个实例（对应它自己的 TextView），因此不需要额外区分视图。
 */
class MarkdownTextRenderer(
    private val scope: CoroutineScope,
    private val markwon: Markwon
) {

    private var job: Job? = null

    /** 最近一次请求渲染的文本，用来丢弃过期结果 */
    private var requested: String = ""

    /** 等待解析的文本（null 表示没有待处理项） */
    private var pending: String? = null

    /**
     * 请求把 [markdown] 渲染到 [textView]。
     * 同一帧内多次调用只有最后一次会生效；解析在后台进行，回调时校验文本是否仍是最新。
     */
    fun render(textView: TextView, markdown: String) {
        requested = markdown
        pending = markdown
        if (job?.isActive == true) return
        job = scope.launch {
            while (true) {
                val text = pending ?: break
                pending = null
                val rendered = withContext(Dispatchers.Default) {
                    markwon.render(markwon.parse(text))
                }
                // 解析期间可能已有更新的一帧，此时丢弃这份过期结果
                if (text == requested) {
                    markwon.setParsedMarkdown(textView, rendered)
                }
                if (pending == null) break
            }
        }
    }

    /** 视图被回收/复用时调用，取消未完成的解析 */
    fun cancel() {
        job?.cancel()
        job = null
        pending = null
        requested = ""
    }
}
