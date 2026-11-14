package dev.tvlink

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay

/** An app installed on the TV. */
data class TvApp(val packageName: String, val label: String, val system: Boolean, val enabled: Boolean)

/**
 * The TV's apps plus the launcher the Home key opens. [homeKnown] is false when the list came from
 * adb alone, which cannot tell the default launcher; [defaultHome] null with [homeKnown] means none
 * is set (the TV would ask which launcher to use). [canDisable] is false when the TV refuses
 * `pm disable-user` to the shell (Xiaomi's Android 6 generation does), null when not known.
 * [tweaks] holds the ad switches this TV offers, each with its current state (true = on).
 * [keepAdb] is Aerial's "开机自动打开 ADB" option, null when Aerial is not on the TV (see [AerialAdb]).
 */
data class TvAppList(
    val apps: List<TvApp>,
    val defaultHome: String?,
    val homeKnown: Boolean,
    val canDisable: Boolean? = null,
    val tweaks: Map<Tweak, Boolean> = emptyMap(),
    val keepAdb: Boolean? = null,
)

/**
 * Ad switches that work where disabling apps does not (documented for the Mi TV 4 generation by
 * github.com/Gathin23/cleanyourtv, docs/devices/xiaomi-mitv4-ansm0.md). Both are undone exactly.
 */
enum class Tweak(val title: String, val description: String) {
    BootAd("开机广告", "关掉后开机只显示小米 logo"),
    PushNotifications("推送通知", "只屏蔽营销通知，不影响安装应用"),
}

/** How safe an app is to disable. */
enum class AppLevel { Recommended, Optional, Protected }

data class AppAdvice(val name: String?, val description: String, val level: AppLevel)

/**
 * The TV's apps for the "应用管理" page: listing, enabling/disabling (`pm disable-user` / `pm enable`,
 * reversible, never uninstalling), the ad switches ([Tweak]), and advice per app. The advice table
 * was written from a survey of a Mi TV 4A (Android 6); unknown apps fall back to rules (core Android
 * parts are protected).
 */
object TvApps {
    private const val PUSH_SERVICE = "com.xiaomi.mitv.tvpush.tvpushservice"
    private const val IME_WAIT_MS = 4_000L

    suspend fun load(session: TvSession): TvAppList = coroutineScope {
        // Asking Aerial boots a VM on the TV (a second or two on an old one): run it alongside.
        val keepAdb = async(Dispatchers.IO) { runCatching { AerialAdb.read(session) }.getOrNull() }
        val list = fromIme(session) ?: fromAdb(session)
        list.copy(canDisable = probeDisable(session), tweaks = readTweaks(session, list.apps), keepAdb = keepAdb.await())
    }

    /**
     * Real labels and the default launcher come from the TV-side IME. Right after connecting it may
     * not be up yet, so wait for it a little before falling back to adb (package names only).
     */
    private suspend fun fromIme(session: TvSession): TvAppList? {
        val deadline = System.currentTimeMillis() + IME_WAIT_MS
        while (true) {
            session.remoteInput.value?.listApps()?.takeIf { it.apps.isNotEmpty() }?.let { return it }
            if (System.currentTimeMillis() >= deadline) return null
            delay(500)
        }
    }

    private fun fromAdb(session: TvSession): TvAppList {
        val out = session.exec("pm list packages -s; echo ---; pm list packages -3; echo ---; pm list packages -d")
        val sections = out.split("---").map { part ->
            part.lines().map { it.trim() }.filter { it.startsWith("package:") }.map { it.removePrefix("package:") }.toSet()
        }
        val system = sections.getOrElse(0) { emptySet() }
        val user = sections.getOrElse(1) { emptySet() }
        val disabled = sections.getOrElse(2) { emptySet() }
        val apps = (system + user).map { pkg ->
            TvApp(pkg, label = CATALOG[pkg]?.name ?: pkg, system = pkg in system, enabled = pkg !in disabled)
        }
        return TvAppList(apps, defaultHome = null, homeKnown = false)
    }

    /**
     * Whether the shell may change an app's enabled state, read from the shell package's granted
     * permissions (nothing is changed: even `pm enable` on an enabled app would restart it). Xiaomi's
     * Android 6 firmware leaves CHANGE_COMPONENT_ENABLED_STATE out and refuses every package with
     * "Permission Denial: attempt to change component state". A refusal seen later also counts.
     */
    private fun probeDisable(session: TvSession): Boolean? =
        parseShellPermissions(session.exec("dumpsys package com.android.shell")).also { Diag.i("TvApps", "can disable: $it") }

    internal fun parseShellPermissions(dump: String): Boolean? = when {
        "CHANGE_COMPONENT_ENABLED_STATE: granted=true" in dump -> true
        "permissions:" in dump -> false // the dump is there, the permission is not
        else -> null
    }

    fun isRefusal(message: String) = "Permission Denial" in message || "SecurityException" in message

