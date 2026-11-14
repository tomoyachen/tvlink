package dev.tvlink

import android.content.Context
import android.os.Build
import dadb.AdbKeyPair
import java.io.File

/** The phone's adb identity. The TV remembers it after "always allow", so it must stay stable. */
object AdbKeys {
    fun load(context: Context): AdbKeyPair {
        val dir = File(context.filesDir, "adb")
        val privateKey = File(dir, "adbkey")
        val publicKey = File(dir, "adbkey.pub")
        if (!privateKey.exists() || !publicKey.exists()) {
            AdbKeyPair.generate(privateKey, publicKey)
            // The comment after the key is what the TV shows in its "allow debugging" dialog.
            val owner = "TVLink@" + Build.MODEL.replace(Regex("\\s+"), "_")
            publicKey.writeText(publicKey.readText().replace(" unknown@unknown", " $owner"))
        }
        return AdbKeyPair.read(privateKey, publicKey)
    }
}
