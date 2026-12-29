package me.weishu.kernelsu.ui.util

import android.content.Context
import android.provider.Settings
import java.security.MessageDigest
import java.util.Locale

/**
 * 设备码：32 位小写十六进制字符串（MD5(ANDROID_ID)），用于卡密绑定与 GZ 加密会话。
 *
 * 同一台手机（同一 ANDROID_ID）无论重装多少次 App 得到的值都相同；用于卡密绑定时，
 * 请求头 `x-gz-device`、请求体 `device`/`device_id` 与界面显示的「设备码」统一使用此值。
 * 切换算法后，旧 12 位设备码绑定的卡密需在后台解绑后才能绑定到新码。
 */
object DeviceCode {
    @JvmStatic
    fun get(context: Context): String {
        return try {
            val id = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ANDROID_ID
            ) ?: "unknown"
            val md = MessageDigest.getInstance("MD5")
            val d = md.digest(id.toByteArray(Charsets.UTF_8))
            val hex = StringBuilder(32)
            for (b in d) hex.append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
            hex.toString()
        } catch (e: Exception) {
            "00000000000000000000000000000000"
        }
    }
}
