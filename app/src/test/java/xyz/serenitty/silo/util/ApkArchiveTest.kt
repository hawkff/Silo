package xyz.serenitty.silo.util

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ApkArchiveTest {
    private fun zip(vararg names: String) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            for (name in names) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(1)
            }
        }
    }.toByteArray()

    @Test
    fun splitApksAreToldApartFromAnApkAndFromOtherFiles() {
        for ((bytes, expected) in listOf(
            zip("icon.png", "base.apk", "split_config.en.apk") to true,
            zip("manifest.json", "Android/obb/main.obb", "org.example.APK") to true,
            // An APK, also one that carries another APK.
            zip("AndroidManifest.xml", "classes.dex", "assets/plugin.apk") to false,
            zip("assets/plugin.apk", "AndroidManifest.xml") to false,
            zip("plugin.apk", "AndroidManifest.xml") to false,
            // In doubt, Android's installer decides.
            zip("notes.txt") to false,
            // Sets for other devices, and files that are no archive at all.
            zip("toc.pb", "splits/base-master.apk") to null,
            byteArrayOf(1, 2, 3) to null,
            byteArrayOf() to null,
        )) assertEquals(expected, isApkArchive(bytes.inputStream()))
    }
}
