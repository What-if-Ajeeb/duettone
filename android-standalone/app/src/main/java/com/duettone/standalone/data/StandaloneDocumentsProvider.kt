package com.duettone.standalone.data

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException

/**
 * Storage Access Framework (SAF) DocumentsProvider exposing the standalone app's
 * embedded Termux home directory to other Android apps (Files, MT Manager, Acode, etc.),
 * matching Termux's TermuxDocumentsProvider experience.
 */
class StandaloneDocumentsProvider : DocumentsProvider() {

    companion object {
        private const val ROOT_ID = "opencode_home"
        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_MIME_TYPES,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_AVAILABLE_BYTES,
        )
        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SIZE,
        )
    }

    private fun baseDir(): File {
        val dir = File(context!!.filesDir, "debian-rootfs/root")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
        val home = baseDir()
        result.newRow().apply {
            add(Root.COLUMN_ROOT_ID, ROOT_ID)
            add(Root.COLUMN_DOCUMENT_ID, home.absolutePath)
            add(Root.COLUMN_TITLE, "DuetTone")
            add(Root.COLUMN_SUMMARY, "Debian Linux Home")
            add(
                Root.COLUMN_FLAGS,
                Root.FLAG_SUPPORTS_CREATE or Root.FLAG_LOCAL_ONLY or Root.FLAG_SUPPORTS_IS_CHILD,
            )
            add(Root.COLUMN_MIME_TYPES, "*/*")
            add(Root.COLUMN_AVAILABLE_BYTES, home.freeSpace)
            add(Root.COLUMN_ICON, context!!.applicationInfo.icon)
        }
        return result
    }

    /** True when the resolved path stays inside the app's Debian home. */
    private fun isWithinBase(file: File): Boolean {
        val base = runCatching { baseDir().canonicalFile }.getOrNull() ?: return false
        val target = runCatching { file.canonicalFile }.getOrNull() ?: return false
        return target == base || target.path.startsWith(base.path + File.separator)
    }

    /**
     * Validates the parent directory but not the final path component, so a
     * symlink entry inside the home can be deleted or renamed without
     * touching the target it points to.
     */
    private fun isEntryWithinBase(file: File): Boolean {
        val base = runCatching { baseDir().canonicalFile }.getOrNull() ?: return false
        val abs = file.absoluteFile
        val name = abs.name
        if (name.isBlank() || name == "." || name == "..") return false
        val parent = runCatching { abs.parentFile?.canonicalFile }.getOrNull() ?: return false
        return parent == base || parent.path.startsWith(base.path + File.separator)
    }

    private fun isSimpleDisplayName(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." && !name.contains('/') && !name.contains('\\')

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val file = File(documentId)
        if (!isWithinBase(file)) return result
        includeFile(result, file)
        return result
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val parent = File(parentDocumentId)
        if (!isWithinBase(parent)) return result
        parent.listFiles()
            ?.filter { isWithinBase(it) }
            ?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
            ?.forEach { includeFile(result, it) }
        return result
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor {
        val file = File(documentId)
        if (!isWithinBase(file)) {
            throw FileNotFoundException("Outside DuetTone home: $documentId")
        }
        if (!file.exists() && !mode.contains('w')) {
            throw FileNotFoundException("Missing file: $documentId")
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val parent = File(parentDocumentId)
        if (!isWithinBase(parent)) throw FileNotFoundException("Outside DuetTone home: $parentDocumentId")
        if (!isSimpleDisplayName(displayName)) throw FileNotFoundException("Invalid name: $displayName")
        val target = File(parent, displayName)
        if (!isEntryWithinBase(target) || !isWithinBase(target)) throw FileNotFoundException("Outside DuetTone home: $displayName")
        if (mimeType == Document.MIME_TYPE_DIR) {
            if (!target.mkdirs() && !target.isDirectory) {
                throw FileNotFoundException("Failed to create directory: $displayName")
            }
        } else {
            target.parentFile?.mkdirs()
            if (!target.exists() && !target.createNewFile()) {
                throw FileNotFoundException("Failed to create file: $displayName")
            }
        }
        return target.absolutePath
    }

    override fun deleteDocument(documentId: String) {
        val file = File(documentId)
        val base = runCatching { baseDir().canonicalFile }.getOrNull() ?: return
        val canonical = runCatching { file.canonicalFile }.getOrNull()
        if (canonical == base || !isEntryWithinBase(file)) return
        if (!SafeFileDelete.deleteRecursivelyNoFollow(file) && file.exists()) {
            throw FileNotFoundException("Failed to delete: $documentId")
        }
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val src = File(documentId)
        if (!isEntryWithinBase(src)) throw FileNotFoundException("Outside DuetTone home: $documentId")
        if (!isSimpleDisplayName(displayName)) throw FileNotFoundException("Invalid name: $displayName")
        val dst = File(src.parentFile, displayName)
        if (!isEntryWithinBase(dst)) throw FileNotFoundException("Outside DuetTone home: $displayName")
        if (!src.renameTo(dst)) throw FileNotFoundException("Failed to rename $documentId")
        return dst.absolutePath
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        return runCatching {
            val parent = File(parentDocumentId).canonicalPath
            val child = File(documentId).canonicalPath
            child == parent || child.startsWith("$parent/")
        }.getOrDefault(false)
    }

    private fun includeFile(result: MatrixCursor, file: File) {
        var flags = 0
        if (file.isDirectory) {
            if (file.canWrite()) flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
        } else if (file.canWrite()) {
            flags = flags or Document.FLAG_SUPPORTS_WRITE
        }
        if (file.parentFile?.canWrite() == true) {
            flags = flags or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
        }
        val mime = if (file.isDirectory) {
            Document.MIME_TYPE_DIR
        } else {
            val ext = file.extension.lowercase()
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
        result.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, file.absolutePath)
            add(Document.COLUMN_DISPLAY_NAME, file.name.ifBlank { "DuetTone" })
            add(Document.COLUMN_SIZE, if (file.isFile) file.length() else 0L)
            add(Document.COLUMN_MIME_TYPE, mime)
            add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
            add(Document.COLUMN_FLAGS, flags)
        }
    }
}
