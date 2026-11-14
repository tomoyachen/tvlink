package dev.tvlink

import android.app.Application

class TvLinkApp : Application() {
    override fun onCreate() {
        super.onCreate()
        TvLink.init(this)
    }
}