    private fun readTweaks(session: TvSession, apps: List<TvApp>): Map<Tweak, Boolean> {
        val xiaomi = apps.any { it.packageName.startsWith("com.xiaomi.") || it.packageName.startsWith("com.mitv.") }
        if (!xiaomi) return emptyMap()
        val hasPush = apps.any { it.packageName == PUSH_SERVICE }
        val out = session.exec("echo boot_ad=\$(settings get system boot_ad_switch)" + if (hasPush) "; appops get $PUSH_SERVICE 2>&1" else "")
        return parseTweaks(out, hasPush)
    }

    internal fun parseTweaks(out: String, hasPush: Boolean): Map<Tweak, Boolean> = buildMap {
        // Unset (null) on a stock set means the ad plays; only 0 turns it off.
        val bootAd = Regex("""boot_ad=(\S*)""").find(out)?.groupValues?.get(1)
        if (bootAd != null) put(Tweak.BootAd, bootAd != "0")
        if (hasPush) put(Tweak.PushNotifications, !Regex("""POST_NOTIFICATION: (deny|ignore)""").containsMatchIn(out))
    }

    /** Switches a [Tweak] and reads it back. Returns null on success, else what went wrong. */
    fun setTweak(session: TvSession, tweak: Tweak, on: Boolean): String? {
        val command = when (tweak) {
            Tweak.BootAd -> if (on) "settings delete system boot_ad_switch" else "settings put system boot_ad_switch 0"
            Tweak.PushNotifications -> "appops set $PUSH_SERVICE POST_NOTIFICATION ${if (on) "allow" else "deny"}"
        }
        val out = session.exec("$command 2>&1").trim()
        val now = readTweaks(session, listOf(TvApp(PUSH_SERVICE, "", system = true, enabled = true)))[tweak]
        Diag.i("TvApps", "$command -> ${out.ifEmpty { "ok" }}, now $now")
        return if (now == on) null else out.ifEmpty { "未生效" }
    }

    /** Returns null on success, else the TV's message. */
    fun setEnabled(session: TvSession, list: TvAppList, packageName: String, enabled: Boolean): String? {
        require(enabled || advice(packageName, true, list).level != AppLevel.Protected) { "受保护的应用" }
        val command = if (enabled) "pm enable $packageName" else "pm disable-user --user 0 $packageName"
        val out = session.exec(command).trim()
        Diag.i("TvApps", "$command -> $out")
        val ok = if (enabled) "new state: enabled" in out else "new state: disabled" in out
        return if (ok) null else out.ifEmpty { "无返回" }
    }

    /** Preinstalled by the maker (system flag, or a known vendor prefix for apps shipped in /data/app). */
    fun isPreinstalled(app: TvApp): Boolean = app.system || VENDOR_PREFIXES.any { app.packageName.startsWith(it) }

    fun advice(packageName: String, preinstalled: Boolean, list: TvAppList? = null): AppAdvice {
        // Never offer to turn off the launcher the Home key opens.
        if (list?.homeKnown == true && packageName == list.defaultHome) {
            return AppAdvice(null, "当前默认桌面", AppLevel.Protected)
        }
        CATALOG[packageName]?.let { return it }
        return when {
            // "android.*" are system resource overlays.
            packageName == "android" || packageName.startsWith("com.android.") || packageName.startsWith("android.") ->
                AppAdvice(null, "Android 系统组件", AppLevel.Protected)
            packageName.startsWith("dev.tvlink") -> AppAdvice(null, "TVLink 在电视上的组件", AppLevel.Protected)
            packageName.startsWith("com.google.android.webview") -> AppAdvice(null, "网页内核，很多应用要用", AppLevel.Protected)
            packageName.startsWith("com.droidlogic") -> AppAdvice(null, "芯片厂商的系统组件", AppLevel.Protected)
            // Only catalogued preinstalled apps are offered; unknown ones are left alone.
            preinstalled -> AppAdvice(null, "", AppLevel.Protected)
            else -> AppAdvice(null, "", AppLevel.Optional)
        }
    }

    private val VENDOR_PREFIXES = listOf(
        "com.xiaomi.", "com.mitv.", "com.miui.", "com.mi.", "com.duokan.", "com.milink.", "com.xm.",
        "mitv.", "cleantools.mitv.", "com.sohu.inputmethod.sogou.tv",
    )

    private fun rec(name: String, desc: String) = AppAdvice(name, desc, AppLevel.Recommended)
    private fun opt(name: String, desc: String) = AppAdvice(name, desc, AppLevel.Optional)
    private fun keep(name: String, desc: String) = AppAdvice(name, desc, AppLevel.Protected)

