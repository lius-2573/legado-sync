package io.legado.app.help.storage

import java.io.File

/** Write in the destination directory so a failed copy never truncates the last good file. */
internal fun File.replaceFromTemp(write: (File) -> Unit) {
    val directory = requireNotNull(parentFile)
    check(directory.isDirectory || directory.mkdirs())
    val temp = File.createTempFile("backup-", ".part", directory)
    try {
        write(temp)
        check(temp.renameTo(this)) { "无法保存文件" }
    } finally {
        temp.delete()
    }
}
