package com.qwenpaw.chat.network

import android.util.Log
import com.google.gson.Gson
import com.qwenpaw.chat.model.ChatRequest
import com.qwenpaw.chat.model.ChatResponse
import com.qwenpaw.chat.model.TurnUsageResponse
import com.slientwhale.library.core.widget.xcrash.XCrashUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import xcrash.XCrash
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * QwenPaw 聊天接口的 SSE 客户端（`POST /api/console/chat`）。
 *
 * 协议是 AgentScope Runtime 2.0 的扩展格式，响应体是一串 `data: {...}` 事件，
 * 按 `object` 字段分成四类（详见 [sendMessage] 内的分派注释）：
 * - `response`：整体生命周期 created → in_progress → completed / failed
 * - `message` ：一条消息开始（`type` 为 reasoning / message）或完成（带该条全文）
 * - `content` ：**token 级增量**，`status` 恒为 null，文本在顶层 `text`
 * - `turn_usage`：本轮调用量
 *
 * 注意两个易踩的坑：
 * 1. 不能用 `status != null` 过滤事件——逐字增量全是 null，会被整轮丢掉；
 * 2. `output[]` 里同时含 reasoning（模型思考）与 message（正式回答），提取正文必须按 `type` 过滤。
 *
 * 本类只负责「把字节流翻译成 [SSEEvent]」，不关心渲染节奏；
 * 逐字上屏由 `widget.Typewriter` 在 UI 层控制。
 */
