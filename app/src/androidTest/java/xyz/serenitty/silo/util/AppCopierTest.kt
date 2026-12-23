package xyz.serenitty.silo.util

import android.content.pm.PackageManager
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import com.android.apksig.ApkVerifier
import dalvik.system.DexClassLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppCopierTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val packages = context.packageManager

    @Test
    fun namesTellCopiesFromOtherApps() {
        assertEquals("org.example.chat", AppCopier.originalOf("org.example.chat.silo2"))
        assertNull(AppCopier.originalOf("org.example.chat"))
        assertNull(AppCopier.originalOf("org.example.silo2chat"))
        assertEquals("org.example.chat.silo2", AppCopier.nextName(packages, "org.example.chat"))
    }

    // Silo itself has providers, a declared permission, aliases, launcher entries and many components.
    @Test
    fun aCopyHasItsOwnNamesWhereAppsWouldCollideAndTheSameClasses() {
        val flags = PackageManager.GET_ACTIVITIES or PackageManager.GET_PROVIDERS or PackageManager.GET_PERMISSIONS or
            PackageManager.GET_SERVICES or PackageManager.MATCH_DISABLED_COMPONENTS
        val original = packages.getPackageInfo(context.packageName, flags)
        val name = context.packageName + ".silo2"
        var files = 0
        assertTrue(AppCopier.copy(context, context.packageName, name) { file ->
            files++
            val result = ApkVerifier.Builder(file).setMinCheckedPlatformVersion(24).build().verify()
            assertTrue(result.errors.toString(), result.isVerified)
            val copy = packages.getPackageArchiveInfo(file.path, flags)!!
            assertEquals(name, copy.packageName)
            assertEquals(original.activities!!.map { it.name }, copy.activities!!.map { it.name })
            assertEquals(original.services!!.map { it.name }, copy.services!!.map { it.name })
            // Silo's code holds these two as constants, so their providers also answer to a name of the same length.
            for ((old, new) in original.providers!!.zip(copy.providers!!)) {
                val authorities = new.authority.split(';')
                assertEquals(old.authority.replace(context.packageName, name), authorities[0])
                if (old.authority.endsWith(".files") || old.authority.endsWith(".documents")) {
                    assertEquals(old.authority.length, authorities[1].length)
                    assertNotEquals(old.authority, authorities[1])
                }
            }
            // Android checks the changed code before it loads a class from it.
            assertTrue(file.setReadOnly())
            val loaded = DexClassLoader(file.path, context.codeCacheDir.path, null, ClassLoader.getSystemClassLoader().parent)
                .loadClass("xyz.serenitty.silo.util.CrossProfileDocumentsProvider")
            assertNotSame(CrossProfileDocumentsProvider::class.java, loaded)
            assertEquals(original.permissions.orEmpty().map { it.name.replace(context.packageName, name) },
                copy.permissions.orEmpty().map { it.name })
            assertEquals(original.requestedPermissions!!.map { it.replace(context.packageName, name) }.toSet(),
                copy.requestedPermissions!!.toSet())
            val app = copy.applicationInfo!!.apply { sourceDir = file.path; publicSourceDir = file.path }
            assertEquals("Silo 2", packages.getApplicationLabel(app).toString())
            // Resources still resolve, and by the new package name.
            val resources = packages.getResourcesForApplication(app)
            assertTrue(resources.getIdentifier("app_name", "string", name) != 0)
            true
        })
        assertEquals(1, files)
        assertEquals(emptyList<String>(), context.cacheDir.list()!!.filter { it.startsWith("copy-") })
    }
}
