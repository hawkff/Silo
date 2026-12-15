package xyz.serenitty.silo.backup

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document as Columns
import androidx.documentfile.provider.DocumentFile
import java.io.IOException

/** A SAF tree the user picked; the caller must hold a persisted read and write grant for `treeUri`. */
class DocumentBackupFolder(context: Context, treeUri: Uri) : BackupFolder {
    private val context = context.applicationContext
    private val resolver = context.contentResolver
    private val dir = DocumentFile.fromTreeUri(context, treeUri)
        ?: throw IllegalArgumentException("Not a document tree")

    /** Operations reopen the document by [uri], so a handle never changes after it is made. */
    private class Document(val uri: Uri, override val name: String) : BackupDocument {
        override val id: String get() = uri.toString()
    }

    private val BackupDocument.uri get() = (this as Document).uri

    private fun handle(file: DocumentFile) = Document(file.uri, file.name.orEmpty())

    // fromTreeUri accepts a document URI inside the tree and opens that document.
    private fun open(document: BackupDocument) = DocumentFile.fromTreeUri(context, document.uri)

    override fun listFiles(): List<BackupDocument> {
        // DocumentFile.isFile and .name would each query the provider again for every child.
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(dir.uri, DocumentsContract.getDocumentId(dir.uri))
        val columns = arrayOf(Columns.COLUMN_DOCUMENT_ID, Columns.COLUMN_DISPLAY_NAME, Columns.COLUMN_MIME_TYPE)
        return resolver.query(children, columns, null, null, null)?.use(::readFiles)
            ?: throw IOException("Cannot list the backup folder")
    }

    internal fun readFiles(cursor: Cursor): List<BackupDocument> = buildList {
        val extras = cursor.extras
        if (extras.getBoolean(DocumentsContract.EXTRA_LOADING) || extras.containsKey(DocumentsContract.EXTRA_ERROR)) {
            throw IOException("Incomplete backup folder listing")
        }
        val id = cursor.getColumnIndexOrThrow(Columns.COLUMN_DOCUMENT_ID)
        val name = cursor.getColumnIndexOrThrow(Columns.COLUMN_DISPLAY_NAME)
        val type = cursor.getColumnIndexOrThrow(Columns.COLUMN_MIME_TYPE)
        while (cursor.moveToNext()) {
            val mimeType = cursor.getString(type)
            if (mimeType == Columns.MIME_TYPE_DIR) continue
            val documentId = cursor.getString(id)
            val displayName = cursor.getString(name)
            if (mimeType.isNullOrEmpty() || documentId.isNullOrEmpty() || displayName.isNullOrEmpty()) {
                throw IOException("Incomplete document metadata")
            }
            add(Document(DocumentsContract.buildDocumentUriUsingTree(dir.uri, documentId), displayName))
        }
    }

    override fun create(name: String, mimeType: String, bytes: ByteArray): BackupDocument {
        val file = dir.createFile(mimeType, name) ?: throw IOException("Cannot create $name")
        try {
            val output = resolver.openOutputStream(file.uri, "w") ?: throw IOException("Cannot open $name")
            output.use { it.write(bytes) }
        } catch (e: Exception) {
            val removed = try {
                file.delete()
            } catch (deleteError: Exception) {
                e.addSuppressed(deleteError)
                false
            }
            if (!removed) throw LeftoverDocumentException(runCatching { file.name }.getOrNull() ?: name, e)
            throw e
        }
        return handle(file)
    }

    override fun rename(document: BackupDocument, name: String): BackupDocument? =
        open(document)?.takeIf { it.renameTo(name) }?.let(::handle)

    override fun nameOf(document: BackupDocument): String? = open(document)?.name

    override fun read(document: BackupDocument, maxBytes: Int): ByteArray =
        resolver.openInputStream(document.uri)?.use { it.readAtMost(maxBytes) }
            ?: throw IOException("Cannot open ${document.name}")

    override fun delete(document: BackupDocument): Boolean = open(document)?.delete() == true
}
