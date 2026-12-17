package com.wangzan101.mika.memory

import com.wangzan101.mika.core.learn.memory.ProfileBackend
import com.wangzan101.mika.core.learn.memory.ProfileEntry
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.settings.KeyCipher
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 与普通记忆分开的用户画像文件；全量原子替换，保留被替代条目。
 * 写后读回核对：改名失败（[AtomicFiles.write] 返回 false）或读回对不上就抛，
 * 上层如实报没存上——以前返回值没人看，存没存上全凭运气。
 */
class FileProfileBackend(private val file: File, private val cipher: KeyCipher) : ProfileBackend {
    private val codec = ListSerializer(ProfileEntry.serializer())
    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized override fun read(): List<ProfileEntry> =
        if (!file.exists()) emptyList() else json.decodeFromString(codec, cipher.decrypt(file.readBytes()).toString(Charsets.UTF_8))

    @Synchronized override fun write(entries: List<ProfileEntry>) {
        file.parentFile?.mkdirs()
        val bytes = cipher.encrypt(json.encodeToString(codec, entries).toByteArray(Charsets.UTF_8))
        check(AtomicFiles.write(file, bytes, durable = true)) { "profile file could not be written" }
        check(read() == entries) { "profile file did not persist as written" }
    }
}
