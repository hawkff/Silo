package xyz.serenitty.silo.util

import android.content.Context
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.os.Binder
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import xyz.serenitty.silo.BuildConfig
import xyz.serenitty.silo.R
import xyz.serenitty.silo.services.FileShuttleService
import xyz.serenitty.silo.services.IFileShuttleService
import xyz.serenitty.silo.services.IFileShuttleServiceCallback
import xyz.serenitty.silo.ui.DummyActivity
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// A document provider to show files across the profile boundary
// in the system's Documents UI.
// This is an interface to FileShuttleService
class CrossProfileDocumentsProvider : DocumentsProvider() {
    internal val shuttle = SharedServiceBind<IFileShuttleService>(BIND_TIMEOUT_MS, ::startBind)
    private val handler = Handler(Looper.getMainLooper())
    // Periodic task to release the handle to the service
    // Since DocumentsProvider may persist for a long time,
    // We just release the service when idle, thus enabling the
    // system to release memory
    private val releaseServiceTask = Runnable { shuttle.service = null }

    private val appContext: Context
        get() = context!!

    private fun startBind(deliver: (IFileShuttleService?) -> Unit) {
        // Call DummyActivity on the other side to bind the service for us
        val intent = Intent(DummyActivity.START_FILE_SHUTTLE)
        val extra = Bundle()
        extra.putBinder("callback", FileShuttleCallback({ Utility.isPairedSilo(appContext, it) }, deliver))
        intent.putExtra("extra", extra)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            Utility.transferIntentToProfile(appContext, intent)
        } catch (e: IllegalStateException) {
            // Try with the other action.
            // We use distinct intent for parent -> profile and profile -> parent,
            // to avoid the action chooser dialog
            // so as a dirty hack here, we just try the other if one is not found.
            intent.action = DummyActivity.START_FILE_SHUTTLE_2
            Utility.transferIntentToProfile(appContext, intent)
        }
        appContext.startActivity(intent)
    }

    // Clients that already hold this provider are cut off as soon as File Shuttle is turned off here.
    private fun requireEnabled() {
        if (SettingsManager.getInstance().crossProfileFileChooserEnabled) return
        shuttle.service = null
        throw FileNotFoundException("File Shuttle is off")
    }

    // The service for one call. The opt-in is checked again after the bind or ping wait, right before the call.
    private fun ensureServiceBound(): IFileShuttleService {
        requireEnabled()
        val current = shuttle.service
        val bound = if (current == null) {
            shuttle.bind()
        } else {
            try {
                current.ping()
                resetReleaseService()
                current
            } catch (e: RemoteException) {
                shuttle.bind(stale = current)
            } catch (e: SecurityException) {
                throw FileNotFoundException("File Shuttle is off in the other profile")
            }
        }
        val service = bound ?: throw FileNotFoundException("File Shuttle service unavailable")
        requireEnabled()
        return service
    }

    private fun resetReleaseService() {
        handler.removeCallbacks(releaseServiceTask)
        handler.postDelayed(releaseServiceTask, FileShuttleService.TIMEOUT / 2)
    }

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
        if (!SettingsManager.getInstance().crossProfileFileChooserEnabled) return result
        val row = result.newRow()
        row.add(DocumentsContract.Root.COLUMN_ROOT_ID, DUMMY_ROOT)
        row.add(DocumentsContract.Root.COLUMN_DOCUMENT_ID, DUMMY_ROOT)
        row.add(DocumentsContract.Root.COLUMN_ICON, R.mipmap.ic_launcher_dark)
        row.add(DocumentsContract.Root.COLUMN_TITLE, appContext.getString(
            if (Utility.isProfileOwner(appContext)) R.string.fragment_profile_main else R.string.fragment_profile_work))
        // SUPPORTS_IS_CHILD is required for OPEN_DOCUMENT_TREE
        row.add(DocumentsContract.Root.COLUMN_FLAGS,
            DocumentsContract.Root.FLAG_SUPPORTS_CREATE or DocumentsContract.Root.FLAG_LOCAL_ONLY
                    or DocumentsContract.Root.FLAG_SUPPORTS_IS_CHILD)
        return result
    }

    override fun queryDocument(documentId: String, projection: Array<String>?): Cursor? {
        val service = ensureServiceBound()
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val fileInfo = try {
            service.loadFileMeta(documentId)
        } catch (e: RemoteException) {
            return null
        } ?: throw FileNotFoundException("No such document")
        includeFile(result, fileInfo)
        return result
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<String>?, sortOrder: String?): Cursor? {
        val service = ensureServiceBound()
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        // Allow receiving notification on create / delete
        result.setNotificationUri(appContext.contentResolver,
            DocumentsContract.buildDocumentUri(AUTHORITY, parentDocumentId))
        try {
            var last: String? = null
            while (true) {
                val page = service.loadFiles(parentDocumentId, last) ?: return result
                for (file in page) {
                    includeFile(result, file as Map<*, *>)
                    last = file[DocumentsContract.Document.COLUMN_DISPLAY_NAME] as String
                }
                requireEnabled()
            }
        } catch (e: RemoteException) {
            return null
        }
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor? {
        val service = ensureServiceBound()
        return try {
            service.openFile(documentId, mode)
        } catch (e: RemoteException) {
            null
        }
    }

    override fun openDocumentThumbnail(documentId: String, sizeHint: Point?, signal: CancellationSignal?): AssetFileDescriptor? {
        val service = ensureServiceBound()
        return try {
            service.openThumbnail(documentId, sizeHint)
                ?.let { AssetFileDescriptor(it, 0, AssetFileDescriptor.UNKNOWN_LENGTH) }
        } catch (e: RemoteException) {
            null
        }
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String? {
        val service = ensureServiceBound()
        return try {
            val ret = service.createFile(parentDocumentId, mimeType, displayName)
            appContext.contentResolver.notifyChange(
                DocumentsContract.buildDocumentUri(AUTHORITY, parentDocumentId), null)
            ret
        } catch (e: RemoteException) {
            null
        }
    }

    override fun deleteDocument(documentId: String) {
        val service = ensureServiceBound()
        try {
            val parent = service.deleteFile(documentId) ?: throw FileNotFoundException("Could not delete document")
            appContext.contentResolver.notifyChange(DocumentsContract.buildDocumentUri(AUTHORITY, parent), null)
        } catch (e: RemoteException) {
            throw FileNotFoundException("File Shuttle service disconnected")
        }
    }

    override fun renameDocument(documentId: String, displayName: String): String? {
        val service = ensureServiceBound()
        val (renamed, parent) = try {
            service.renameFile(documentId, displayName)
        } catch (e: RemoteException) {
            null
        } ?: throw FileNotFoundException("Could not rename document")
        appContext.contentResolver.notifyChange(DocumentsContract.buildDocumentUri(AUTHORITY, parent), null)
        return renamed.takeIf { it != documentId }
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        return try {
            ensureServiceBound().isChildOf(parentDocumentId, documentId)
        } catch (e: RemoteException) {
            false
        } catch (e: FileNotFoundException) {
            false
        }
    }

    private fun includeFile(cursor: MatrixCursor, fileInfo: Map<*, *>) {
        val row = cursor.newRow()
        for (col in DEFAULT_DOCUMENT_PROJECTION) row.add(col, fileInfo[col])
    }

    companion object {
        // The dummy root path that will be replaced by the real path to external storage on the other side
        const val DUMMY_ROOT = "/shelter_storage_root/"
        private const val BIND_TIMEOUT_MS = 15_000L
        private const val AUTHORITY = BuildConfig.APPLICATION_ID + ".documents"
        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            DocumentsContract.Root.COLUMN_ROOT_ID,
            DocumentsContract.Root.COLUMN_DOCUMENT_ID, DocumentsContract.Root.COLUMN_ICON,
            DocumentsContract.Root.COLUMN_TITLE, DocumentsContract.Root.COLUMN_FLAGS,
        )
        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_FLAGS, DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
    }
}

