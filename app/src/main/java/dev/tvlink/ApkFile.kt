package dev.tvlink

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File

/** An APK copied into the app cache, ready to stream to the TV. */
data class ApkFile(val file: File, val displayName: String, val label: String?, val packageName: String?) {
    val title get() = label ?: displayName

    companion object {
        fun fromUri(context: Context, uri: Uri): ApkFile {
            val name = displayName(context, uri) ?: "app.apk"
            val dir = File(context.cacheDir, "incoming").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val file = File(dir, "incoming.apk")
            val input = context.contentResolver.openInputStream(uri) ?: error("无法读取文件")
            input.use { src -> file.outputStream().use { src.copyTo(it) } }
            if (!looksLikeZip(file)) {
                file.delete()
                error("不是 APK 文件")
            }
            val info = context.packageManager.getPackageArchiveInfo(file.path, 0)
            val label = info?.applicationInfo?.let { app ->
                app.sourceDir = file.path
                app.publicSourceDir = file.path
                app.loadLabel(context.packageManager).toString()
            }
            return ApkFile(file, name, label, info?.packageName)
        }

        private fun displayName(context: Context, uri: Uri): String? {
            if (uri.scheme == "file") return uri.lastPathSegment
            return context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }

        private fun looksLikeZip(file: File): Boolean =
            file.length() > 4 && file.inputStream().use { it.read() == 'P'.code && it.read() == 'K'.code }
    }
}
