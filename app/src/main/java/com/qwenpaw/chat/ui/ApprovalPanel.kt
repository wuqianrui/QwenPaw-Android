package com.qwenpaw.chat.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.qwenpaw.chat.R
import com.qwenpaw.chat.model.PendingApproval
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * 审计(审批)面板 —— 工具调用命中 ToolGuard 规则时弹出，由用户选择「允许」或「拒绝」。
 *
 * 面板信息全部来自 `GET /api/console/push-messages` 的 pending_approvals 项（见 docs/qwenpaw/09 approval api.md）：
 * 工具名 / 危险等级 / 命中的规则(findings_summary) / 本次目标(exact_target 或 tool_params) / 剩余时间。
 *
 * 交互约定：
 * - 必须裁决：面板不可点外部或返回键关闭，只有 允许 / 拒绝 / 倒计时结束 三条出口
 * - 窗口整屏、根布局可点击：卡片外的手势一律被本窗口吃掉，不允许穿透到下层聊天内容
 * - 参数框点一下看全文（等宽字体 + 可复制），与历史工具调用行的「工具详情」弹窗同款
 * - 视觉沿用项目语言：白卡片、15sp 主文字、color_danger 标危险级
 */
object ApprovalPanel {

    /** 关键执行块的最大可视高度(dp)：超出就块内滚动，而不是截断内容 */
    private const val MAX_TARGET_HEIGHT_DP = 190f

    /** 背后聊天内容的压暗程度：太重会像系统强警示框，太轻又看不出"现在只能做这一件事" */
    private const val DIM_AMOUNT = 0.42f

    /**
     * 弹出面板。
     *
     * @param onDecision 裁决回调(主线程)：true = 允许，false = 拒绝。面板会先自行关闭再回调，由调用方提交接口。
     * @param onDismiss 面板关闭回调：timedOut=true 表示倒计时归零自动关闭（服务端已按超时处理），
     *                  false 表示由 允许/拒绝 关闭。调用方用它复位「正在显示审批」的状态。
     * @return 已展示的面板；入参不完整则为 null
     */
    fun show(
        activity: AppCompatActivity,
        pending: PendingApproval,
        onDecision: (allow: Boolean) -> Unit,
        onDismiss: ((timedOut: Boolean) -> Unit)? = null
    ): Dialog? {
        // request_id 是 approve/deny 的唯一键，缺了就没法裁决
        if (pending.request_id.isNullOrBlank()) {
            Toast.makeText(activity, "审批缺少 request_id", Toast.LENGTH_SHORT).show()
            return null
        }

        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_approval, null)
        bindHeader(activity, view, pending)
        bindTarget(activity, view, pending)
        val countdown = view.findViewById<TextView>(R.id.textViewApprovalCountdown)

        // 按钮在布局里自带(拒绝描边 / 允许实底),不用 AlertDialog 默认文字按钮。
        // 这里直接建 Dialog 而不是 AlertDialog:AlertController 会把自定义视图包进 wrap_content
        // 的内容面板,根布局铺不满屏,卡片外的手势就不在本窗口的可触区内(会穿透到下层)。
        val dialog = Dialog(activity, R.style.Theme_QwenPawChat_ApprovalPanel)
        dialog.setContentView(view)
        // 审批必须给出结论，避免误触外部把面板关掉后 Agent 干等到超时
        dialog.setCanceledOnTouchOutside(false)
        dialog.setCancelable(false)
        // 窗口背景置空:圆角与屏边距都交给布局(bg_approval_card + margin)。
        // 不能再用早先那种 inset 背景——窗口只有卡片那么高时,卡片外的暗区不属于本窗口,
        // 点一下就会交给下层 Activity(聊天列表的工具详情行/头像预览都在那儿)。
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        // 用户是否已经裁决过：用于区分「点按钮关闭」和「超时自动关闭」
        var decided = false
        var countdownJob: Job? = null
        // 倒计时协程挂 Activity 作用域,面板关闭时必须停,否则会一直 tick 已销毁的视图
        dialog.setOnDismissListener {
            countdownJob?.cancel()
            onDismiss?.invoke(!decided)
        }
        dialog.show()
        // 整屏铺开:根布局(全屏可点击的 FrameLayout)才是本窗口的可触区域,
        // 卡片外的区域会被它吃掉,不再有"点面板边上却触发下面聊天内容"的穿透。
        dialog.window?.apply {
            setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            // 浮层弹窗在部分 ROM/主题下会带上「非触摸模态」,带上它窗口外的点击就直接穿透到 Activity
            clearFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(DIM_AMOUNT)
        }

