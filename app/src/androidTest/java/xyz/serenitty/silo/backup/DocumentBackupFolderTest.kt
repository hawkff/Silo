package xyz.serenitty.silo.backup

import android.database.MatrixCursor
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class DocumentBackupFolderTest {
    private val tree = DocumentsContract.buildTreeDocumentUri("org.example.documents", "root")
    private val folder = DocumentBackupFolder(InstrumentationRegistry.getInstrumentation().targetContext, tree)

    private fun listing() = MatrixCursor(arrayOf(
        Document.COLUMN_MIME_TYPE, Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
    ))

    @Test
    fun readsFilesByColumnNameAndKeepsTheirTreeAccess() {
        listing().use { cursor ->
            cursor.addRow(arrayOf(Document.MIME_TYPE_DIR, "root/folder", "folder"))
            cursor.addRow(arrayOf("application/json", "root/file", "backup.json"))
            val file = folder.readFiles(cursor).single()
            assertEquals("backup.json", file.name)
            assertEquals(DocumentsContract.buildDocumentUriUsingTree(tree, "root/file").toString(), file.id)
        }
    }

    @Test
    fun refusesPartialListings() {
        listing().use { cursor ->
            cursor.extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
            assertThrows(IOException::class.java) { folder.readFiles(cursor) }
            cursor.extras = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, "Unavailable") }
            assertThrows(IOException::class.java) { folder.readFiles(cursor) }
        }
    }
}
