package com.qwenpaw.chat.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.content.ContextCompat

/**
 * 审批面板的触觉提醒。
 *
 * 审批期间 Agent 是**阻塞**等着的（服务端内存态 300s，到期直接按超时处理），
 * 而面板恰恰可能在「用户切到别的 App」「手机揣在口袋里」的时候弹出来，
 * 只有视觉提示很容易整条审批过期，所以补一次震动。
 *
 * VIBRATE 是 normal 权限（安装即授予，没有运行时弹窗）；真正的申请动作放在启动入口
 * LoginActivity 统一做，这里只保留「没授权就不震」的兜底判断。
 */
object HapticAlert {

    /**
     * 四连震：[震, 停, 震, 停, 震, 停, 震] × 720ms/240ms，总时长 3600ms，有效震动 2.88s。
     *
     * 长度是实测调出来的，不是估算：用「800ms 震 + 200ms 停」在主页面连震 60s，
     * 用户体感「强烈感受到」；220/320ms 的两段在面板上则被形容成「没有振动」。
     *
     * 为什么是脉冲串而不是把两段简单拉长到 1.7s：单段超过 1.5s 后体感上等同「一直嗡嗡响」，
     * 听不出节奏也听不出结束；720/240 的节拍单段仍落在被确认有效的 800ms 量级，
     * 四拍累计够长（口袋/包里也能感知），又保留了「有事件发生」的节奏感。
     */
    private val APPROVAL_TIMINGS = longArrayOf(0, 720, 240, 720, 240, 720, 240, 720)

    /** 满振幅（1..255）。不写 DEFAULT_AMPLITUDE：那条路会把力度交给「触感强度」设置，见下方 usage 说明 */
    private val APPROVAL_AMPLITUDES = intArrayOf(0, 255, 0, 255, 0, 255, 0, 255)

    /**
     * **必须指定 usage**，这是这个类唯一容易踩的坑。
     *
     * 单参 `vibrate(effect)` 会让系统按 `USAGE_TOUCH`（触感）处理，而 Android 对触感有一道
     * 门控：`Settings.System.HAPTIC_FEEDBACK_ENABLED == 0` 时整条振动被降级甚至丢弃。
     * 实测机器上该开关就是 0（`haptic_feedback_enabled=0`，触感通道振幅 `0.0`），
     * 结果 dumpsys 里能看到 `finished / usage: TOUCH` 但马达不动——代码没错、权限也没错，
     * 就是走错了通道。
     *
     * 审批本该是「通知」级别：走 USAGE_NOTIFICATION 既绕开触感门控，又照常受
     * 「铃声音量振动强度」缩放和勿扰策略约束，语义也对。
     */
    private fun notificationAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

    /**
     * 弹审批面板时震一下。优先级低：没权限、没马达、ROM 限制导致失败都不该影响面板本身，
     * 所以整段包在 runCatching 里，也不向调用方抛错。
     */
    fun approval(context: Context) {
        if (!canVibrate(context)) return
        val vibrator = vibrator(context) ?: return
        if (!vibrator.hasVibrator()) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(
                    VibrationEffect.createWaveform(APPROVAL_TIMINGS, APPROVAL_AMPLITUDES, -1),
                    notificationAttributes()
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(APPROVAL_TIMINGS, -1)
            }
        }
    }

    /**
     * 是否允许震：没授权不震；**静音模式也不震**——
     * 半夜手机被调成静音时把用户震醒，比错过一条审批更糟。响铃/震动模式都正常震。
     */
    fun canVibrate(context: Context): Boolean {
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.VIBRATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return false
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        return audio?.ringerMode != AudioManager.RINGER_MODE_SILENT
    }

    /** API 31 起 Vibrator 由 VibratorManager 托管（多马达设备取默认马达） */
    private fun vibrator(context: Context): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                ?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
}
