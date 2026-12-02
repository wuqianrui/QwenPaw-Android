package com.qwenpaw.chat.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.qwenpaw.chat.R
import com.qwenpaw.chat.model.ChatMessage
import com.qwenpaw.chat.model.MessageSegment
import com.qwenpaw.chat.util.ImageDecode
import com.qwenpaw.chat.widget.MarkdownTextRenderer
import io.noties.markwon.Markwon
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tasklist.TaskListPlugin
import io.noties.markwon.syntax.SyntaxHighlightPlugin
import kotlinx.coroutines.CoroutineScope
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 聊天消息列表适配器。
 *
 * 两种渲染路径：
 * - **实时流式**：只有一个 assistant 气泡在长字，每 24ms 一次刷新。走 payload 局部更新
 *   （[PAYLOAD_CONTENT] / [PAYLOAD_THINKING] / [PAYLOAD_USAGE]），只动变化的那一个子视图，
 *   不重走图片解码、分段视图重建、时间格式化——否则每秒 40 次整块 rebind 会明显掉帧。
 * - **历史消息**：服务端把一轮对话聚合成带工具调用行的多段结构（[ChatMessage.segments]），
 *   按原顺序逐段渲染。
 *
 * Markdown 解析放在 [MarkdownTextRenderer] 里，每个 ViewHolder 一个实例：
 * 解析在后台线程跑、同一时刻只跑一份、期间的新帧只保留最新一份，主线程只做 `setParsedMarkdown`。
 */
class ChatAdapter(
    private val context: Context,
    private val scope: CoroutineScope
) : RecyclerView.Adapter<ChatAdapter.MessageViewHolder>() {

    private val messages = mutableListOf<ChatMessage>()
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).apply {
        timeZone = TimeZone.getTimeZone("Asia/Shanghai")
    }

    private val markwon = Markwon.builder(context)
        .usePlugin(TablePlugin.create(context))
        .usePlugin(StrikethroughPlugin.create())
        .usePlugin(TaskListPlugin.create(context))
