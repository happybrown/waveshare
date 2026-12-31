package com.waveshare.app

import android.app.PendingIntent
import android.content.pm.PackageInstaller
import com.waveshare.app.update.UpdateInstaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateInstallerTest {

    // ---- One install session at a time ----

    @Test
    fun installGateAdmitsOneAtATime() {
        val gate = UpdateInstaller.InstallGate()
        assertTrue(gate.tryAcquire())
        assertFalse("second concurrent install is refused", gate.tryAcquire())
        gate.release()
        assertTrue("after release the next install may proceed", gate.tryAcquire())
        gate.release()
    }

    // ---- PendingIntent flags for the installer's answer (API 22~35) ----

    @Test
    fun callbackFlagsRequestMutableOnlyFromApi31() {
        // Android 12 (API 31) rejects a PendingIntent without an explicit mutability flag, and
        // the package installer fills its status into this one's extras: it must be mutable.
        for (sdk in 31..35) {
            val flags = UpdateInstaller.callbackFlags(sdk)
            assertTrue("API $sdk needs FLAG_MUTABLE", flags and PendingIntent.FLAG_MUTABLE != 0)
            assertTrue("API $sdk keeps FLAG_UPDATE_CURRENT", flags and PendingIntent.FLAG_UPDATE_CURRENT != 0)
            assertEquals("API $sdk is never immutable", 0, flags and PendingIntent.FLAG_IMMUTABLE)
        }
        // Below API 31 FLAG_MUTABLE does not exist: only FLAG_UPDATE_CURRENT is passed.
        for (sdk in 22..30) {
            assertEquals(PendingIntent.FLAG_UPDATE_CURRENT, UpdateInstaller.callbackFlags(sdk))
        }
    }

    // ---- PackageInstaller answer status ----

    @Test
    fun outcomeSortsInstallerAnswers() {
        assertEquals(
            UpdateInstaller.Outcome.CONFIRM,
            UpdateInstaller.outcomeOf(PackageInstaller.STATUS_PENDING_USER_ACTION)
        )
        assertEquals(UpdateInstaller.Outcome.SUCCESS, UpdateInstaller.outcomeOf(PackageInstaller.STATUS_SUCCESS))
        assertEquals(
            UpdateInstaller.Outcome.CANCELLED,
            UpdateInstaller.outcomeOf(PackageInstaller.STATUS_FAILURE_ABORTED)
        )
        val failures = listOf(
            PackageInstaller.STATUS_FAILURE,
            PackageInstaller.STATUS_FAILURE_BLOCKED,
            PackageInstaller.STATUS_FAILURE_INVALID,
            PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_STORAGE,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
        )
        for (status in failures) {
            assertEquals("status $status", UpdateInstaller.Outcome.FAILED, UpdateInstaller.outcomeOf(status))
        }
        assertEquals("an unknown code fails closed", UpdateInstaller.Outcome.FAILED, UpdateInstaller.outcomeOf(99))
        assertEquals(
            "an unknown code fails closed",
            UpdateInstaller.Outcome.FAILED,
            UpdateInstaller.outcomeOf(Int.MIN_VALUE)
        )
    }

    @Test
    fun messageForTellsEachAnswerApart() {
        assertEquals(R.string.update_install_success, UpdateInstaller.messageFor(PackageInstaller.STATUS_SUCCESS))
        assertEquals(
            R.string.update_install_cancelled,
            UpdateInstaller.messageFor(PackageInstaller.STATUS_FAILURE_ABORTED)
        )
        assertEquals(
            R.string.update_install_blocked,
            UpdateInstaller.messageFor(PackageInstaller.STATUS_FAILURE_BLOCKED)
        )
        assertEquals(
            R.string.update_install_conflict,
            UpdateInstaller.messageFor(PackageInstaller.STATUS_FAILURE_CONFLICT)
        )
        assertEquals(
            R.string.update_install_storage,
            UpdateInstaller.messageFor(PackageInstaller.STATUS_FAILURE_STORAGE)
        )
        assertEquals(
            R.string.update_install_incompatible,
            UpdateInstaller.messageFor(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE)
        )
        assertEquals(
            R.string.update_install_invalid,
            UpdateInstaller.messageFor(PackageInstaller.STATUS_FAILURE_INVALID)
        )
        assertEquals(R.string.update_install_failed, UpdateInstaller.messageFor(PackageInstaller.STATUS_FAILURE))
        assertEquals(
            "an unknown code gets the generic failure line",
            R.string.update_install_failed,
            UpdateInstaller.messageFor(99)
        )
    }

    @Test
    fun everyAnswerHasItsOwnMessage() {
        val codes = listOf(
            PackageInstaller.STATUS_SUCCESS,
            PackageInstaller.STATUS_FAILURE,
            PackageInstaller.STATUS_FAILURE_ABORTED,
            PackageInstaller.STATUS_FAILURE_BLOCKED,
            PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_STORAGE,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
            PackageInstaller.STATUS_FAILURE_INVALID,
        )
        val messages = codes.map { UpdateInstaller.messageFor(it) }
        assertEquals("each installer answer has its own line", messages.size, messages.toSet().size)
    }
}
