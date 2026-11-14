package dev.tvlink

/**
 * "开机自动打开 ADB" through the Aerial launcher (github.com/pengchujin/aerial-tv), when it is on the TV.
 *
 * Aerial holds WRITE_SECURE_SETTINGS (granted over ADB at install) and, with its keep_adb option on,
 * switches ADB back on at every boot; on the Mi TV 4 generation (Android 6) it also walks the setting
 * through 0 and back when adbd is not listening after a reboot. The option is set through Aerial's
 * config receiver, which only answers senders holding WRITE_SECURE_SETTINGS: the ADB shell, i.e. us.
 * The receiver replies with the current state ("keep_adb=true guard_off_in_standby=false").
 *
 * Aerial ends keep_adb by itself when the owner switches ADB off in the TV's settings while using
 * the TV, so the state is read again each time rather than remembered.
 */
object AerialAdb {
    private const val PACKAGE = "app.orchard.tv"
    private const val CONFIG = "am broadcast -a $PACKAGE.CONFIG -n $PACKAGE/.guard.ConfigReceiver"

    /** keep_adb as Aerial reports it, or null when Aerial (or its config receiver) is not on the TV. */
    fun read(session: TvSession): Boolean? = parse(session.exec("$CONFIG 2>&1"))

    /**
     * Turns keep_adb on or off. Turning it on also (re)grants the permission it needs, in case
     * Aerial was installed without it. Returns the state Aerial reports afterwards.
     */
    fun set(session: TvSession, keep: Boolean): Result<Boolean> {
        if (keep) {
            val grant = session.exec("pm grant $PACKAGE android.permission.WRITE_SECURE_SETTINGS 2>&1").trim()
            Diag.i("AerialAdb", "grant -> ${grant.ifEmpty { "ok" }}")
            if (grant.isNotEmpty()) return Result.failure(IllegalStateException("无法授权 Aerial：$grant"))
        }
        val out = session.exec("$CONFIG --ez keep_adb $keep 2>&1")
        Diag.i("AerialAdb", "keep_adb $keep -> ${out.trim()}")
        val state = parse(out) ?: return Result.failure(IllegalStateException("Aerial 无响应"))
        return Result.success(state)
    }

    internal fun parse(broadcastOutput: String): Boolean? =
        Regex("""keep_adb=(true|false)""").find(broadcastOutput)?.groupValues?.get(1)?.toBooleanStrict()
}

/** Aerial on one TV: not looked for yet, not there, or there with its keep_adb option. */
sealed interface AerialState {
    data object Unknown : AerialState
    data object Absent : AerialState
    data class Present(val keepAdb: Boolean) : AerialState
}
