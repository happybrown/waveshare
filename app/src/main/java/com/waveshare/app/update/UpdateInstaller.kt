package com.waveshare.app.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import com.waveshare.app.R
import kotlin.coroutines.cancellation.CancellationException
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Installs a checked update APK (UpdateDownload) through Android's PackageInstaller session API
 * instead of opening the file with an ACTION_VIEW intent.
 *
 * The APK is streamed into a MODE_FULL_INSTALL session for this package (API 21+), fsynced and
 * committed; the installer's answer arrives at [UpdateInstallReceiver] through a PendingIntent
 * broadcast. SDK guards (WaveShare supports API 22~35):
 *  - PackageInstaller sessions: API 21+ (fine on minSdk 22)
 *  - SessionParams.setRequireUserAction / USER_ACTION_NOT_REQUIRED: API 31+
 *  - SessionParams.setPackageSource / PACKAGE_SOURCE_OTHER: API 33+
 *  - PendingIntent.FLAG_MUTABLE: API 31+ (from Android 12 every PendingIntent needs a
 *    mutability flag, and the installer writes its status into this one's extras)
 *  - canRequestPackageInstalls(): API 26+ (UpdateSheet.canInstall)
 *
 * UpdateDownload has already checked the archive's package name, version code and signing
 * certificate; Android's package installer re-verifies the signature before replacing the app.
 */
object UpdateInstaller {

    /** Broadcast action carrying the installer's answer to a committed session. */
    internal const val ACTION_INSTALL_STATUS = "com.waveshare.app.update.action.INSTALL_STATUS"

    /** File name inside the session. The installer ignores it; it only has to be non-empty. */
    private const val SESSION_NAME = "update.apk"
    private const val CHUNK = 64 * 1024
    private const val STATUS_URI_PREFIX = "waveshare://update-install/"

    /** Which step of a session install stopped, when nothing was committed. */
    enum class Failure { SESSION, WRITE, COMMIT, BUSY }

    /**
     * One install at a time, process-wide: a double tap or a second sheet must not create
     * a second PackageInstaller session for the same update.
     */
    internal class InstallGate {
        private val held = AtomicBoolean(false)
        fun tryAcquire(): Boolean = held.compareAndSet(false, true)
        fun release() {
            held.set(false)
        }
    }

    private val gate = InstallGate()

    sealed class Result {
        /** The session was committed; the installer answers at [UpdateInstallReceiver]. */
        object Committed : Result()

        /** Nothing was committed, and the session (if one was created) was abandoned. */
        class Failed(val failure: Failure) : Result()
    }

    /**
     * Creates a session for this package, copies [apk] into it, fsyncs and commits it, with a
     * PendingIntent broadcast to [UpdateInstallReceiver] as the answer. Blocks while the file
     * is copied (a few tens of milliseconds for a ~3 MB APK), so call it off the main thread.
     * [isCancelled] is polled per chunk and again right before commit: a cancellation there
     * abandons the session and throws [CancellationException], so closing the sheet mid-copy
     * never leaves a committed install behind. A second concurrent call fails as
     * [Failure.BUSY] instead of creating a duplicate session.
     */
    fun install(context: Context, apk: File, isCancelled: () -> Boolean = { false }): Result {
        if (!gate.tryAcquire()) return Result.Failed(Failure.BUSY)
        try {
            return installLocked(context, apk, isCancelled)
        } finally {
            gate.release()
        }
    }

    private fun installLocked(context: Context, apk: File, isCancelled: () -> Boolean): Result {
        if (!apk.isFile || apk.length() <= 0L) return Result.Failed(Failure.SESSION)
        val installer: PackageInstaller = try {
            context.packageManager.packageInstaller
        } catch (e: Exception) {
            return Result.Failed(Failure.SESSION)
        }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        params.setSize(apk.length())
        // API 31+: an update of the app's own package needs no extra user action beyond what
        // the installer itself asks for.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        // API 33+: record where the APK came from. WaveShare updates itself from its GitHub
        // release, not from an app store, so the session is marked as another source (same as
        // BusEta's installer).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            params.setPackageSource(PackageInstaller.PACKAGE_SOURCE_OTHER)
        }
        val sessionId = try {
            installer.createSession(params)
        } catch (e: Exception) {
            return Result.Failed(Failure.SESSION)
        }
        var session: PackageInstaller.Session? = null
        try {
            session = try {
                installer.openSession(sessionId)
            } catch (e: Exception) {
                abandon(installer, null, sessionId)
                return Result.Failed(Failure.SESSION)
            }
            try {
                val out = session.openWrite(SESSION_NAME, 0L, apk.length())
                try {
                    apk.inputStream().use { input ->
                        val buf = ByteArray(CHUNK)
                        while (true) {
                            if (isCancelled()) throw CancellationException("Install cancelled")
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                    }
                    session.fsync(out)
                } finally {
                    out.close()
                }
            } catch (e: CancellationException) {
                abandon(installer, session, sessionId)
                throw e
            } catch (e: Exception) {
                abandon(installer, session, sessionId)
                return Result.Failed(Failure.WRITE)
            }
            // Last chance: cancelled after the copy but before commit must not install.
            if (isCancelled()) {
                abandon(installer, session, sessionId)
                throw CancellationException("Install cancelled")
            }
            try {
                session.commit(callbackIntent(context, sessionId).intentSender)
            } catch (e: Exception) {
                abandon(installer, session, sessionId)
                return Result.Failed(Failure.COMMIT)
            }
            return Result.Committed
        } finally {
            runCatching { session?.close() }
        }
    }

    private fun abandon(installer: PackageInstaller, session: PackageInstaller.Session?, sessionId: Int) {
        runCatching { session?.abandon() }
        runCatching { installer.abandonSession(sessionId) }
    }

    /**
     * The answer PendingIntent: an explicit broadcast to [UpdateInstallReceiver], unique to the
     * session (request code and data) so one session's answer never lands in another's.
     */
    private fun callbackIntent(context: Context, sessionId: Int): PendingIntent {
        val intent = Intent(context, UpdateInstallReceiver::class.java).apply {
            action = ACTION_INSTALL_STATUS
            data = Uri.parse(STATUS_URI_PREFIX + sessionId)
        }
        return PendingIntent.getBroadcast(context, sessionId, intent, callbackFlags(Build.VERSION.SDK_INT))
    }

    /**
     * Flags for the answer PendingIntent: FLAG_UPDATE_CURRENT always, plus FLAG_MUTABLE from
     * API 31 (Android 12+ requires an explicit mutability flag, and the package installer fills
     * its status and confirmation intent into this PendingIntent's extras). Below API 31
     * FLAG_MUTABLE does not exist and is left out.
     */
    internal fun callbackFlags(sdkInt: Int): Int =
        PendingIntent.FLAG_UPDATE_CURRENT or
            if (sdkInt >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0

    /** What [UpdateInstallReceiver] does with a session's answer status. */
    enum class Outcome { CONFIRM, SUCCESS, CANCELLED, FAILED }

    /**
     * Sorts a PackageInstaller answer status (PackageInstaller.EXTRA_STATUS): ask the user to
     * confirm through the intent in Intent.EXTRA_INTENT, report success, report that the user
     * cancelled, or report a failure. Any code that is not one the installer defines fails
     * closed as [Outcome.FAILED].
     */
    internal fun outcomeOf(status: Int): Outcome = when (status) {
        PackageInstaller.STATUS_PENDING_USER_ACTION -> Outcome.CONFIRM
        PackageInstaller.STATUS_SUCCESS -> Outcome.SUCCESS
        PackageInstaller.STATUS_FAILURE_ABORTED -> Outcome.CANCELLED
        else -> Outcome.FAILED
    }

    /**
     * The user-facing message for a session's answer status: success, cancelled, a reason for
     * each of the installer's failure codes, or the generic failure line for anything else.
     */
    internal fun messageFor(status: Int): Int = when (status) {
        PackageInstaller.STATUS_SUCCESS -> R.string.update_install_success
        PackageInstaller.STATUS_FAILURE_ABORTED -> R.string.update_install_cancelled
        PackageInstaller.STATUS_FAILURE_BLOCKED -> R.string.update_install_blocked
        PackageInstaller.STATUS_FAILURE_CONFLICT -> R.string.update_install_conflict
        PackageInstaller.STATUS_FAILURE_STORAGE -> R.string.update_install_storage
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> R.string.update_install_incompatible
        PackageInstaller.STATUS_FAILURE_INVALID -> R.string.update_install_invalid
        else -> R.string.update_install_failed
    }
}
