package io.legado.app.help.storage

import cn.hutool.crypto.symmetric.AES
import io.legado.app.help.config.LocalConfig
import io.legado.app.utils.MD5Utils

// No-arg construction remains available to decrypt older archives, including empty-password ones.
class BackupAES(password: String = LocalConfig.password.orEmpty()) : AES(
    MD5Utils.md5Encode(password).encodeToByteArray(0, 16)
)