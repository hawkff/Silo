package xyz.serenitty.silo.util

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Parcel
import android.os.Parcelable

class ApplicationInfoWrapper(val info: ApplicationInfo) : Parcelable {
    var label: String? = null
        private set

    // Only set from ShelterService
    var isHidden = false
        internal set

    fun loadLabel(pm: PackageManager): ApplicationInfoWrapper {
        label = pm.getApplicationLabel(info).toString()
        return this
    }

    val packageName: String
        get() = info.packageName

    val sourceDir: String?
        get() = info.sourceDir

    val splitApks: Array<String>?
        get() = info.splitSourceDirs

    val isSystem: Boolean
        get() = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeParcelable(info, flags)
        dest.writeString(label)
        dest.writeByte((if (isHidden) 1 else 0).toByte())
    }

    override fun describeContents(): Int = 0

    companion object {
        @JvmField
        val CREATOR = object : Parcelable.Creator<ApplicationInfoWrapper> {
            override fun newArray(size: Int): Array<ApplicationInfoWrapper?> = arrayOfNulls(size)

            override fun createFromParcel(source: Parcel): ApplicationInfoWrapper {
                @Suppress("DEPRECATION")
                val info = source.readParcelable<ApplicationInfo>(ApplicationInfo::class.java.classLoader)
                return ApplicationInfoWrapper(requireNotNull(info)).apply {
                    label = source.readString()
                    isHidden = source.readByte().toInt() != 0
                }
            }
        }
    }
}
