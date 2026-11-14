package dev.tvlink

import android.app.Application

class TvLinkApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Diag.init(this)
        Diag.i("App", "start TVLink ${packageManager.getPackageInfo(packageName, 0).versionName}, " +
            "phone ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}")
        TvLink.init(this)
    }
}