        // 按钮监听放在 show 之后:先记 decided 再 dismiss,才能把「裁决」和「超时」区分开
        view.findViewById<TextView>(R.id.buttonApprovalAllow).setOnClickListener {
            decided = true
            dialog.dismiss()
            onDecision(true)
        }
        view.findViewById<TextView>(R.id.buttonApprovalDeny).setOnClickListener {
            decided = true
            dialog.dismiss()
            onDecision(false)
        }

        // 倒计时归零:服务端已把它按 timed out 处理，面板自行关闭，别让用户对着 0:00 干等
        countdownJob = startCountdown(activity, countdown, pending) {
            if (dialog.isShowing) dialog.dismiss()
            Toast.makeText(activity, "审批已超时（${pending.timeoutLabel()}），已按超时处理", Toast.LENGTH_SHORT).show()
        }
        return dialog
    }

    /** 头部：工具图标 + 工具名 + 等级徽标；风险块给一句结论，规则原文降级为旁注 */
    private fun bindHeader(activity: AppCompatActivity, view: View, pending: PendingApproval) {
        view.findViewById<TextView>(R.id.textViewApprovalTool).text = pending.displayToolName

        val severity = pending.severity?.uppercase(Locale.ROOT).orEmpty()
        val isDanger = severity == "CRITICAL" || severity == "HIGH"
        val isMedium = severity == "MEDIUM"

        // 图标底随等级走：高危是整块面板里允许出现红色的地方之一，先在这里把风险说出来
        val icon = view.findViewById<ImageView>(R.id.imageViewApprovalToolIcon)
        icon.setImageResource(toolIconRes(pending.tool_name))
        icon.setColorFilter(
            ContextCompat.getColor(activity, if (isDanger) R.color.color_danger else R.color.text_primary)
        )
        view.findViewById<View>(R.id.frameApprovalToolIcon).setBackgroundResource(
            if (isDanger) R.drawable.bg_approval_tool_icon_danger else R.drawable.bg_approval_tool_icon
        )

        val chip = view.findViewById<TextView>(R.id.textViewApprovalSeverity)
        if (severity.isEmpty()) {
            chip.visibility = View.GONE
        } else {
            chip.visibility = View.VISIBLE
            chip.text = severityLabel(severity)
            chip.setTextColor(
                ContextCompat.getColor(
                    activity,
                    when {
                        isDanger -> R.color.color_danger
                        isMedium -> R.color.system_orange
                        else -> R.color.text_secondary
                    }
                )
            )
            chip.setBackgroundResource(
                when {
                    isDanger -> R.drawable.bg_approval_chip
                    isMedium -> R.drawable.bg_approval_chip_warn
                    else -> R.drawable.bg_approval_chip_neutral
                }
            )
        }

        // 风险结论只说等级能支撑的话，不替服务端猜「会删什么」，具体依据放在下面一行原文
        view.findViewById<TextView>(R.id.textViewApprovalRisk).text = when {
            severity == "CRITICAL" -> "极高风险操作，执行后可能无法撤销"
            isDanger -> "高危操作，执行后可能无法还原"
            isMedium -> "中风险操作，请确认是否符合你的意图"
            else -> "该操作需要你确认后才会执行"
        }
        view.findViewById<View>(R.id.layoutApprovalNotice).setBackgroundResource(
            if (isDanger) R.drawable.bg_approval_notice else R.drawable.bg_approval_notice_neutral
        )
        view.findViewById<View>(R.id.viewApprovalNoticeBar).setBackgroundResource(
            if (isDanger) R.drawable.bg_approval_bar_danger else R.drawable.bg_approval_bar_neutral
        )

        // 命中的规则：服务端原文是给开发看的英文 log，等级已在徽标上，去掉 "[HIGH] " 前缀后作旁注
        val findings = pending.findingsLines()
            .map { it.replace(Regex("^\\[[A-Za-z]+]\\s*"), "").trim() }
            .filter { it.isNotEmpty() }
        val findingsView = view.findViewById<TextView>(R.id.textViewApprovalFindings)
        if (findings.isEmpty()) {
            findingsView.visibility = View.GONE
        } else {
            findingsView.visibility = View.VISIBLE
            findingsView.text = if (findings.size == 1) {
                "规则：${findings.first()}"
            } else {
                findings.joinToString("\n") { "· $it" }
            }
        }
    }

    /**
     * 关键执行块：优先 tool_params（doc 认定的最可信依据），无入参时用 exact_target。
     *
     * 长内容一律不截断：块高度封顶（[MAX_TARGET_HEIGHT_DP]），超出部分靠块内滚动查看，
     * 这样"被省略掉的那半句命令"不会在用户眼前消失——审批里隐藏信息比排版难看危险得多。
     * 封顶后下方提示写清「共 N 行」，点击整块仍可进全文弹窗（等宽、可复制）。
     */
    private fun bindTarget(activity: AppCompatActivity, view: View, pending: PendingApproval) {
        val full = pending.paramsText().ifBlank { pending.exact_target.orEmpty() }
        val scroll = view.findViewById<ScrollView>(R.id.scrollApprovalTarget)
        val target = view.findViewById<TextView>(R.id.textViewApprovalTarget)
        val more = view.findViewById<TextView>(R.id.textViewApprovalMore)
        val linesTag = view.findViewById<TextView>(R.id.textViewApprovalLines)

        target.text = full.ifBlank { "（无参数）" }
        // 与历史工具调用行一致的全文弹窗:等宽、可选中、带复制。点块内任意位置都进得去
        val openFull = { showFullText(activity, pending.displayToolName, full) }
        target.setOnClickListener { openFull() }
        scroll.setOnClickListener { openFull() }

        val maxHeightPx = (MAX_TARGET_HEIGHT_DP * activity.resources.displayMetrics.density).toInt()
        // 首帧量到实际高度再封顶;封顶会再触发一次 layout,用 capped 挡住重入
        var capped = false
        scroll.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View,
                left: Int,
                top: Int,
                right: Int,
                bottom: Int,
                oldLeft: Int,
                oldTop: Int,
                oldRight: Int,
                oldBottom: Int
            ) {
                if (capped) return
                if (bottom - top <= maxHeightPx) return
                capped = true
                v.layoutParams.height = maxHeightPx
                v.requestLayout()

                // lineCount 要等 TextView 完成布局才可信,此时已经量过一遍
                val lines = target.lineCount
                linesTag.visibility = View.VISIBLE
                linesTag.text = "共 $lines 行"
                more.visibility = View.VISIBLE
                more.text = "可上下滑动查看全部 · 点击查看全文"
            }
        })
    }

    /**
     * 剩余时间倒计时。时间基准用服务端的 created_at + timeout_seconds，
     * 客户端时钟偏差过大（剩余 > 上限 / 已为负）时退回按 timeout 重新计时，避免显示 -12:34。
     *
     * @param onExpired 倒计时归零时回调（服务端此时已按 timed out 处理）
     */
    private fun startCountdown(
        activity: AppCompatActivity,
        countdown: TextView,
        pending: PendingApproval,
        onExpired: () -> Unit
    ): Job {
        val timeoutMs = ((pending.timeout_seconds ?: PendingApproval.DEFAULT_TIMEOUT_SECONDS) * 1000).toLong()
        val serverRemain = pending.remainingMillis()
        val totalMs = if (serverRemain in 1..timeoutMs) serverRemain else timeoutMs

        return activity.lifecycleScope.launch {
            var remain = totalMs
            while (isActive && remain > 0) {
                countdown.text = String.format(
                    Locale.getDefault(),
                    "剩余 %d:%02d 未处理将自动超时",
                    remain / 60000,
                    (remain / 1000) % 60
                )
                // 常态用正文灰(不是快看不见的 hint),最后 60s 转红加粗:时间压力要能读到
                val urgent = remain <= 60_000
                countdown.setTextColor(
                    ContextCompat.getColor(
                        activity,
                        if (urgent) R.color.color_danger else R.color.text_secondary
                    )
                )
                countdown.setTypeface(null, if (urgent) Typeface.BOLD else Typeface.NORMAL)
                delay(1000)
                remain -= 1000
            }
            if (isActive) onExpired()
        }
    }

    /** 全文弹窗：复用「工具详情」的等宽排版，底部提供复制 */
    private fun showFullText(context: Context, title: String, full: String) {
        if (full.isBlank()) return
        val dialogView = LayoutInflater.from(context).inflate(R.layout.dialog_tool_params, null)
        dialogView.findViewById<TextView>(R.id.textToolParamsFull).text = full
        AlertDialog.Builder(context)
            .setTitle(title)
            .setView(dialogView)
            .setPositiveButton("复制") { _, _ ->
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText(title, full))
                Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 等级 → 中文短标：与面板右上角徽标一致 */
    private fun severityLabel(severity: String): String = when (severity) {
        "CRITICAL" -> "严重"
        "HIGH" -> "高危"
        "MEDIUM" -> "中危"
        "LOW" -> "低危"
        "INFO" -> "提示"
        else -> severity
    }

    /** 工具名 → 图标（与 ChatAdapter 历史工具行的映射保持一致） */
    private fun toolIconRes(toolName: String?): Int = when (toolName?.trim()?.lowercase()) {
        "bash", "execute_shell_command", "shell" -> R.drawable.ic_tool_terminal
        "write_file", "write" -> R.drawable.ic_tool_write
        "read_file", "read" -> R.drawable.ic_tool_read
        "edit_file", "edit" -> R.drawable.ic_tool_edit
        "skill" -> R.drawable.ic_tool_skill
        "get_current_time" -> R.drawable.ic_tool_time
        else -> R.drawable.ic_tool_generic
    }
}
