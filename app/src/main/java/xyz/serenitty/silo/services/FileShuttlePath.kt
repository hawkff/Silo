package xyz.serenitty.silo.services

import xyz.serenitty.silo.util.CrossProfileDocumentsProvider
import java.io.File
import java.io.IOException

internal class FileShuttlePath(private val storageRoot: File) {
    val root: File = canonicalFile(storageRoot)

    fun resolve(documentId: String?): File {
        if (documentId == null) throw SecurityException("Missing File Shuttle document ID")

        var file = File(documentId)
        if (documentId.startsWith(CrossProfileDocumentsProvider.DUMMY_ROOT)) {
            file = File(root, documentId.substring(CrossProfileDocumentsProvider.DUMMY_ROOT.length))
        } else if (file == storageRoot) {
            file = root
        } else if (root != storageRoot && isDescendant(storageRoot, file)) {
            file = File(root, file.path.substring(storageRoot.path.length + 1))
        }

        // Do not redirect a document operation to a different entry through an alias.
        // shortcut: check and use are not atomic; use descriptor-relative I/O on mutable-link storage.
        if ((root != file && !isDescendant(root, file)) || file != canonicalFile(file)) {
            throw SecurityException("Invalid File Shuttle document ID")
        }
        return file
    }

    fun documentId(file: File): String =
        if (root == file) CrossProfileDocumentsProvider.DUMMY_ROOT else file.absolutePath

    fun resolveExistingFile(documentId: String?): File? = resolve(documentId).takeIf { it.isFile }

    fun resolveBelowRoot(documentId: String?): File {
        val file = resolve(documentId)
        if (root == file) throw SecurityException("Cannot change the File Shuttle root")
        return file
    }

    companion object {
        fun isDescendant(parent: File, child: File): Boolean =
            child.path.startsWith(parent.path + File.separator)

        /** [name] with " (1)" and so on before its extension; 0 keeps it. */
        fun numbered(name: String, number: Int, isDirectory: Boolean): String {
            if (number == 0) return name
            // A leading dot marks a hidden file, not an extension.
            val dot = if (isDirectory) -1 else name.lastIndexOf('.')
            return if (dot <= 0) "$name ($number)" else "${name.substring(0, dot)} ($number)${name.substring(dot)}"
        }

        fun requireDisplayName(name: String?) {
            if (name.isNullOrEmpty() || name == "." || name == ".."
                || name.indexOf(File.separatorChar) >= 0 || name.indexOf('\u0000') >= 0) {
                throw IllegalArgumentException("File Shuttle display name must be one path component")
            }
        }

        private fun canonicalFile(file: File): File = try {
            file.canonicalFile
        } catch (e: IOException) {
            throw SecurityException("Could not resolve File Shuttle path")
        }
    }
}
