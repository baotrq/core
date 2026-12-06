package com.maxrave.kotlinytmusicscraper.extractor

import com.maxrave.kotlinytmusicscraper.cipher.CipherDiskCache
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUserDomainMask

/** [CipherDiskCache] under the app's Caches directory (`Caches/player-js`); iOS may purge it, which is only a cache miss. */
internal class IosCipherDiskCache(
    private val directory: Path = defaultDirectory(),
    private val fileSystem: FileSystem = FileSystem.SYSTEM,
) : CipherDiskCache {
    override fun read(name: String): String? =
        runCatching {
            val path = directory / name
            if (fileSystem.exists(path)) fileSystem.source(path).buffer().use { it.readUtf8() } else null
        }.getOrNull()

    override fun write(
        name: String,
        text: String,
    ) {
        runCatching {
            fileSystem.createDirectories(directory)
            // Written beside the target and renamed, so a process killed mid-write leaves no torn file.
            val temp = directory / "$name.tmp"
            fileSystem.sink(temp).buffer().use { it.writeUtf8(text) }
            fileSystem.atomicMove(temp, directory / name)
        }
    }

    override fun delete(name: String) {
        runCatching { fileSystem.delete(directory / name, mustExist = false) }
    }

    override fun names(): List<String> = runCatching { fileSystem.list(directory).map { it.name } }.getOrNull().orEmpty()

    companion object {
        fun defaultDirectory(): Path {
            val caches =
                (NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true).firstOrNull() as? String) ?: "/tmp"
            return caches.toPath() / "player-js"
        }
    }
}
