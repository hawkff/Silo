@file:Suppress("DEPRECATION")

package xyz.serenitty.silo.util

import android.content.Intent
import android.provider.MediaStore
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CrossProfilePickingFiltersTest {
    @Test
    fun documentsAndGetContentMatchTypedSelectionOnly() {
        for (action in arrayOf(Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT)) {
            val request = Intent(action).addCategory(Intent.CATEGORY_DEFAULT).setType("*/*")
            assertTrue(matches(request, false))
            request.addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf")
            assertTrue(matches(request, false))
            assertFalse(matches(Intent(request).setType(null), false))
            assertFalse(matches(Intent(request).addCategory(Intent.CATEGORY_BROWSABLE), false))
        }
        assertFalse(matches(Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/pdf"), true))
        assertFalse(matches(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), true))
        assertFalse(matches(Intent(Intent.ACTION_EDIT).setType("image/png"), true))
    }

    @Test
    fun frameworkPhotoPickerMatchesUntypedAndVisualMediaWhenAvailable() {
        val request = Intent(MediaStore.ACTION_PICK_IMAGES).addCategory(Intent.CATEGORY_DEFAULT)
        assertFalse(matches(request, false))
        assertFalse(matches(Intent(request).setType("image/png"), false))
        assertTrue(matches(request, true))
        for (type in arrayOf("image/*", "video/*", "image/png", "video/mp4")) {
            assertTrue(matches(Intent(request).setType(type), true))
        }
        assertFalse(matches(Intent(request).setType("application/pdf"), true))
    }

    private fun matches(intent: Intent, photoPickerAvailable: Boolean): Boolean =
        Utility.crossProfilePickingFilters(photoPickerAvailable).any { filter ->
            filter.match(intent.action, intent.type, intent.scheme, intent.data,
                intent.categories, "CrossProfilePickingFiltersTest") >= 0
        }
}
