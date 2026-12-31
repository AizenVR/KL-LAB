package com.kllab.remote

import android.content.Context
import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.TextView

/** Linha do dashboard: nome, modelo, status online, bateria, rede e IP. */
class DeviceAdapter(private val context: Context) : BaseAdapter() {

    private var items: List<RelayClient.Device> = emptyList()

    fun submit(devices: List<RelayClient.Device>) {
        items = devices
        notifyDataSetChanged()
    }

    override fun getCount(): Int = items.size

    override fun getItem(position: Int): RelayClient.Device = items[position]

    override fun getItemId(position: Int): Long = items[position].id.hashCode().toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: LayoutInflater.from(context).inflate(R.layout.item_device, parent, false)
        val device = items[position]
        val res = context.resources

        view.findViewById<TextView>(R.id.tvName).text = device.name
        view.findViewById<TextView>(R.id.tvModel).text = device.model.ifEmpty { "Android" }
        view.findViewById<TextView>(R.id.tvIp).text = device.ip.ifEmpty { "—" }

        val dot = view.findViewById<View>(R.id.dot)
        dot.backgroundTintList = ColorStateList.valueOf(
            context.getColor(if (device.online) R.color.green else R.color.muted)
        )

        val battery = view.findViewById<BatteryView>(R.id.battery)
        battery.setLevel(if (device.battery >= 0) device.battery else 0, device.charging)

        val tvBattery = view.findViewById<TextView>(R.id.tvBattery)
        tvBattery.text = if (device.battery >= 0) "${device.battery}%" else "--%"
        tvBattery.setTextColor(
            when {
                device.battery in 0..15 -> context.getColor(R.color.red)
                device.battery in 16..40 -> context.getColor(R.color.amber)
                else -> context.getColor(R.color.text)
            }
        )

        val iconRes = when (device.network) {
            "wifi" -> R.drawable.ic_wifi
            else -> R.drawable.ic_signal
        }
        val label = when (device.network) {
            "wifi" -> res.getString(R.string.net_wifi)
            "5g" -> "5G"
            "4g" -> "4G"
            "3g" -> "3G"
            "2g" -> "2G"
            "cellular" -> res.getString(R.string.net_cellular)
            "ethernet" -> res.getString(R.string.net_ethernet)
            "offline" -> res.getString(R.string.net_offline)
            else -> res.getString(R.string.net_offline)
        }
        val ivNet = view.findViewById<ImageView>(R.id.ivNet)
        ivNet.setImageResource(iconRes)
        view.findViewById<TextView>(R.id.tvNet).text = label

        val alpha = if (device.online) 1f else 0.5f
        view.findViewById<View>(R.id.card).alpha = alpha
        return view
    }
}
