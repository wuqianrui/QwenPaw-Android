package com.qwenpaw.chat.model

import com.google.gson.JsonElement

/**
 * 审批(审计)相关模型 —— 对照 docs/qwenpaw/09 approval api.md。
 *
 * 触发链：Agent 调工具 → ToolGuard 拿入参扫规则 → policy 判定 ASK → 服务端建 PendingApproval(内存 300s)
 * → 客户端轮询 GET /api/console/push-messages 看到它 → POST /api/approval/approve|deny 裁决。
 *
 * 注意：pending 只在服务端内存里，重启或超时后 request_id 全部失效，
 * 所以 approve/deny 的 404/409 一律当「已完成」而不是错误。
 */

/** GET /api/console/push-messages 响应：pending_approvals 里是待裁决的工具调用 */
data class PushMessagesResponse(
    val messages: List<Any>? = null,
    val pending_approvals: List<PendingApproval>? = null,
    val notification_events: List<Any>? = null
)

/**
 * 一条待审批记录。
 *
 * 关键字段（面板就是靠这几项渲染的）：
 * - [request_id] 回填 approve/deny 的唯一键，**必须**
 * - [root_session_id] approve/deny 的 session_id 要传它，传 [session_id] 会 403，**必须**
 * - [exact_target] 本次精确目标（命令原文 / 路径） —— 面板正文
 * - [findings_summary] 多行 `- [级别] 描述`，即命中的规则
 * - [severity] CRITICAL / HIGH / MEDIUM / LOW / INFO
 * - [tool_params] 工具原始入参，比 [exact_target] 更可信（doc 的结论）
 */
data class PendingApproval(
    val request_id: String? = null,
    val session_id: String? = null,
    val root_session_id: String? = null,
    val owner_agent_id: String? = null,
    val agent_id: String? = null,
    val tool_name: String? = null,
    val tool_display_name: String? = null,
    val tool_source: String? = null,
    val exact_target: String? = null,
    val similar_target: String? = null,
    val is_generalized: Boolean? = null,
    val severity: String? = null,
    val findings_count: Int? = null,
    val findings_summary: String? = null,
    val tool_params: Map<String, JsonElement>? = null,
    val source_type: String? = null,
    val driver: String? = null,
    val reasoning: String? = null,
    // Unix 秒（带小数），用来算剩余时间
    val created_at: Double? = null,
    val timeout_seconds: Double? = null
) {
    /** 面板标题里的工具名：优先服务端给的展示名 */
    val displayToolName: String
        get() = tool_display_name?.takeIf { it.isNotBlank() }
            ?: tool_name?.takeIf { it.isNotBlank() }
            ?: "工具"

    /**
     * 面板代码框正文：把 tool_params 按 `参数名: 值` 逐行展开。
     * Gson 反序列化成 LinkedTreeMap，保留服务端字段顺序；字符串值去掉 JSON 引号。
     * 没有入参时退回 [exact_target]。
     */
    fun paramsText(): String {
        val params = tool_params.orEmpty()
        if (params.isEmpty()) return exact_target.orEmpty()
        return params.entries.joinToString("\n") { (key, value) -> "$key: ${value.plainText()}" }
    }

    /** 命中的规则逐行展开，去掉服务端行首的 `- `，空行丢弃 */
    fun findingsLines(): List<String> =
        findings_summary.orEmpty()
            .lineSequence()
            .map { it.trim().removePrefix("- ").trim() }
            .filter { it.isNotEmpty() }
            .toList()

    /** 剩余毫秒（按 created_at + timeout_seconds 推算），已超时返回 0 */
    fun remainingMillis(now: Long = System.currentTimeMillis()): Long {
        val created = ((created_at ?: (now / 1000.0)) * 1000).toLong()
        val timeout = ((timeout_seconds ?: DEFAULT_TIMEOUT_SECONDS) * 1000).toLong()
        return (created + timeout - now).coerceAtLeast(0)
    }

    /** 文案用超时标签：300.0 → "300 秒" */
    fun timeoutLabel(): String =
        "${(timeout_seconds ?: DEFAULT_TIMEOUT_SECONDS).toInt()} 秒"

    companion object {
        /** 服务端 PendingApproval 默认 300s 超时 */
        const val DEFAULT_TIMEOUT_SECONDS = 300.0
    }
}

/** 字符串原样、对象/数组取 JSON 文本 */
private fun JsonElement.plainText(): String = when {
    isJsonNull -> ""
    isJsonPrimitive -> asString
    else -> toString()
}

/**
 * approve / deny 的提交结果。
 *
 * - [Applied]：服务端受理（200），Agent 的 Future 已解开
 * - [AlreadyResolved]：404 / 409 —— 记录已处理或已超时，等价于成功，不要重试
 */
sealed class ApprovalOutcome {
    data class Applied(val message: String?) : ApprovalOutcome()
    data class AlreadyResolved(val httpCode: Int) : ApprovalOutcome()
}

/** POST /api/approval/approve|deny 的响应体 */
data class ApprovalAckResponse(
    val success: Boolean? = null,
    val message: String? = null,
    val tool_name: String? = null,
    val request_id: String? = null
)
