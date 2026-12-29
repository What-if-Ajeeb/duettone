package com.duettone.standalone.data

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * Recursive deletion that never follows symbolic links.
 *
 * Kotlin's [File.deleteRecursively] walks through symlinked directories and
 * deletes the link target's contents. The standalone environment exposes
 * `/sdcard` folders as symlinks under `$HOME/storage`, so using it on the
 * app's rootfs wiped the phone's shared storage. This helper removes the
 * symlink itself and leaves its target untouched.
 */
object SafeFileDelete {
    fun deleteRecursivelyNoFollow(file: File): Boolean = deleteRecursivelyNoFollow(file.toPath())

    private fun deleteRecursivelyNoFollow(path: Path): Boolean {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
        val attrs = runCatching {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: return false

        var ok = true
        if (attrs.isDirectory && !attrs.isSymbolicLink) {
            runCatching {
                Files.newDirectoryStream(path).use { children ->
                    for (child in children) {
                        if (!deleteRecursivelyNoFollow(child)) ok = false
                    }
                }
            }.onFailure { ok = false }
        }
        val deleted = runCatching { Files.deleteIfExists(path) }.getOrDefault(false)
        return ok && deleted
    }
}
