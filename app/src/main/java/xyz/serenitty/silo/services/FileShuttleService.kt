package xyz.serenitty.silo.services

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Point
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Environment
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap
import xyz.serenitty.silo.R
import xyz.serenitty.silo.ShelterApplication
import xyz.serenitty.silo.util.SettingsManager
import xyz.serenitty.silo.util.Utility
import java.io.File
import java.io.IOException
import java.io.Serializable
import kotlin.concurrent.thread

// A service to forward file information across the profile boundary
class FileShuttleService : Service() {
    // Periodic task to stop the service when idle.
    // This service does not need to persist.
    private val suicideTask = Runnable { suicide() }
    private val handler = Handler(Looper.getMainLooper())
    // Guards arming the task against teardown: a client can keep this Binder after a newer instance starts.
    private val suicideLock = Any()
    private var destroyed = false
    private val stub = object : IFileShuttleService.Stub() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (!Utility.isSiloCaller(this@FileShuttleService, Binder.getCallingUid())) {
                throw SecurityException("Caller is not Silo")
            }
            // The other profile can keep this Binder after File Shuttle is turned off here.
            if (!SettingsManager.getInstance().crossProfileFileChooserEnabled) {
                throw SecurityException("File Shuttle is off")
            }
            return super.onTransact(code, data, reply, flags)
        }

        override fun ping() {
            resetSuicideTask()
        }

        override fun loadFiles(path: String?, after: String?): List<Map<String, Serializable>>? {
            resetSuicideTask()
            val storage = storagePath()
            // After a name, not a position, so files that come and go between pages don't shift the others.
            return storage.resolve(path).listFiles().orEmpty().sortedBy { it.name }.asSequence()
                .filter { after == null || it.name > after }
                .mapNotNull { child ->
                    val file = try {
                        storage.resolve(child.path)
                    } catch (e: SecurityException) {
                        return@mapNotNull null
                    }
                    fileMeta(file, storage)
                }.take(PAGE_FILES).toList().ifEmpty { null }
        }

        // Null for a missing file, so the provider does not report stale metadata.
        override fun loadFileMeta(path: String?): Map<String, Serializable>? {
            resetSuicideTask()
            val storage = storagePath()
            return storage.resolve(path).takeIf { it.exists() }?.let { fileMeta(it, storage) }
        }

        override fun openFile(path: String?, mode: String): ParcelFileDescriptor? {
            resetSuicideTask()
            val f = storagePath().resolveExistingFile(path) ?: return null
            val numericMode = ParcelFileDescriptor.parseMode(mode)
            return try {
                if ((numericMode and ParcelFileDescriptor.MODE_WRITE_ONLY) != 0) {
                    // When the file is opened in writable mode, and the file is of a media
                    // type, we need to notify the media scanner of the update.
                    // Even though this is done as part of file creation as well, that scan
                    // might have failed because it happened before the writer was able to
                    // finish writing.
                    ParcelFileDescriptor.open(f, numericMode, handler) {
                        notifyMediaScannerIfNecessary(f, mimeTypeOf(f.absolutePath))
                    }
                } else {
                    ParcelFileDescriptor.open(f, numericMode)
                }
            } catch (e: IOException) {
                null
            }
        }

        override fun openThumbnail(path: String?, sizeHint: Point?): ParcelFileDescriptor? {
            resetSuicideTask()
            val fullPath = storagePath().resolveExistingFile(path)?.absolutePath ?: return null
            val mime = mimeTypeOf(fullPath) ?: return null
            return when {
                mime.startsWith("image/") -> {
                    if (sizeHint == null || sizeHint.x <= 0 || sizeHint.y <= 0) return null
                    bitmapToFd(Utility.decodeSampledBitmap(fullPath, minOf(sizeHint.x, 512), minOf(sizeHint.y, 512)))
                }
                mime.startsWith("video/") -> loadVideoThumbnail(fullPath)
                else -> null
            }
        }

        override fun createFile(path: String?, mimeType: String?, displayName: String?): String? {
            resetSuicideTask()
            val storage = storagePath()
            val parent = storage.resolve(path)
            FileShuttlePath.requireDisplayName(displayName)
            var name = displayName!!
            val isDirectory = DocumentsContract.Document.MIME_TYPE_DIR == mimeType

            // Append extension for files if a MIME type is specified
            if (mimeType != null && !isDirectory && mimeType != "application/octet-stream") {
                val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
                // One type can have several extensions, such as jpg and jpeg.
                if (extension != null && mimeTypeOf(name) != mimeType) name += ".$extension"
            }

            val f = try {
                (0..MAX_NAME_NUMBER).firstNotNullOfOrNull { number ->
                    storage.resolve(File(parent, FileShuttlePath.numbered(name, number, isDirectory)).path)
                        .takeIf { if (isDirectory) it.mkdir() else it.createNewFile() }
                }
            } catch (e: IOException) {
                null
            } ?: return null

            notifyMediaScannerIfNecessary(f, mimeType)
            return f.absolutePath
        }

        override fun deleteFile(path: String?): String? {
            resetSuicideTask()
            val storage = storagePath()
            val f = storage.resolveBelowRoot(path)
            return if (f.delete()) storage.documentId(f.parentFile!!) else null
        }

        override fun renameFile(path: String?, displayName: String?): Array<String>? {
            resetSuicideTask()
            val storage = storagePath()
            val f = storage.resolveBelowRoot(path)
            FileShuttlePath.requireDisplayName(displayName)
            val target = storage.resolve(File(f.parentFile, displayName!!).path)
            // A name that differs only in case is the same file on Android's storage.
            val sameFile = target.path.equals(f.path, ignoreCase = true)
            val free = try {
                // renameTo replaces a file, so an empty one reserves the name against other apps. It never replaces a
                // folder that has anything in it.
                sameFile || if (f.isDirectory) !target.exists() else target.createNewFile()
            } catch (e: IOException) {
                false
            }
            if (!free) return null
            if (!f.renameTo(target)) {
                if (!sameFile && !f.isDirectory) target.delete()
                return null
            }
            for (file in listOf(f, target)) notifyMediaScannerIfNecessary(file, mimeTypeOf(file.path))
            return arrayOf(storage.documentId(target), storage.documentId(target.parentFile!!))
        }

        override fun isChildOf(parentPath: String?, childPath: String?): Boolean = try {
            val storage = storagePath()
            val parentFile = storage.resolve(parentPath)
            val childFile = storage.resolve(childPath)
            parentFile.isDirectory && childFile.exists() && FileShuttlePath.isDescendant(parentFile, childFile)
        } catch (e: SecurityException) {
            false
        }
    }

    override fun onBind(intent: Intent): IBinder {
        resetSuicideTask()
        return stub
    }

    override fun onDestroy() {
        super.onDestroy()
        // The main looper outlives this instance; a late task would unbind a newer connection.
        synchronized(suicideLock) {
            destroyed = true
            handler.removeCallbacks(suicideTask)
        }
        Log.d("FileShuttleService", "being destroyed")
    }

    private fun storagePath() = FileShuttlePath(Environment.getExternalStorageDirectory())

    private fun mimeTypeOf(path: String): String? =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(File(path).extension.lowercase())

    private fun fileMeta(file: File, storage: FileShuttlePath): Map<String, Serializable> {
        val isRoot = file == storage.root
        val map = HashMap<String, Serializable>()
        map[DocumentsContract.Document.COLUMN_DOCUMENT_ID] = storage.documentId(file)
        map[DocumentsContract.Document.COLUMN_DISPLAY_NAME] = if (isRoot) getString(R.string.app_name) else file.name
        map[DocumentsContract.Document.COLUMN_SIZE] = file.length()
        map[DocumentsContract.Document.COLUMN_LAST_MODIFIED] = file.lastModified()

        var flags = if (isRoot) 0 else DocumentsContract.Document.FLAG_SUPPORTS_DELETE or DocumentsContract.Document.FLAG_SUPPORTS_RENAME
        if (file.isDirectory) {
            map[DocumentsContract.Document.COLUMN_MIME_TYPE] = DocumentsContract.Document.MIME_TYPE_DIR
            flags = flags or DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE
        } else {
            val mime = mimeTypeOf(file.absolutePath)
            if (mime != null && (mime.startsWith("image/") || mime.startsWith("video/"))) {
                flags = flags or DocumentsContract.Document.FLAG_SUPPORTS_THUMBNAIL
            }
            if (file.isFile && file.canWrite()) flags = flags or DocumentsContract.Document.FLAG_SUPPORTS_WRITE
            map[DocumentsContract.Document.COLUMN_MIME_TYPE] = mime ?: "application/unknown"
        }
        map[DocumentsContract.Document.COLUMN_FLAGS] = flags
        return map
    }

    private fun resetSuicideTask() {
        synchronized(suicideLock) {
            if (destroyed) return
            handler.removeCallbacks(suicideTask)
            handler.postDelayed(suicideTask, TIMEOUT)
        }
    }

    private fun suicide() {
        handler.removeCallbacks(suicideTask)
        (application as ShelterApplication).unbindFileShuttleService()
        stopSelf()
    }

    private fun loadVideoThumbnail(fullPath: String): ParcelFileDescriptor? {
        // The MediaStore interface for video thumbnails does not work at all here:
        // it cannot even retrieve video IDs from the database.
        @Suppress("DEPRECATION")
        return bitmapToFd(ThumbnailUtils.createVideoThumbnail(fullPath, MediaStore.Video.Thumbnails.MINI_KIND))
    }

    private fun bitmapToFd(bmp: Bitmap?): ParcelFileDescriptor? {
        if (bmp == null) return null
        // Use a pipe as a virtual in-memory ParcelFileDescriptor
        val pair = try {
            ParcelFileDescriptor.createPipe()
        } catch (e: IOException) {
            return null
        }

        // Send the bitmap into the pipe in another thread, so that we can return the
        // reading fd to the Documents UI before we finish sending the Bitmap.
        thread {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(pair[1]).use { os ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, os)
                    os.flush()
                }
            } catch (e: IOException) {
                // The reader went away.
            }
            bmp.recycle()
        }
        return pair[0]
    }

    private fun notifyMediaScannerIfNecessary(f: File, mimeType: String?) {
        // Notify the media scanner to scan the file as needed
        // This has to be done AFTER file creation
        if (mimeType != null && (mimeType.startsWith("image/") || mimeType.startsWith("video/"))) {
            @Suppress("DEPRECATION")
            sendBroadcast(Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE).setData(Uri.fromFile(f)))
        }
    }

    companion object {
        const val TIMEOUT = 10000L
        const val PAGE_FILES = 200
        private const val MAX_NAME_NUMBER = 99
    }
}
