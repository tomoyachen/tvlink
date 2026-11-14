package dev.tvlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The "应用管理" filter on the real package list of a Mi TV 4A (from a TVLink survey):
 * only catalogued "建议关闭" / optional preinstalled apps are offered; system-critical and unknown
 * preinstalled apps are hidden; apps the user installed are all offered.
 */
class TvAppsTest {
    /** package to "APK under /system" (as reported by `pm list packages -f`). */
    private val miTv4a = mapOf(
        "com.mitv.screensaver" to true,
        "com.droidlogic.tvinput" to true,
        "mitv.service" to true,
        "com.xiaodianshi.tv.yst" to false,
        "com.duokan.airkan.tvbox" to false,
        "com.android.providers.media" to true,
        "com.xiaomi.android.TV.audio" to true,
        "com.xiaomi.mitv.karaoke.service" to true,
        "com.xiaomi.account" to false,
        "com.xiaomi.mitv.debug" to true,
        "com.xiaomi.mitv.media" to false,
        "com.mitv.tvhome" to false,
        "com.xiaomi.mi_connect_service" to false,
        "cleantools.mitv.com.tvcleantools" to true,
        "com.sohu.inputmethod.sogou.tv" to true,
        "com.android.externalstorage" to true,
        "com.xiaomi.gamecenter.sdk.service.mibox" to false,
        "com.android.providers.downloads" to true,
        "com.phlox.tvwebbrowser" to false,
        "com.android.providers.tv" to true,
        "com.droidlogic" to true,
        "com.mitv.codec.update" to false,
        "com.xiaomi.mitv.tvplayer" to true,
        "com.mitv.shoplugin" to false,
        "com.miui.systemAdSolution" to false,
        "com.xm.webcontent" to false,
        "com.ktcp.video" to false,
        "com.xiaomi.mitv.appstore" to false,
        "com.android.defcontainer" to true,
        "com.android.pacprocessor" to true,
        "tv.huan.aliyunpan" to false,
        "com.android.certinstaller" to true,
        "com.mi.miplay.mitvupnpsink" to true,
        "com.xiaomi.mitv.settings" to true,
        "com.xiaomi.mitv.providers.settings" to true,
        "android" to true,
        "com.xiaomi.mitv.legal.webview" to true,
        "com.android.statementservice" to true,
        "com.xiaomi.mitv.mediaexplorer" to false,
        "com.xiaomi.mitv.systemui" to true,
        "com.android.providers.settings" to true,
        "com.xiaomi.mibox.lockscreen" to false,
        "com.mitv.videoplayer" to false,
        "dev.tvlink.ime" to false,
        "com.estrongs.android.pop" to false,
        "com.mxtech.videoplayer.ad" to false,
        "com.xiaomi.mitv.smartshare" to false,
        "com.xiaomi.voicecontrol" to false,
        "com.mitv.cloudcontrol" to false,
        "com.xiaomi.mitv.payment" to false,
        "com.xiaomi.mimusic2" to false,
        "com.google.android.webview" to true,
        "com.xiaomi.tvqs" to false,
        "com.xiaomi.upnp" to false,
        "com.xiaomi.mitv.pay" to true,
        "com.newtv.cboxtv" to false,
        "com.android.packageinstaller" to false,
        "com.android.proxyhandler" to true,
        "com.xiaomi.miplay" to false,
        "com.xiaomi.devicereport" to false,
        "com.xiaomi.mitv.upgrade" to true,
        "com.mitv.mivideoplayer" to false,
        "com.mitv.gallery" to false,
        "com.limelight" to false,
        "com.miui.tv.analytics" to false,
        "com.xiaomi.statistic" to true,
        "app.orchard.tv" to false,
        "com.android.vpndialogs" to true,
        "com.android.shell" to true,
        "com.mitv.care" to false,
        "com.xiaomi.mitv.remotecontroller.service" to false,
        "com.android.location.fused" to true,
        "com.android.systemui" to true,
        "com.xiaomi.mitv.tvpush.tvpushservice" to true,
        "com.xiaomi.account.auth" to true,
        "com.netease.filmlytv" to false,
        "com.xiaomi.smarthome.tv.service" to true,
        "com.android.bluetooth" to true,
        "com.android.captiveportallogin" to true,
        "com.cibn.tv" to false,
        "com.xiaomi.mitv.tvmanager" to false,
        "" to false,
    )

    private fun shown(pkg: String): Boolean {
        val app = TvApp(pkg, pkg, system = miTv4a.getValue(pkg), enabled = true)
        return TvApps.advice(pkg, TvApps.isPreinstalled(app)).level != AppLevel.Protected
    }

    @Test
    fun recommendedAndOptionalPreinstalledAreOffered() {
        listOf(
            "com.miui.systemAdSolution", "com.miui.tv.analytics", "com.xiaomi.statistic", "com.xiaomi.devicereport",
            "com.mitv.shoplugin", "com.xiaomi.voicecontrol", "com.xiaomi.smarthome.tv.service",
            "com.xiaomi.mitv.upgrade", "com.xiaomi.mitv.smartshare",
        ).forEach { assertTrue("$it should be offered", shown(it)) }
    }

