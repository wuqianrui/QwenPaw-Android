package com.qwenpaw.chat.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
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

    /** 两短一长：[静止, 震, 停, 震, 停, 震]，总长约 0.5s——够引起注意，又不会像来电一样吓人 */
    private val APPROVAL_PATTERN = longArrayOf(0, 90, 110, 90, 110, 170)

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
                // DEFAULT_AMPLITUDE = 跟随系统「震动强度」设置，不自己定死力度
                vibrator.vibrate(
                    VibrationEffect.createWaveform(APPROVAL_PATTERN, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(APPROVAL_PATTERN, -1)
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
