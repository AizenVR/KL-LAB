package com.kllab.remote.agent

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import android.telephony.TelephonyManager

/**
 * Dados do aparelho enviados ao servidor: identidade, bateria e tipo de rede.
 */
object DeviceInfo {

    fun id(context: Context): String =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "android"

    val name: String
        get() = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    val model: String
        get() = Build.MODEL ?: "Android"

    /** Par (percentual 0..100 ou -1 se desconhecido, carregando). */
    fun battery(context: Context): Pair<Int, Boolean> {
        val intent: Intent? =
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return -1 to false
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else -1
        return percent.coerceIn(-1, 100) to charging
    }

    /** "wifi", "5g", "4g", "3g", "2g", "cellular", "ethernet", "offline" ou "other". */
    fun network(context: Context): String {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return "offline"
        val active = cm.activeNetwork ?: return "offline"
        val caps = cm.getNetworkCapabilities(active) ?: return "offline"
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "wifi"
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "ethernet"
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
            return try {
                val tm = context.getSystemService(TelephonyManager::class.java)
                when (tm?.dataNetworkType) {
                    TelephonyManager.NETWORK_TYPE_NR -> "5g"
                    TelephonyManager.NETWORK_TYPE_LTE, TelephonyManager.NETWORK_TYPE_IWLAN -> "4g"
                    TelephonyManager.NETWORK_TYPE_HSPAP,
                    TelephonyManager.NETWORK_TYPE_HSPA,
                    TelephonyManager.NETWORK_TYPE_HSDPA,
                    TelephonyManager.NETWORK_TYPE_HSUPA,
                    TelephonyManager.NETWORK_TYPE_UMTS,
                    TelephonyManager.NETWORK_TYPE_EVDO_0,
                    TelephonyManager.NETWORK_TYPE_EVDO_A,
                    TelephonyManager.NETWORK_TYPE_EVDO_B -> "3g"
                    TelephonyManager.NETWORK_TYPE_GPRS,
                    TelephonyManager.NETWORK_TYPE_EDGE,
                    TelephonyManager.NETWORK_TYPE_CDMA,
                    TelephonyManager.NETWORK_TYPE_1xRTT,
                    TelephonyManager.NETWORK_TYPE_IDEN,
                    TelephonyManager.NETWORK_TYPE_GSM -> "2g"
                    else -> "cellular"
                }
            } catch (e: SecurityException) {
                // Sem READ_PHONE_STATE: fica o rótulo genérico.
                "cellular"
            }
        }
        return "other"
    }
}