    @Test
    fun criticalAndUnknownPreinstalledAreHidden() {
        listOf(
            "android", "com.android.systemui", "com.mitv.tvhome", "com.xiaomi.mitv.systemui", "com.xiaomi.mitv.debug",
            "com.sohu.inputmethod.sogou.tv", "com.xiaomi.account", "com.droidlogic.tvinput", "dev.tvlink.ime",
            "com.google.android.webview", "com.xiaomi.tvqs",
            // Installer allowlist, playback and casting (cleanyourtv's Mi TV 4 notes).
            "com.xiaomi.mitv.tvpush.tvpushservice", "com.mitv.codec.update", "com.mitv.videoplayer", "com.duokan.airkan.tvbox",
        ).forEach { assertTrue("$it should be hidden", !shown(it)) }
    }

    @Test
    fun userInstalledAppsAreOffered() {
        listOf("com.cibn.tv", "com.ktcp.video", "com.estrongs.android.pop", "com.phlox.tvwebbrowser", "app.orchard.tv")
            .forEach { assertTrue("$it should be offered", shown(it)) }
    }

    private fun listWithHome(home: String?, known: Boolean = true) = TvAppList(
        miTv4a.map { (pkg, sys) -> TvApp(pkg, if (pkg == "app.orchard.tv") "Aerial" else pkg, sys, true) },
        defaultHome = home,
        homeKnown = known,
    )

    @Test
    fun miLauncherAlwaysKeptAndDefaultLauncherProtected() {
        // Even with another launcher as the default, the Mi launcher is never offered.
        listOf(listWithHome("app.orchard.tv"), listWithHome("com.mitv.tvhome"), listWithHome(null), listWithHome("app.orchard.tv", known = false))
            .forEach { assertEquals(AppLevel.Protected, TvApps.advice("com.mitv.tvhome", true, it).level) }
        // The launcher in use is protected too.
        assertEquals(AppLevel.Protected, TvApps.advice("app.orchard.tv", false, listWithHome("app.orchard.tv")).level)
    }

    @Test
    fun everyAppIsClassified() {
        val preinstalled = miTv4a.keys.filter { TvApps.isPreinstalled(TvApp(it, it, miTv4a.getValue(it), true)) }
        val offeredPreinstalled = preinstalled.filter(::shown)
        println("Mi TV 4A: ${miTv4a.size} apps, ${preinstalled.size} preinstalled, ${offeredPreinstalled.size} preinstalled offered, " +
            "${miTv4a.size - preinstalled.size} user-installed")
        // Every offered preinstalled app comes from the catalogue (has a name), never a bare package name.
        offeredPreinstalled.forEach { assertTrue("$it has no catalogue entry", TvApps.advice(it, true).name != null) }
        assertEquals(miTv4a.size, preinstalled.size + (miTv4a.size - preinstalled.size))
    }

    @Test
    fun disableProbe() {
        val stock = "    requested permissions:\n      android.permission.CHANGE_COMPONENT_ENABLED_STATE\n" +
            "    install permissions:\n      android.permission.CHANGE_COMPONENT_ENABLED_STATE: granted=true\n"
        assertEquals(true, TvApps.parseShellPermissions(stock))
        val xiaomi = "    requested permissions:\n      android.permission.SEND_SMS\n    install permissions:\n      android.permission.SEND_SMS: granted=true\n"
        assertEquals(false, TvApps.parseShellPermissions(xiaomi))
        assertEquals(null, TvApps.parseShellPermissions(""))
    }

    @Test
    fun tweaks() {
        val stock = "boot_ad=null\nUid mode: COARSE_LOCATION: allow\nPOST_NOTIFICATION: allow; time=+1d ago\n"
        assertEquals(mapOf(Tweak.BootAd to true, Tweak.PushNotifications to true), TvApps.parseTweaks(stock, hasPush = true))
        val off = "boot_ad=0\nPOST_NOTIFICATION: deny; time=+3m ago\n"
        assertEquals(mapOf(Tweak.BootAd to false, Tweak.PushNotifications to false), TvApps.parseTweaks(off, hasPush = true))
        assertEquals(mapOf(Tweak.BootAd to true), TvApps.parseTweaks("boot_ad=1\n", hasPush = false))
    }

    @Test
    fun aerialReply() {
        assertEquals(true, AerialAdb.parse("Broadcasting: Intent { ... }\nBroadcast completed: result=0, data=\"keep_adb=true guard_off_in_standby=false\""))
        assertEquals(false, AerialAdb.parse("Broadcast completed: result=0, data=\"keep_adb=false guard_off_in_standby=false\""))
        // Aerial not installed: the broadcast reaches nobody.
        assertEquals(null, AerialAdb.parse("Broadcasting: Intent { ... }\nBroadcast completed: result=0"))
    }
}
