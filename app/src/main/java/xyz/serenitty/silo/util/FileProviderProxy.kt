package xyz.serenitty.silo.util

import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import xyz.serenitty.silo.BuildConfig
import java.io.FileNotFoundException
import java.util.UUID

// A FileProvider that forwards content Uris to a Uri from another profile through UriForwardProxy.
// Each request gets its own unguessable Uri, which reads its file once and stops working when released or expired.
class FileProviderProxy : FileProvider() {
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (uri.path?.startsWith(FORWARD_PATH_PREFIX) != true) return super.openFile(uri, mode)
        return forwardProxy(uri)?.take() ?: throw FileNotFoundException("Forwarded file is no longer available")
    }

    // A forwarded stream has no file size, so report the source's declared size for the copy check.
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?,
                       sortOrder: String?): Cursor {
        if (uri.path?.startsWith(FORWARD_PATH_PREFIX) != true) {
            return super.query(uri, projection, selection, selectionArgs, sortOrder)
        }
        val result = MatrixCursor(arrayOf(OpenableColumns.SIZE))
        forwardProxy(uri)?.size?.takeIf { it >= 0 }?.let { result.addRow(arrayOf<Any>(it)) }
        return result
    }

    companion object {
        private const val AUTHORITY_NAME = BuildConfig.APPLICATION_ID + ".files"
        private const val FORWARD_PATH_PREFIX = "/forward/" // All content Uris pointing to this path indicates forwarded Fd.
        // Android 9 and earlier stream the APK while the user reviews the install.
        private const val FORWARD_TTL_MILLIS = 10 * 60_000L

        private class Forward(val proxy: UriForwardProxy, val expiresAt: Long)

        private val forwards = HashMap<String, Forward>()
        private val expiry = Handler(Looper.getMainLooper())

        // Returns a new Uri that reads [proxy] until it is released or expires.
        // An expired forward is removed and its grants revoked by a timer.
        @JvmStatic
        fun registerForward(context: Context, proxy: UriForwardProxy, suffix: String,
                            ttlMillis: Long = FORWARD_TTL_MILLIS): Uri {
            val token = UUID.randomUUID().toString()
            val uri = Uri.parse("content://$AUTHORITY_NAME$FORWARD_PATH_PREFIX$token.$suffix")
            synchronized(forwards) { forwards[token] = Forward(proxy, SystemClock.elapsedRealtime() + ttlMillis) }
            val appContext = context.applicationContext
            // The handler's clock stops in deep sleep; forwardProxy checks the expiry on every open anyway.
            expiry.postDelayed({ releaseForward(appContext, uri) }, ttlMillis)
            return uri
        }

        internal fun forwardProxy(uri: Uri, now: Long = SystemClock.elapsedRealtime()): UriForwardProxy? =
            synchronized(forwards) {
                val token = token(uri) ?: return null
                val forward = forwards[token] ?: return null
                if (forward.expiresAt > now) return forward.proxy
                forwards.remove(token)
                forward.proxy.close()
                null
            }

        // Stops forwarding [uri] and revokes any read grant made for it.
        @JvmStatic
        fun releaseForward(context: Context, uri: Uri) {
            token(uri)?.let { synchronized(forwards) { forwards.remove(it) } }?.proxy?.close()
            context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        private fun token(uri: Uri): String? = uri.lastPathSegment?.substringBefore('.')
    }
}
