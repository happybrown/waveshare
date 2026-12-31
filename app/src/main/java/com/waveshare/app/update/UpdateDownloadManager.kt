package com.waveshare.app.update

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * Runs the in-app update download outside any screen's lifecycle, in a process-wide scope like
 * the installer session (UpdateSheet.installScope).
 *
 * The download used to run in `activity.lifecycleScope`: rotating the phone mid-download
 * cancelled it, deleted the partial file from the cache, and because the version had already
 * been recorded as "told" the user was not offered it again for 12 hours. Now the download
 * belongs here; the sheet only observes [state] and draws it. Rotating cancels the observer,
 * not the download, and a recreated screen shows the sheet again ([UpdateSheet.showIfActive])
 * which picks the running (or just finished) session up.
 */
object UpdateDownloadManager {

    /** What the current download session is doing, as the sheet renders it. */
    sealed class State {
        /** No session (never started, cancelled, or handed to the installer). */
        object Idle : State()

        /** Fetching [release]: [read] of [total] bytes so far. */
        class Downloading(val release: UpdateCheck.Release, val read: Long, val total: Long) : State()

        /** [file] is fetched and checked, waiting for the sheet to hand it to the installer. */
        class Done(val release: UpdateCheck.Release, val file: File) : State()

        /** The download for [release] failed; [failure] says why (null: cancelled). */
        class Failed(val release: UpdateCheck.Release, val failure: UpdateDownload.Failure?) : State()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private var job: Job? = null

    /** The release this session belongs to, or null while idle. */
    val release: UpdateCheck.Release?
        get() = when (val s = _state.value) {
            is State.Downloading -> s.release
            is State.Done -> s.release
            is State.Failed -> s.release
            State.Idle -> null
        }

    /**
     * True while a sheet should be showing this session: a download is running, or it has just
     * finished and nobody has handed the file to the installer yet (screen rotated at the end).
     */
    val hasLiveSession: Boolean
        get() = when (val s = _state.value) {
            is State.Downloading -> s.release.apk != null
            is State.Done -> s.file.exists()
            else -> false
        }

    /**
     * Starts the download for [release] in the process scope. A download already running or
     * already finished for the same version is joined, not restarted.
     */
    fun start(context: Context, release: UpdateCheck.Release) {
        val current = _state.value
        if (current is State.Downloading && current.release.version == release.version) return
        if (current is State.Done && current.release.version == release.version && current.file.exists()) return
        job?.cancel()
        job = null
        val apk = release.apk
        if (apk == null) {
            _state.value = State.Failed(release, UpdateDownload.Failure.DOWNLOAD)
            return
        }
        _state.value = State.Downloading(release, 0L, apk.size)
        val app = context.applicationContext
        job = scope.launch {
            val (file, failure) = UpdateDownload(app).download(release) { read, total ->
                val s = _state.value
                if (s is State.Downloading && s.release.version == release.version) {
                    _state.value = State.Downloading(release, read, total)
                }
            }
            val s = _state.value
            // Only the session that is still current publishes its result: a cancelled or
            // superseded job must not overwrite the state of the next download.
            if (s is State.Downloading && s.release.version == release.version) {
                _state.value = when {
                    file != null -> State.Done(release, file)
                    !coroutineContext.isActive -> State.Idle
                    else -> State.Failed(release, failure)
                }
            }
        }
    }

    /** The user cancelled, or closed the sheet mid-download: stop it and leave nothing behind. */
    fun cancel(context: Context) {
        job?.cancel()
        job = null
        _state.value = State.Idle
        UpdateDownload.clearCache(context)
    }

    /** The sheet handed [State.Done]'s file to the installer: the session is over. */
    fun consume() {
        if (_state.value is State.Done) _state.value = State.Idle
    }

    /** Forgets a finished failure (the sheet was closed); the cached files are left alone. */
    fun reset() {
        if (job?.isActive != true && _state.value is State.Failed) _state.value = State.Idle
    }
}
