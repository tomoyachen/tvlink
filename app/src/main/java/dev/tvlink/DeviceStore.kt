package dev.tvlink

import android.content.Context

data class TvDevice(val host: String, val port: Int = 5555, val name: String = "") {
    val address get() = "$host:$port"
    val title get() = name.ifBlank { address }
}

/** Remembers TVs that connected successfully, most recent first. */
class DeviceStore(context: Context) {
    private val prefs = context.getSharedPreferences("devices", Context.MODE_PRIVATE)

    fun all(): List<TvDevice> =
        prefs.getString(KEY, "").orEmpty().lines().filter { it.isNotBlank() }.mapNotNull { line ->
            val parts = line.split('\t')
            val port = parts.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
            TvDevice(parts[0], port, parts.getOrNull(2).orEmpty())
        }

    fun save(device: TvDevice) = write(listOf(device) + all().filter { it.address != device.address })

    fun remove(device: TvDevice) = write(all().filter { it.address != device.address })

    private fun write(devices: List<TvDevice>) {
        val text = devices.joinToString("\n") { "${it.host}\t${it.port}\t${it.name.replace(Regex("[\t\n]"), " ")}" }
        prefs.edit().putString(KEY, text).apply()
    }

    private companion object {
        const val KEY = "devices"
    }
}

/** Parses "192.168.1.5" or "192.168.1.5:5555". */
fun parseAddress(input: String): TvDevice? {
    val text = input.trim()
    if (text.isEmpty()) return null
    val host = text.substringBefore(':').trim()
    val port = if (':' in text) text.substringAfter(':').trim().toIntOrNull() ?: return null else 5555
    if (host.isEmpty() || port !in 1..65535) return null
    return TvDevice(host, port)
}
