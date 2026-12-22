package io.legado.app.help.storage

import android.graphics.BitmapFactory
import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.lib.webdav.WebDav
import io.legado.app.utils.GSON
import io.legado.app.utils.externalFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import splitties.init.appCtx
import java.io.File
import kotlin.coroutines.coroutineContext

internal object BackgroundRestore {
    suspend fun download(folder: WebDav?): Boolean {
        if (BackupConfig.ignoreReadConfig) return true
        var ok = true
        val missing = linkedSetOf<String>()
        val directory = File(appCtx.externalFiles.canonicalFile, "bg")
        var changed = false

        fun link(value: String): String? {
            val name = BackgroundFiles.name(value)
            val target = name?.let { runCatching { BackgroundFiles.target(directory, it) }.getOrNull() }
            if (name != value) changed = true
            if (name == null || target == null) {
                changed = true
                ok = false
                return null
            }
            if (!target.isFile) missing.add(name)
            return name
        }

        // Normalize paths even for local ZIPs and even if a later network request fails.
        synchronized(ReadBookConfig) {
            for (config in ReadBookConfig.configList + ReadBookConfig.shareConfig) {
                with(config) {
                    if (bgType == 2) bgStr = link(bgStr) ?: "#EEEEEE".also { bgType = 0 }
                    if (bgTypeNight == 2) bgStrNight = link(bgStrNight) ?: "#000000".also { bgTypeNight = 0 }
                    if (bgTypeEInk == 2) bgStrEInk = link(bgStrEInk) ?: "#FFFFFF".also { bgTypeEInk = 0 }
                }
            }
            if (changed) {
                File(ReadBookConfig.configFilePath).replaceFromTemp { it.writeText(GSON.toJson(ReadBookConfig.configList)) }
                File(ReadBookConfig.shareConfigFilePath).replaceFromTemp { it.writeText(GSON.toJson(ReadBookConfig.shareConfig)) }
            }
        }
        if (missing.isNotEmpty() && folder != null) {
            val sizes = folder.listFiles().filterNot { it.isDir }
                .associate { it.urlName.substringAfterLast('/') to it.size }
            for (name in missing) {
                coroutineContext.ensureActive()
                try {
                    BackgroundFiles.install(directory, name, sizes.getValue(name), ::isImage) {
                        // Never follow an untrusted DAV href with the current credentials.
                        WebDav(folder.path + name, folder.authorization).downloadInputStream()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    ok = false
                }
            }
        } else if (missing.isNotEmpty()) ok = false
        if (!ok) AppLog.put(appCtx.getString(R.string.restore_background_error))
        return ok
    }

    private fun isImage(file: File): Boolean {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        return options.outWidth > 0 && options.outHeight > 0 && options.outMimeType?.startsWith("image/") == true
    }
}
