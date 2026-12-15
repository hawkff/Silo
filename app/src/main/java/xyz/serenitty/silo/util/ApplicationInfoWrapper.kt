package xyz.serenitty.silo.util

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Parcel
import android.os.Parcelable

// The entire Work list shares one Binder transaction. Keep ApplicationInfo in the source profile.
class ApplicationInfoWrapper private constructor(
    val packageName: String,
    private val appFlags: Int,
    val label: String?,
    val isHidden: Boolean,
    val sourceDir: String?,
    val splitApks: Array<String>?,
) : Parcelable {
    constructor(info: ApplicationInfo, pm: PackageManager? = null, isHidden: Boolean = false) : this(
        info.packageName, info.flags, pm?.getApplicationLabel(info)?.toString(), isHidden,
        // Silo enables system apps by package name. Only regular apps need APK paths for cloning.
        if (info.flags and ApplicationInfo.FLAG_SYSTEM == 0) info.sourceDir else null,
        if (info.flags and ApplicationInfo.FLAG_SYSTEM == 0) info.splitSourceDirs else null,
    )

    val isInstalled: Boolean get() = appFlags and ApplicationInfo.FLAG_INSTALLED != 0
    val isSystem: Boolean get() = appFlags and ApplicationInfo.FLAG_SYSTEM != 0

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeString(packageName)
        dest.writeInt(appFlags)
        dest.writeString(label)
        dest.writeByte((if (isHidden) 1 else 0).toByte())
        dest.writeString(sourceDir)
        dest.writeStringArray(splitApks)
    }

    override fun describeContents(): Int = 0

    companion object {
        @JvmField
        val CREATOR = object : Parcelable.Creator<ApplicationInfoWrapper> {
            override fun newArray(size: Int): Array<ApplicationInfoWrapper?> = arrayOfNulls(size)

            override fun createFromParcel(source: Parcel) = ApplicationInfoWrapper(
                requireNotNull(source.readString()), source.readInt(), source.readString(), source.readByte().toInt() != 0,
                source.readString(), source.createStringArray(),
            )
        }
    }
}