    private val CATALOG: Map<String, AppAdvice> = mapOf(
        // Ads, analytics, reporting: no visible feature depends on them.
        "com.miui.systemAdSolution" to rec("系统广告", "开机和推荐位广告"),
        "com.miui.tv.analytics" to rec("数据统计", "使用数据上报"),
        "com.xiaomi.statistic" to rec("数据统计", "使用数据上报"),
        "com.xiaomi.devicereport" to rec("设备信息上报", ""),
        "com.mitv.shoplugin" to rec("购物插件", "电视购物"),

        // Features some people use.
        "com.xiaomi.voicecontrol" to opt("语音控制", "遥控器语音、小爱同学"),
        "com.xiaomi.smarthome.tv.service" to opt("米家智能家居", "用电视控制米家设备"),
        "com.xiaomi.mi_connect_service" to opt("小米互联", "小米手机与电视联动"),
        "com.xiaomi.mitv.karaoke.service" to opt("K 歌服务", "唱 K 用"),
        "com.xiaomi.gamecenter.sdk.service.mibox" to opt("游戏中心服务", "电视游戏用"),
        "com.mitv.cloudcontrol" to opt("云控", "远程下发配置，用途不明"),
        "com.xiaomi.mitv.upgrade" to opt("系统升级", "关掉后不再自动升级"),
        "com.mitv.screensaver" to opt("智能屏保", "小米屏保"),
        "com.mitv.gallery" to opt("相册", "看照片用"),
        "com.xiaomi.mimusic2" to opt("音乐", "听音乐用"),
        "com.xiaomi.mitv.tvmanager" to opt("电视管家", "自带清理加速"),
        "cleantools.mitv.com.tvcleantools" to opt("清理工具", "自带清理"),
        "com.mitv.care" to opt("电视关怀", "电视管家类服务"),
        "com.xiaomi.mitv.remotecontroller.service" to opt("手机遥控服务", "小米手机遥控用，关后检查实体遥控器"),
        "com.xiaomi.mitv.smartshare" to opt("无线投屏", "手机投屏用"),
        "com.xiaomi.upnp" to opt("DLNA 投屏", "手机投屏用"),
        "com.xiaomi.mitv.mediaexplorer" to opt("高清播放器", "播放 U 盘、本地视频"),
        "com.xiaomi.mitv.media" to opt("媒体服务", "用途不明，关前确认"),

        // Needed for the TV to work, or too unclear to risk.
        // Kept even when another launcher is the default: ADB is off after every reboot on this TV, so
        // if that launcher ever broke there would be no way back short of a factory reset.
        "com.mitv.tvhome" to keep("小米桌面", "电视主界面"),
        "com.xiaomi.mitv.systemui" to keep("系统界面", "状态栏、弹窗等"),
        "com.xiaomi.mitv.settings" to keep("设置", "系统设置"),
        "com.xiaomi.mitv.providers.settings" to keep("设置存储", "系统设置数据"),
        "com.xiaomi.mitv.tvplayer" to keep("电视播放器", "信号源和电视播放"),
        "mitv.service" to keep("电视服务", "电视核心服务"),
        "com.xiaomi.account" to keep("小米账号", "会员、支付要用"),
        "com.xiaomi.account.auth" to keep("小米账号授权", "会员、支付要用"),
        "com.xiaomi.mitv.pay" to keep("支付", "购买会员要用"),
        "com.xiaomi.mitv.payment" to keep("支付", "购买会员要用"),
        "com.xiaomi.mitv.appstore" to keep("应用商店", "安装和更新应用"),
        "com.sohu.inputmethod.sogou.tv" to keep("搜狗输入法", "电视自带的键盘"),
        "com.xiaomi.mitv.debug" to keep("调试服务", "可能和 ADB 开关有关，关了 TVLink 可能连不上"),
        "com.xiaomi.android.TV.audio" to keep("音频调试", "系统音频组件"),
        "com.xiaomi.mitv.legal.webview" to keep("法律条款", "系统条款页面"),
        "com.xiaomi.tvqs" to keep("系统服务", "用途不确定，不建议关"),
        "com.xiaomi.mibox.lockscreen" to keep("锁屏", "用途不确定，不建议关"),
        "com.xm.webcontent" to keep("网页内容服务", "用途不确定，不建议关"),
        // From cleanyourtv's Mi TV 4 notes: the push service carries the installer allowlist (the
        // firmware blacklists installs without it); the rest carry casting and playback.
        "com.xiaomi.mitv.tvpush.tvpushservice" to keep("推送服务", "管着应用安装白名单，关了可能装不上应用"),
        "com.mitv.codec.update" to keep("解码库升级", "播放要用"),
        "com.mitv.mivideoplayer" to keep("视频播放器", "播放要用"),
        "com.mitv.videoplayer" to keep("视频播放器", "播放要用"),
        "com.duokan.airkan.tvbox" to keep("投屏接收", "投屏要用"),
        "com.xiaomi.miplay" to keep("MiPlay 投屏", "投屏要用"),
        "com.mi.miplay.mitvupnpsink" to keep("投屏接收（UPnP）", "投屏要用"),
    )
}