class SSEClient(
    private val baseUrl: String,
    private val agentId: String,
    private val authToken: String? = null
) {
    private val gson = Gson()

    /**
     * 发送一条消息并返回事件流。调用方需在协程中 collect。
     * 网络异常、非 200、解析失败都会以 [SSEEvent.Error] 抛出，不会中断 Flow。
     */
    suspend fun sendMessage(request: ChatRequest): Flow<SSEEvent> = flow {
        val url = URL("$baseUrl/api/console/chat")
        val connection = url.openConnection() as HttpURLConnection

        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.doInput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("X-Agent-Id", agentId)
            connection.setRequestProperty("Accept", "text/event-stream")

            if (!authToken.isNullOrEmpty()) {
                connection.setRequestProperty("Authorization", "Bearer $authToken")
            }

            connection.setRequestProperty("Cache-Control", "no-cache")
            connection.setRequestProperty("Connection", "keep-alive")
            // 等效于 curl 的 --no-buffer:禁止 gzip 压缩
            // (HttpURLConnection 的透明解压会攒数据缓冲整段流),保证 SSE 事件动态实时返回
            connection.setRequestProperty("Accept-Encoding", "identity")

            connection.connectTimeout = 30 * 1000
            // 只要服务端没关闭连接，客户端就永远阻塞在 read()/readLine()
            connection.readTimeout = 0

            val writer = OutputStreamWriter(connection.outputStream, "UTF-8")
            writer.write(gson.toJson(request))
            writer.flush()
            writer.close()

            val responseCode = connection.responseCode
            if (responseCode != 200) {
                val errorReader = BufferedReader(InputStreamReader(connection.errorStream, "UTF-8"))
                val errorBody = errorReader.readText()
                errorReader.close()
                emit(SSEEvent.Error("HTTP $responseCode: $errorBody"))
                return@flow
            }

            val reader = BufferedReader(InputStreamReader(connection.inputStream, "UTF-8"))
            // 可见回答的累积文本:content 增量逐段合并,InProgress/Delta 事件携带到目前为止的完整文本,
            // 供气泡做打字机式展示
            val answer = StringBuilder()
            // 当前 message 级对象的类型(reasoning / message)。
            // 服务端先推 type=reasoning 的思考流,再推 type=message 的回答流;
            // 两类 content 增量事件除了 msg_id 没有区分字段,只能靠前一条 message 事件记住归属,
            // 否则思考文本会被拼进回答气泡。
            var contentType: String? = null
            // 气泡只在首个事件时开一次(正常是 response 级 created);
            // 若服务端没推 created,就在收到第一条 message/content 时补开,避免整轮回答无处显示
            var bubbleCreated = false
            var line: String?

            while (currentCoroutineContext().isActive) {
                line = reader.readLine()
                if (line == null) break
                if (!line.startsWith("data: ")) continue

                val data = line.substring(6).trim()
                if (data.isEmpty()) continue

                try {
                    val response = gson.fromJson(data, ChatResponse::class.java) ?: continue
                    /* 事件分派按 object 字段走,这是 AgentScope Runtime 2.0 的协议结构:
                       - object=response 整体生命周期(created/in_progress/completed/failed)
                       - object=message  一条消息开始(记录 type)或完成(带最终全文)
                       - object=content  token 级增量,status 为 null,文本在顶层 text
                       - type=turn_usage 调用量,格式只有 2.0 版本支持 */
                    if (!bubbleCreated && (response.`object` == "message" || response.`object` == "content")) {
                        bubbleCreated = true
                        emit(SSEEvent.Created(response))
                    }
                    when {
                        // ① 调用量(2.0),解析后以事件抛出供 UI 展示,不写入数据库
                        //    格式参考 docs/qwenpaw/02 respose.md ### 调用量返回
                        response.type == "turn_usage" -> {
                            val turnUsage = gson.fromJson(data, TurnUsageResponse::class.java) ?: continue
                            emit(SSEEvent.TurnUsage(turnUsage))
                        }

                        // ② token 级增量:逐字流式的真正载体。
                        //    旧逻辑只认 status 非空的事件,这类事件 status=null 会被整条丢弃,
                        //    结果整轮回答要等 response 级 completed 才一次性出现。
                        response.`object` == "content" -> {
                            if (contentType == "reasoning") continue  // 思考过程不进可见气泡
                            val chunk = response.text.orEmpty()
                            if (chunk.isNotEmpty()) {
                                emit(SSEEvent.Delta(mergeStreamText(answer, chunk)))
                            }
                        }

                        // ③ message 级:声明新消息开始(记住类型),完成时携带该消息的最终全文
                        response.`object` == "message" -> {
                            contentType = response.type
                            if (response.status == "completed" && contentType != "reasoning") {
                                val full = extractContentText(response)
                                if (full.isNotEmpty()) {
                                    answer.setLength(0)
                                    answer.append(full)
                                    emit(SSEEvent.Completed(response, full))
                                }
                            }
                        }

                        // ④ response 级生命周期 + 兜底
                        else -> when (response.status) {
                            "created" -> if (!bubbleCreated) {
                                bubbleCreated = true
                                emit(SSEEvent.Created(response))
                            }
                            "in_progress" -> {
                                val text = answer.toString()
                                if (text.isNotEmpty()) emit(SSEEvent.InProgress(response, text))
                            }
                            "completed" -> {
                                // response 级完成事件携带完整 output 时直接覆盖(含思考段与工具段);
                                // 没有 output 时保留已累积的流式文本
                                val text = extractText(response).ifEmpty { answer.toString() }
                                answer.setLength(0)
                                answer.append(text)
                                emit(SSEEvent.Completed(response, text))
                            }
                            "failed" -> {
                                emit(SSEEvent.Error(response.error?.message ?: "Unknown error"))
                            }
                            else -> emit(SSEEvent.Unknown(response))
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                    Log.e(this@SSEClient.javaClass.name,"SSEClient request",e)
                    XCrashUtils.reportCaughtException(e)
                    emit(SSEEvent.Error("Parse error: ${e.message}"))
                }
            }

            reader.close()

        } catch (e: Exception) {
            e.printStackTrace()
            emit(SSEEvent.Error("Connection error: ${e.message}"))
        } finally {
            connection.disconnect()
        }
    }.flowOn(Dispatchers.IO)

    /** 提取完成事件 output 里的完整文本(response 级完成事件使用),只取回答段,跳过思考段/工具段 */
    private fun extractText(response: ChatResponse): String {
        val sb = StringBuilder()
        if(response.output?.isNotEmpty() == true ){
            response.output.forEach { message ->
                // output 里会同时含 reasoning 段与 message 段,思考过程不能进可见气泡
                if (message.type == "reasoning") return@forEach
                message.content?.forEach { content ->
                    if (content.type == "text") {
                        sb.append(content.text.orEmpty())
                    }
                }
            }
        }
        return sb.toString()
    }

    /**
     * 提取 message 级事件(object=message)顶层 content[] 的最终全文。
     * 该类事件的 content[].delta 为 false、text 才是完整文本,和不带 output 的 response 级事件同构。
     */
    private fun extractContentText(response: ChatResponse): String {
        val sb = StringBuilder()
        response.content?.forEach { content ->
            if (content.type == "text") {
                sb.append(content.text.orEmpty())
            }
        }
        return sb.toString()
    }

    /**
     * 合并流式片段并返回到目前为止的完整文本:
     * - 新片段以已累积文本为前缀 → 服务端推送的是「到目前为止的完整文本」,直接覆盖
     * - 否则视为增量片段,追加到尾部
     */
    private fun mergeStreamText(streamed: StringBuilder, chunk: String): String {
        if (chunk.isNotEmpty()) {
            if (chunk.startsWith(streamed.toString())) {
                streamed.setLength(0)
                streamed.append(chunk)
            } else {
                streamed.append(chunk)
            }
        }
        return streamed.toString()
    }
}

/**
 * 从 SSE 字节流翻译出来的 UI 层事件。
 *
 * 只保留 UI 真正需要的语义，原始 JSON 结构不外泄到界面层；
 * [text] 字段一律是「到目前为止的完整文本」而非增量片段，调用方直接覆盖显示即可。
 */
sealed class SSEEvent {
    /** 一轮对话开始：UI 应立即创建一个空的 assistant 气泡 */
    data class Created(val response: ChatResponse) : SSEEvent()

    /**
     * token 级增量(content 事件累计后的结果)。
     * @param text 到目前为止的完整回答文本,直接覆盖气泡内容即可做打字机式刷新
     */
    data class Delta(val text: String) : SSEEvent()

    /** response 级 in_progress：仅在已累积到文本时发出（正常逐字流走 [Delta]，这条是兜底） */
    data class InProgress(val response: ChatResponse, val text: String) : SSEEvent()

    /** 本轮回答结束，[text] 为服务端确认的最终全文（已过滤思考段） */
    data class Completed(val response: ChatResponse, val text: String) : SSEEvent()

    /** 调用量统计，显示在气泡下方小字，不入库 */
    data class TurnUsage(val usage: TurnUsageResponse) : SSEEvent()

    /** 连接异常 / 非 200 / 解析失败；UI 侧需 toast 并在气泡上留痕 */
    data class Error(val message: String) : SSEEvent()

    /** 未识别的事件，交给 UI 兜底尝试取回答段文本 */
    data class Unknown(val response: ChatResponse) : SSEEvent()
}