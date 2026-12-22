package xyz.serenitty.silo.util

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.provider.OpenableColumns
import java.io.Closeable
import java.io.FileNotFoundException

/**
 * An APK opened read-only in the profile that picked it, sent whole to the other profile, which reads it once.
 * The other profile never calls back for it, so it works while the picking process is frozen in the background.
 * [size] is the source's declared size, or -1 if unknown, so the other profile can detect a short copy.
 */
class UriForwardProxy internal constructor(fd: ParcelFileDescriptor, val size: Long) : Parcelable, Closeable {
    private var fd: ParcelFileDescriptor? = fd

    /** Opens [uri] now; call off the main thread, since a provider may be slow. */
    constructor(context: Context, uri: Uri) : this(
        context.contentResolver.openFileDescriptor(uri, "r") ?: throw FileNotFoundException("The selected APK has no file descriptor"),
        declaredSize(context.contentResolver, uri))

    /** The descriptor, once; the caller owns it then. */
    @Synchronized
    fun take(): ParcelFileDescriptor? = fd.also { fd = null }

    /** Closes the descriptor unless it was taken or sent. */
    override fun close() {
        take()?.close()
    }

    @Synchronized
    override fun writeToParcel(dest: Parcel, flags: Int) {
        // Sending hands the descriptor over, as returning one does: this copy closes without telling a reliable
        // pipe's writer that the reader is done, and the receiver keeps the pipe's error channel. If writing
        // fails, the descriptor stays here for close().
        checkNotNull(fd) { "Already taken" }.writeToParcel(dest, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
        fd = null
        dest.writeLong(size)
    }

    override fun describeContents(): Int = Parcelable.CONTENTS_FILE_DESCRIPTOR

    companion object {
        @JvmField
        val CREATOR = object : Parcelable.Creator<UriForwardProxy> {
            override fun newArray(size: Int): Array<UriForwardProxy?> = arrayOfNulls(size)

            override fun createFromParcel(source: Parcel): UriForwardProxy =
                UriForwardProxy(ParcelFileDescriptor.CREATOR.createFromParcel(source), source.readLong())
        }
    }
}

/** The size [uri]'s provider declares, or -1 if unknown. */
internal fun declaredSize(resolver: ContentResolver, uri: Uri): Long = try {
    resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
        if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else -1
    } ?: -1
} catch (e: RuntimeException) {
    -1
}