// Hands over the other profile's File Shuttle service. Only [isPeer] callers are accepted;
// SharedServiceBind ignores repeated and late deliveries.
internal class FileShuttleCallback(
    private val isPeer: (callingUid: Int) -> Boolean,
    private val deliver: (IFileShuttleService?) -> Unit,
) : IFileShuttleServiceCallback.Stub() {
    override fun callback(service: IFileShuttleService?) {
        if (!isPeer(Binder.getCallingUid())) throw SecurityException("Caller is not the paired Silo")
        deliver(service)
    }
}

// Concurrent callers share one in-flight bind. The callback publishes the service before
// releasing every waiter, and a missing callback ends the wait instead of blocking a binder thread.
internal class SharedServiceBind<T : Any>(
    private val timeoutMs: Long,
    private val start: (deliver: (T?) -> Unit) -> Unit,
) {
    @Volatile
    var service: T? = null
    private var pending: CountDownLatch? = null

    // Returns the published service unless it is null or the caller's dead [stale] reference;
    // only then starts (or joins) a bind. Returns null if the bind failed or timed out.
    fun bind(stale: T? = null): T? {
        var owner = false
        val latch = synchronized(this) {
            service?.let { if (it !== stale) return it }
            pending ?: CountDownLatch(1).also {
                pending = it
                owner = true
            }
        }
        if (owner) {
            try {
                start { result -> complete(latch, result) }
            } catch (e: RuntimeException) {
                clear(latch)
                latch.countDown()
                throw e
            }
        }
        val released = try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!released) {
            clear(latch)
            return null
        }
        return service
    }

    // Only the first delivery for the bind still in flight counts; one after its timeout is ignored.
    private fun complete(latch: CountDownLatch, result: T?) {
        synchronized(this) {
            if (pending !== latch) return
            service = result
            pending = null
        }
        latch.countDown()
    }

    private fun clear(latch: CountDownLatch) {
        synchronized(this) {
            if (pending === latch) pending = null
        }
    }
}
