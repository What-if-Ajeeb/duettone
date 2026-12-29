package com.duettone.standalone.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SafeFileDeleteTest {

    @Test
    fun deleteRecursivelyNoFollow_keepsSymlinkTargetsIntact() {
        val root = Files.createTempDirectory("safe-delete-root").toFile()
        try {
            val appHome = File(root, "home").apply { mkdirs() }
            val storage = File(appHome, "storage").apply { mkdirs() }
            val phoneDcim = File(root, "phone/DCIM/Camera").apply { mkdirs() }
            val photo = File(phoneDcim, "photo.jpg").apply { writeText("photo") }
            val appFile = File(appHome, "notes.txt").apply { writeText("notes") }
            Files.createSymbolicLink(File(storage, "dcim").toPath(), File(root, "phone/DCIM").toPath())
            Files.createSymbolicLink(File(storage, "shared").toPath(), File(root, "phone").toPath())

            val deleted = SafeFileDelete.deleteRecursivelyNoFollow(appHome)

            assertTrue(deleted)
            assertFalse(appHome.exists())
            assertFalse(appFile.exists())
            assertTrue("symlink target directory must survive", phoneDcim.isDirectory)
            assertTrue("symlink target file must survive", photo.isFile)
            assertTrue(photo.readText() == "photo")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun deleteRecursivelyNoFollow_deletesDanglingSymlinkWithoutTouchingTargetPath() {
        val root = Files.createTempDirectory("safe-delete-link").toFile()
        try {
            val targetDir = File(root, "missing-parent").apply { mkdirs() }
            val link = File(root, "link")
            Files.createSymbolicLink(link.toPath(), File(targetDir, "not-created").toPath())

            assertTrue(SafeFileDelete.deleteRecursivelyNoFollow(link))
            assertFalse(Files.exists(link.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
            assertTrue(targetDir.isDirectory)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun deleteRecursivelyNoFollow_handlesDeepRealDirectories() {
        val root = Files.createTempDirectory("safe-delete-real").toFile()
        try {
            val nested = File(root, "a/b/c").apply { mkdirs() }
            File(nested, "file.txt").writeText("x")

            assertTrue(SafeFileDelete.deleteRecursivelyNoFollow(root))
            assertFalse(root.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
