package com.qwenpaw.chat.network

import com.google.gson.Gson
import com.qwenpaw.chat.model.ApprovalAckResponse
import com.qwenpaw.chat.model.ApprovalOutcome
import com.qwenpaw.chat.model.PendingApproval
import com.qwenpaw.chat.model.PushMessagesResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 审批(审计)接口 —— 对照 docs/qwenpaw/09 approval api.md。
 *
 * - GET  /api/console/push-messages  待审批列表（**只有它有 tool_params**，别用 /api/approval/list）
 * - POST /api/approval/approve       允许（scope=exact 只记本次；similar 等于自开白名单，本 App 不提供）
 * - POST /api/approval/deny          拒绝（reason 会原样出现在 Agent 收到的消息里）
 *
 * 两个容易踩的点：
 * 1. approve/deny 的 `session_id` 必须传 pending 的 **root_session_id**，传 session_id（可能是 sub-*）会 403；
 * 2. 同一条 request_id 第二次提交返回 **404**（记录已从内存移除），不是 409 —— 两者都当「已完成」，
 *    否则轮询循环会一直重试。
 */
class ApprovalService(
    private val baseUrl: String,
    private val authToken: String? = null
) {

    private val gson = Gson()

    /**
     * 拉取全部待审批（服务端不按会话过滤，调用方自己按 root_session_id 筛）。
     * 失败时返回 Result.failure，轮询方直接跳过本轮，不打扰用户。
     */
    suspend fun getPendingApprovals(): Result<List<PendingApproval>> = withContext(Dispatchers.IO) {
        try {
            val (code, body) = request("/api/console/push-messages", method = "GET", body = null)
            if (code !in 200..299) {
                return@withContext Result.failure(Exception("HTTP $code: $body"))
            }
            val response = gson.fromJson(body, PushMessagesResponse::class.java)
            Result.success(response?.pending_approvals.orEmpty())
        } catch (e: Exception) {
            e.printStackTrace()
            Result.failure(e)
        }
    }

    /**
     * 允许执行。
     * @param scope exact（默认，只放行本次字面目标）/ similar（写入白名单，后续同类不再询问）
     */
    suspend fun approve(
        requestId: String,
        rootSessionId: String,
        scope: String = "exact"
    ): Result<ApprovalOutcome> = withContext(Dispatchers.IO) {
        val body = gson.toJson(
            mapOf(
                "request_id" to requestId,
                "session_id" to rootSessionId,
                "scope" to scope
            )
        )
        submit("/api/approval/approve", body)
    }

    /** 拒绝执行；[reason] 会出现在 Agent 收到的消息里，写清楚原因它才不会盲目重试 */
    suspend fun deny(
        requestId: String,
        rootSessionId: String,
        reason: String = "用户在 App 中拒绝"
    ): Result<ApprovalOutcome> = withContext(Dispatchers.IO) {
        val body = gson.toJson(
            mapOf(
                "request_id" to requestId,
                "session_id" to rootSessionId,
                "reason" to reason
            )
        )
        submit("/api/approval/deny", body)
    }

    private fun submit(path: String, body: String): Result<ApprovalOutcome> {
        return try {
            val (code, text) = request(path, method = "POST", body = body)
            when (code) {
                in 200..299 -> {
                    val ack = runCatching {
                        gson.fromJson(text, ApprovalAckResponse::class.java)
                    }.getOrNull()
                    Result.success(ApprovalOutcome.Applied(ack?.message))
                }
                // 记录已处理 / 已超时：等价于完成，不重试
                404, 409 -> Result.success(ApprovalOutcome.AlreadyResolved(code))
                else -> Result.failure(Exception("HTTP $code: $text"))
            }
        } catch (e: Exception) {
            e.printStackTrace()
            Result.failure(e)
        }
    }

    /** 返回 (状态码, 响应体)，非 2xx 不抛异常，交给调用方判定 */
    private fun request(path: String, method: String, body: String?): Pair<Int, String> {
        val connection = URL("$baseUrl$path").openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = method
            connection.setRequestProperty("Content-Type", "application/json")
            if (!authToken.isNullOrEmpty()) {
                connection.setRequestProperty("Authorization", "Bearer $authToken")
            }
            connection.connectTimeout = 10000
            connection.readTimeout = 15000
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Length", body.toByteArray(Charsets.UTF_8).size.toString())
                val os: OutputStream = connection.outputStream
                os.write(body.toByteArray(Charsets.UTF_8))
                os.flush()
                os.close()
            }

            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = if (stream != null) {
                val reader = BufferedReader(InputStreamReader(stream, "UTF-8"))
                val content = reader.readText()
                reader.close()
                content
            } else ""
            code to text
        } finally {
            connection.disconnect()
        }
    }
}
