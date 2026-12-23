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
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * An APK opened read-only in the profile that picked it, sent whole to the other profile, which reads it once.
 * The other profile never calls back for it, so it works while the picking process is frozen in the background.
 * [size] is the source's declared size, or -1 if unknown, so the other profile can detect a short copy.
 * [archive] marks a .apks, .xapk or .apkm file, which holds an app's split APKs instead of being one.
 */
class UriForwardProxy internal constructor(
    fd: ParcelFileDescriptor, val size: Long, val archive: Boolean = false,
) : Parcelable, Closeable {
    private var fd: ParcelFileDescriptor? = fd

    /** Opens [uri] now; call off the main thread, since a provider may be slow. */
    constructor(context: Context, uri: Uri, archive: Boolean = false) : this(
        context.contentResolver.openFileDescriptor(uri, "r") ?: throw FileNotFoundException("The selected APK has no file descriptor"),
        context, uri, archive)

    // A provider may leave the size out although it opens a regular file, which has one.
    private constructor(fd: ParcelFileDescriptor, context: Context, uri: Uri, archive: Boolean) : this(
        fd, declaredSize(context.contentResolver, uri).takeIf { it >= 0 } ?: fd.statSize, archive)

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
        dest.writeInt(if (archive) 1 else 0)
    }

    override fun describeContents(): Int = Parcelable.CONTENTS_FILE_DESCRIPTOR

    companion object {
        @JvmField
        val CREATOR = object : Parcelable.Creator<UriForwardProxy> {
            override fun newArray(size: Int): Array<UriForwardProxy?> = arrayOfNulls(size)

            override fun createFromParcel(source: Parcel): UriForwardProxy =
                UriForwardProxy(ParcelFileDescriptor.CREATOR.createFromParcel(source), source.readLong(), source.readInt() != 0)
        }
    }
}

/** Whether an archive entry is one of the app's APKs. bundletool's nested sets for other devices don't count. */
internal fun isArchivedApk(name: String) = '/' !in name && name.endsWith(".apk", ignoreCase = true)

/**
 * Whether [input] is an archive of split APKs rather than an APK, which is a ZIP file too but has a manifest at its
 * top level. Null if it is neither. When in doubt it counts as an APK, and Android's installer decides.
 */
internal fun isApkArchive(input: InputStream): Boolean? {
    val buffered = input.buffered()
    buffered.mark(2)
    if (buffered.read() != 'P'.code || buffered.read() != 'K'.code) return null
    buffered.reset()
    // Read to the end: an APK can carry other APKs ahead of its manifest.
    var split = false
    var nested = false
    try {
        val zip = ZipInputStream(buffered)
        for (entry in generateSequence { zip.nextEntry }) {
            if (entry.name == "AndroidManifest.xml") return false
            if (isArchivedApk(entry.name)) split = true else if (entry.name.endsWith(".apk")) nested = true
        }
    } catch (e: IOException) {
        return false
    }
    return if (split) true else if (nested) null else false
}

/** The size [uri]'s provider declares, or -1 if unknown. */
internal fun declaredSize(resolver: ContentResolver, uri: Uri): Long = try {
    resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
        if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else -1
    } ?: -1
} catch (e: RuntimeException) {
    -1
}
