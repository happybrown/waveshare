package com.waveshare.app

import android.app.PendingIntent
import android.content.Intent
import com.waveshare.app.update.PackageReplacedLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PackageReplacedReceiverTest {

    // ---- Which broadcasts open the notice ----

    @Test
    fun handlesOnlyMyPackageReplaced() {
        assertTrue(PackageReplacedLogic.handles(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertFalse("other system broadcasts are ignored", PackageReplacedLogic.handles(Intent.ACTION_BOOT_COMPLETED))
        assertFalse("our own install-status broadcast is not this one", PackageReplacedLogic.handles("com.waveshare.app.update.action.INSTALL_STATUS"))
        assertFalse("a null action is ignored", PackageReplacedLogic.handles(null))
        assertFalse("an empty action is ignored", PackageReplacedLogic.handles(""))
    }

    // ---- POST_NOTIFICATIONS gate (API 22~35) ----

    @Test
    fun mayPostAlwaysBeforeApi33AndOnlyWithGrantFromApi33() {
        for (sdk in 22..32) {
            assertTrue("API $sdk has no notification permission", PackageReplacedLogic.mayPost(sdk, false))
            assertTrue("API $sdk posts when granted", PackageReplacedLogic.mayPost(sdk, true))
        }
        for (sdk in 33..35) {
            assertFalse("API $sdk skips silently without the grant", PackageReplacedLogic.mayPost(sdk, false))
            assertTrue("API $sdk posts with the grant", PackageReplacedLogic.mayPost(sdk, true))
        }
    }

    // ---- Tap PendingIntent flags ----

    @Test
    fun pendingIntentFlagsAreImmutableFromApi23() {
        for (sdk in 22..22) {
            assertEquals(
                "API $sdk has no mutability flag: only FLAG_UPDATE_CURRENT",
                PendingIntent.FLAG_UPDATE_CURRENT,
                PackageReplacedLogic.pendingIntentFlags(sdk)
            )
        }
        for (sdk in 23..35) {
            val flags = PackageReplacedLogic.pendingIntentFlags(sdk)
            assertTrue("API $sdk needs FLAG_IMMUTABLE", flags and PendingIntent.FLAG_IMMUTABLE != 0)
            assertTrue("API $sdk keeps FLAG_UPDATE_CURRENT", flags and PendingIntent.FLAG_UPDATE_CURRENT != 0)
            assertEquals("API $sdk is never mutable", 0, flags and PendingIntent.FLAG_MUTABLE)
        }
    }

    @Test
    fun contentIntentOpensFreshTaskOnTop() {
        val flags = PackageReplacedLogic.CONTENT_INTENT_FLAGS
        assertTrue(flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
    }

    // ---- Notice wording ----

    @Test
    fun bodyNamesTheInstalledVersionOrFallsBackToGeneric() {
        assertEquals(R.string.update_replaced_body, PackageReplacedLogic.bodyRes("0.20.1"))
        assertEquals(R.string.update_replaced_body_generic, PackageReplacedLogic.bodyRes(null))
        assertEquals(R.string.update_replaced_body_generic, PackageReplacedLogic.bodyRes(""))
        assertEquals(R.string.update_replaced_body_generic, PackageReplacedLogic.bodyRes("   "))
    }

    // ---- Identity kept apart from the transfer notifications ----

    @Test
    fun noticeUsesItsOwnChannelAndId() {
        assertEquals("waveshare_update", PackageReplacedLogic.CHANNEL_ID)
        assertEquals(1003, PackageReplacedLogic.NOTIFICATION_ID)
    }
}