//        .usePlugin(SyntaxHighlightPlugin.create(Prism4jThemeMonokaiExtend()))
        .build()

    fun addMessage(message: ChatMessage) {
        messages.add(message)
        notifyItemInserted(messages.size - 1)
    }

    fun updateLastMessage(content: String) {
        if (messages.isNotEmpty() && messages.last().role == "assistant") {
            val lastIndex = messages.lastIndex
            if (messages[lastIndex].content == content) return
            messages[lastIndex] = messages[lastIndex].copy(content = content)
            // 带 payload 的局部刷新:只更新正文,不重走图片解码/时间/用量等整块绑定
            notifyItemChanged(lastIndex, PAYLOAD_CONTENT)
        }
    }

    fun updateLastMessageUsage(usage: String) {
        if (messages.isNotEmpty() && messages.last().role == "assistant") {
            val lastIndex = messages.lastIndex
            messages[lastIndex] = messages[lastIndex].copy(usage = usage)
            notifyItemChanged(lastIndex, PAYLOAD_USAGE)
        }
    }

    /** 更新最后一条 Agent 气泡上方的辅助字(思考提示语);传空串即隐藏 */
    fun updateLastMessageThinking(text: String?) {
        if (messages.isNotEmpty() && messages.last().role == "assistant") {
            val lastIndex = messages.lastIndex
            if (messages[lastIndex].thinking == text) return
            messages[lastIndex] = messages[lastIndex].copy(thinking = text)
            notifyItemChanged(lastIndex, PAYLOAD_THINKING)
        }
    }

    fun getLastMessage(): ChatMessage? {
        return if (messages.isNotEmpty()) messages.last() else null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MessageViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_message, parent, false)
        // 每个 ViewHolder 自带渲染器:后台解析 Markdown,避免流式时每帧重解析卡主线程
        return MessageViewHolder(view, MarkdownTextRenderer(scope, markwon))
    }

    override fun onBindViewHolder(holder: MessageViewHolder, position: Int) {
        holder.bind(messages[position], dateFormat, markwon)
    }

    override fun onBindViewHolder(holder: MessageViewHolder, position: Int, payloads: MutableList<Any>) {
        val message = messages[position]
        // 流式输出走局部刷新:只动变化的那个子视图,跳过图片解码/分段重建等重活
        if (payloads.isNotEmpty() && message.role == "assistant" && message.segments.isEmpty()) {
            holder.bindPartial(message, payloads)
            return
        }
        holder.bind(message, dateFormat, markwon)
    }

    override fun onViewRecycled(holder: MessageViewHolder) {
        super.onViewRecycled(holder)
        // 滑出屏幕的 ViewHolder 不再需要继续解析 Markdown
        holder.cancelPendingRender()
    }

    override fun getItemCount(): Int = messages.size

    /**
     * @param renderer 该 item 专属的 Markdown 渲染器（内部含后台解析协程与合并逻辑）
     */
    class MessageViewHolder(
        itemView: View,
        private val renderer: MarkdownTextRenderer
    ) : RecyclerView.ViewHolder(itemView) {
        private val userContainer: LinearLayout = itemView.findViewById(R.id.userContainer)
        private val imageViewUserImage: ImageView = itemView.findViewById(R.id.imageViewUserImage)
        private val textViewMessage: TextView = itemView.findViewById(R.id.textViewMessage)
        private val textViewMessageTime: TextView = itemView.findViewById(R.id.textViewMessageTime)
        private val assistantContainer: LinearLayout = itemView.findViewById(R.id.assistantContainer)
        private val textViewAssistant: TextView = itemView.findViewById(R.id.textViewAssistant)
        private val textViewAssistantThinking: TextView = itemView.findViewById(R.id.textViewAssistantThinking)
        private val textViewAssistantTime: TextView = itemView.findViewById(R.id.textViewAssistantTime)
        private val textViewAssistantUsage: TextView = itemView.findViewById(R.id.textViewAssistantUsage)

        fun bind(message: ChatMessage, dateFormat: SimpleDateFormat, markwon: Markwon) {
            val timeText = dateFormat.format(Date(message.timestamp))
            when (message.role) {
                "user" -> {
                    userContainer.visibility = View.VISIBLE
                    assistantContainer.visibility = View.GONE
                    textViewAssistantThinking.visibility = View.GONE
                    textViewAssistantTime.visibility = View.GONE
                    textViewAssistantUsage.visibility = View.GONE
                    bindUserImage(message)
                    if (message.content.isEmpty()) {
                        // 纯图片消息:不显示文本气泡
                        textViewMessage.visibility = View.GONE
                    } else {
                        textViewMessage.visibility = View.VISIBLE
                        textViewMessage.text = message.content
                    }
                    textViewMessageTime.text = timeText
                }
                "assistant" -> {
                    userContainer.visibility = View.GONE
                    textViewMessage.visibility = View.GONE
                    textViewMessageTime.visibility = View.GONE
                    assistantContainer.visibility = View.VISIBLE
                    textViewAssistantTime.visibility = View.VISIBLE
                    // 思考提示语显示在气泡上方(辅助字),不占气泡内容
                    val thinking = message.thinking
                    if (thinking.isNullOrEmpty()) {
                        textViewAssistantThinking.visibility = View.GONE
                    } else {
                        textViewAssistantThinking.visibility = View.VISIBLE
                        textViewAssistantThinking.text = thinking
                    }
                    if (message.segments.isNotEmpty()) {
                        // 历史聚合消息:按原顺序渲染正文段与工具调用行
                        bindSegments(message.segments, markwon)
                    } else {
                        clearDynamicSegments()
                        textViewAssistant.visibility = View.VISIBLE
                        // 走后台解析:流式时每帧都会调用,解析不能压在主线程
                        renderer.render(textViewAssistant, message.content)
                    }
                    textViewAssistantTime.text = timeText
                    if (message.usage.isNullOrEmpty()) {
                        textViewAssistantUsage.visibility = View.GONE
                    } else {
                        textViewAssistantUsage.visibility = View.VISIBLE
                        textViewAssistantUsage.text = message.usage
                    }
                }
            }
        }

        /**
         * 局部刷新:流式输出时只更新发生变化的子视图。
         * 相比整块 [bind],省掉了图片解码、分段视图重建、时间格式化等与本帧无关的开销。
         */
        fun bindPartial(message: ChatMessage, payloads: MutableList<Any>) {
            if (payloads.contains(PAYLOAD_CONTENT)) {
                textViewAssistant.visibility = View.VISIBLE
                renderer.render(textViewAssistant, message.content)
            }
            if (payloads.contains(PAYLOAD_THINKING)) {
                val thinking = message.thinking
                if (thinking.isNullOrEmpty()) {
                    textViewAssistantThinking.visibility = View.GONE
                } else {
                    textViewAssistantThinking.visibility = View.VISIBLE
                    textViewAssistantThinking.text = thinking
                }
            }
            if (payloads.contains(PAYLOAD_USAGE)) {
                if (message.usage.isNullOrEmpty()) {
                    textViewAssistantUsage.visibility = View.GONE
                } else {
                    textViewAssistantUsage.visibility = View.VISIBLE
                    textViewAssistantUsage.text = message.usage
                }
            }
        }

        /** 视图被回收时取消未完成的 Markdown 解析 */
        fun cancelPendingRender() = renderer.cancel()

        /**
         * 用户消息图片:
         * - 本地缓存命中(发送时的文件/历史同名缓存) → 解码展示原图,圆角裁剪,点击查看大图
         * - 仅有服务端路径(服务端 media 不提供 HTTP 访问,本地无缓存) → 占位图,点击弹窗查看文件路径
         */
        private fun bindUserImage(message: ChatMessage) {
            // 图片四周圆角裁剪,避免直角超出气泡区域
            imageViewUserImage.background = ContextCompat.getDrawable(
                imageViewUserImage.context, R.drawable.bg_image_bubble
            )
            imageViewUserImage.clipToOutline = true
            val bitmap = message.imageLocalPath?.let { ImageDecode.decodeSampled(it, 720) }
            when {
                bitmap != null -> {
                    imageViewUserImage.visibility = View.VISIBLE
                    imageViewUserImage.setImageBitmap(bitmap)
                    // 文本气泡与图片之间的间距
                    (textViewMessage.layoutParams as? LinearLayout.LayoutParams)?.topMargin =
                        dp(imageViewUserImage.context, 6)
                    imageViewUserImage.setOnClickListener { view ->
                        showImageDialog(view.context, message)
                    }
                }
                message.imageServerPath != null -> {
                    imageViewUserImage.visibility = View.VISIBLE
                    imageViewUserImage.setImageResource(R.drawable.ic_image)
                    (textViewMessage.layoutParams as? LinearLayout.LayoutParams)?.topMargin =
                        dp(imageViewUserImage.context, 6)
                    imageViewUserImage.setOnClickListener { view ->
                        showTextDialog(view.context, "图片文件", message.imageServerPath!!)
                    }
                }
                else -> {
                    imageViewUserImage.visibility = View.GONE
                    imageViewUserImage.setImageBitmap(null)
                    (textViewMessage.layoutParams as? LinearLayout.LayoutParams)?.topMargin = 0
                    imageViewUserImage.setOnClickListener(null)
                }
            }
        }

        /** 点击图片气泡查看大图:全屏对话框,黑色背景,点击任意处关闭 */
        private fun showImageDialog(context: Context, message: ChatMessage) {
            val localPath = message.imageLocalPath ?: return
            val imageView = ImageView(context).apply {
                adjustViewBounds = true
                // 大图解码上限放大到 1280,兼顾清晰度与内存
                setImageBitmap(ImageDecode.decodeSampled(localPath, 1280))
                // 允许长按复制图片路径
                setOnLongClickListener {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(
                        ClipData.newPlainText("image_path", message.imageServerPath ?: localPath)
                    )
                    Toast.makeText(context, "已复制图片路径", Toast.LENGTH_SHORT).show()
                    true
                }
            }
            AlertDialog.Builder(context)
                .setView(imageView)
                .setPositiveButton("关闭", null)
                .show()
        }

        /** 渲染聚合段落:正文段复用 AI 气泡样式,工具调用行与思考行显示图标与预览(点击弹窗看全文) */
        private fun bindSegments(segments: List<MessageSegment>, markwon: Markwon) {
            clearDynamicSegments()
            textViewAssistant.visibility = View.GONE
            val context = itemView.context
            segments.forEach { segment ->
                when (segment) {
                    is MessageSegment.Text -> {
                        val textView = TextView(context).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { topMargin = dp(context, 6) }
                            setBackgroundResource(R.drawable.message_background_assistant)
                            setPadding(dp(context, 16), dp(context, 11), dp(context, 16), dp(context, 11))
                            setTextColor(
                                ContextCompat.getColor(context, R.color.assistant_message_text_color)
                            )
                            textSize = 15f
                            setTextIsSelectable(true)
                        }
                        markwon.setMarkdown(textView, segment.text)
                        assistantContainer.addView(textView)
                    }
                    is MessageSegment.Reasoning -> {
                        // 思考行:灯泡图标 + 斜体预览,点击弹窗查看思考全文
                        val row = LayoutInflater.from(context)
                            .inflate(R.layout.item_tool_call, assistantContainer, false)
                        (row.layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(context, 6)
                        row.findViewById<ImageView>(R.id.imageToolIcon)
                            .setImageResource(R.drawable.ic_reasoning)
                        row.findViewById<TextView>(R.id.textToolParams).apply {
                            text = preview(segment.text)
                            paint.textSkewX = -0.25f
                        }
                        row.setOnClickListener { showTextDialog(context, "思考过程", segment.text) }
                        assistantContainer.addView(row)
                    }
                    is MessageSegment.ToolCall -> {
                        val row = LayoutInflater.from(context)
                            .inflate(R.layout.item_tool_call, assistantContainer, false)
                        (row.layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(context, 6)
                        row.findViewById<ImageView>(R.id.imageToolIcon)
                            .setImageResource(toolIconRes(segment.toolName))
                        row.findViewById<TextView>(R.id.textToolParams).text = segment.paramText
                        row.setOnClickListener { showTextDialog(context, "工具详情", segment.paramText) }
                        assistantContainer.addView(row)
                    }
                }

            }

        }

        /** 长文本单行预览:换行替换为空格并截断到 50 字符,超长以 ... 结尾 */
        private fun preview(text: String, max: Int = 50): String {
            val flat = text.replace('\n', ' ')
            return if (flat.length <= max) flat else flat.take(max) + "..."
        }

        /** 点击段落行:弹窗显示完整文本,底部提供复制按钮 */
        private fun showTextDialog(context: Context, title: String, fullText: String) {
            val dialogView = LayoutInflater.from(context)
                .inflate(R.layout.dialog_tool_params, null)
            dialogView.findViewById<TextView>(R.id.textToolParamsFull).text = fullText
            AlertDialog.Builder(context)
                .setTitle(title)
                .setView(dialogView)
                .setPositiveButton("复制") { _, _ ->
                    val clipboard =
                        context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText(title, fullText))
                    Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("关闭", null)
                .show()
        }

        /** 清理上一次绑定追加的动态段落(保留布局中静态的 textViewAssistant) */
        private fun clearDynamicSegments() {
            for (i in assistantContainer.childCount - 1 downTo 0) {
                if (assistantContainer.getChildAt(i) !== textViewAssistant) {
                    assistantContainer.removeViewAt(i)
                }
            }
        }

        private fun dp(context: Context, value: Int): Int =
            (value * context.resources.displayMetrics.density + 0.5f).toInt()

        /** 工具名 → 图标(历史 plugin_call 段落) */
        private fun toolIconRes(toolName: String): Int = when (toolName.trim().lowercase()) {
            "skill" -> R.drawable.ic_tool_skill
            "execute_shell_command" -> R.drawable.ic_tool_terminal
            "write_file" -> R.drawable.ic_tool_write
            "read_file" -> R.drawable.ic_tool_read
            "edit_file" -> R.drawable.ic_tool_edit
            "get_current_time" -> R.drawable.ic_tool_time
            else -> R.drawable.ic_tool_generic
        }
    }

    companion object {
        // 局部刷新的 payload 标识:流式输出每 24ms 触发一次,必须走轻量路径
        private const val PAYLOAD_CONTENT = "payload_content"
        private const val PAYLOAD_THINKING = "payload_thinking"
        private const val PAYLOAD_USAGE = "payload_usage"
    }
}