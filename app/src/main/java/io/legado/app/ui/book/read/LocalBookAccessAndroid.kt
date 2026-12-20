package io.legado.app.ui.book.read

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import io.legado.app.utils.FileDoc
import io.legado.app.utils.find
import io.legado.app.utils.isContentScheme

object LocalBookAccessAndroid {

    fun hasContentUriReadPermission(context: Context, bookUrl: String): Boolean {
        if (!LocalBookAccessClassifier.isContentUri(bookUrl)) return false
        val uri = Uri.parse(bookUrl)
        val hasDirect = kotlin.runCatching {
            context.checkUriPermission(
                uri,
                Process.myPid(),
                Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            ) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (hasDirect) return true

        val treeUriString = LocalBookAccessClassifier.extractTreeUriString(bookUrl)
        val persistedReadUris = kotlin.runCatching {
            context.contentResolver.persistedUriPermissions
                .filter { it.isReadPermission }
                .map { it.uri.toString() }
                .toSet()
        }.getOrDefault(emptySet())
        return LocalBookAccessClassifier.hasPersistedReadGrant(
            bookUrl = bookUrl,
            treeUriString = treeUriString,
            persistedReadUris = persistedReadUris
        )
    }

    fun takePersistableUriPermission(context: Context, treeUri: Uri) {
        if (!treeUri.isContentScheme()) return
        val rwFlags =
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val rwResult = kotlin.runCatching {
            context.contentResolver.takePersistableUriPermission(treeUri, rwFlags)
        }
        if (rwResult.isFailure) {
            kotlin.runCatching {
                context.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }
    }

    fun findBookInTree(treeUri: Uri, originName: String, maxDepth: Int = 3): FileDoc? {
        if (originName.isBlank()) return null
        val rootDoc = kotlin.runCatching { FileDoc.fromUri(treeUri, true) }.getOrNull()
            ?: return null
        return kotlin.runCatching { rootDoc.find(originName, 0) }.getOrNull()
            ?: kotlin.runCatching { rootDoc.find(originName, maxDepth) }.getOrNull()
    }
}
