package com.dialbird.app

import com.dialbird.app.ui.AndroidPlatformUiBridge
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Review follow-up (D-03): Android sync reads local playlists only through SAF `content://` grants, so the source
 * editor's read-permission hooks must not accept typed `file:` URIs or filesystem paths (they used to return true).
 */
class V343AndroidLocalDocumentReferenceTest {
    @Test
    fun onlySafContentUrisCanCarryAReadGrant() {
        assertTrue(AndroidPlatformUiBridge.isGrantableDocumentReference("content://com.android.providers.downloads.documents/document/1"))
        assertTrue(AndroidPlatformUiBridge.isGrantableDocumentReference("  CONTENT://media/external/file/7  "))
        for (typed in listOf(
            "file:///sdcard/Download/list.m3u",
            "FILE:/data/data/com.dialbird.app/shared_prefs/x.xml",
            "file://192.168.1.50/share/list.m3u",
            "file:///%5C%5C192.168.1.50%5Cshare%5Clist.m3u",
            "/sdcard/Download/list.m3u",
            "C:\\lists\\list.m3u",
            "https://example.invalid/list.m3u",
            "",
            "   ",
        )) {
            assertFalse(typed, AndroidPlatformUiBridge.isGrantableDocumentReference(typed))
        }
    }
}
