package dev.tvlink

import android.content.Context
import android.net.ConnectivityManager
import android.system.ErrnoException
import android.system.OsConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket

/** What a plain TCP connect to the adb port says about a TV, without an adb handshake. */
enum class Reachability {
    /** The port accepted the connection: tapping the TV will connect. */
    Ready,

    /** Something at that IP answered but refused the port: TV in standby, adb turned off, or another device has the IP. */
    Refused,

    /** Nothing answered: TV powered off or off the network, or its IP changed. */
    Offline,
}

/** True if [e] (or a cause) is "connection refused", i.e. the host is up but the port is closed. */
fun isConnectionRefused(e: Throwable): Boolean = generateSequence(e) { it.cause }.any {
    (it is ErrnoException && it.errno == OsConstants.ECONNREFUSED) || it.message?.contains("ECONNREFUSED") == true
}

/** Finds hosts on the phone's /24 subnet that accept TCP on the adb port. */
object LanScanner {
    fun probe(host: String, port: Int, timeoutMs: Int = 1_500): Reachability = try {
        Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
        Reachability.Ready
    } catch (e: IOException) {
        if (isConnectionRefused(e)) Reachability.Refused else Reachability.Offline
    }

    fun localIpv4(context: Context): String? {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val props = cm.getLinkProperties(cm.activeNetwork) ?: return null
        return props.linkAddresses.map { it.address }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
    }

    suspend fun scan(context: Context, port: Int = 5555): List<String> = coroutineScope {
        val self = localIpv4(context) ?: return@coroutineScope emptyList()
        val prefix = self.substringBeforeLast('.')
        val limit = Semaphore(48)
        (1..254).map { "$prefix.$it" }.filter { it != self }.map { ip ->
            async(Dispatchers.IO) { limit.withPermit { if (isOpen(ip, port)) ip else null } }
        }.awaitAll().filterNotNull()
    }

    private fun isOpen(ip: String, port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(ip, port), 400); true }
    } catch (_: IOException) {
        false
    }
}
