package com.caller

import android.app.Activity
import android.app.Application
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * GitHub Releases in-app updater.
 * Each release must attach an `update.json` asset alongside its APK:
 * {"versionCode":2,"versionName":"1.0.1","apkAsset":"Caller-1.0.1.apk","sha256":"..."}
 * The updater offers the newest release, and installs it only if every check passes: every release between the
 * installed version and the newest one is there in order and is a version of its own (only their small update.json
 * is read, their APKs are never downloaded), the release's own update.json (version agrees with the tag, valid
 * SHA-256, newer than the installed version) and then the downloaded file (checksum, package, version code and name,
 * signing key). A release that fails a check is never installed.
 */
object AppUpdateManager {
    private const val TAG = "AppUpdateManager"
    private const val PREFS = "app_update_manager"
    private const val KEY_LAST_CHECK = "last_check"
    private const val KEY_DOWNLOAD_ID = "download_id"
    private const val KEY_VERSION_CODE = "version_code"
    private const val KEY_FILE_PATH = "file_path"
    private const val KEY_SHA256 = "sha256"
    private const val KEY_AWAITING_INSTALL_PERMISSION = "awaiting_install_permission"
    private const val KEY_PROMPTED_VERSION_CODE = "prompted_version_code"
    private const val KEY_VERSION_NAME = "version_name"
    // Installed version code when the file was downloaded: a file is only installed on the version it was downloaded for.
    private const val KEY_STEP_FROM = "step_from_version_code"

    private const val CHECK_INTERVAL_MS = 12 * 60 * 60 * 1000L
    // A downloaded file that has waited longer than this may no longer be the newest release: it is dropped.
    private const val PENDING_MAX_AGE_MS = 12 * 60 * 60 * 1000L
    // Taps on the update buttons closer together than this count as one tap, and the system installer is not opened
    // again this soon after it was opened.
    private const val TAP_DEBOUNCE_MS = 1500L
    private const val INSTALLER_REOPEN_GUARD_MS = 3000L
    private const val MAX_RELEASE_PAGES = 20
    private const val MANIFEST_ASSET = "update.json"
    // How often and how far apart the API is asked again while git's tag list already shows a newer release (about 30 s).
    private const val CATCH_UP_TRIES = 10
    private const val CATCH_UP_WAIT_MS = 3000L

    sealed class DownloadState {
        object Idle : DownloadState()
        /** A manual check is running: the screen shows it the moment the button is tapped. */
        object Checking : DownloadState()
        /** A manual check found nothing newer than the installed version. */
        object UpToDate : DownloadState()
        data class Downloading(val progressPercent: Int, val downloadedBytes: Long, val totalBytes: Long) : DownloadState()
        /** The system installer was just opened; ends when the app is in front again. */
        object OpeningInstaller : DownloadState()
        data class Error(val message: String) : DownloadState()
    }

    private val _downloadState = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val downloadState: StateFlow<DownloadState> = _downloadState.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val isDownloading = AtomicBoolean(false)
    private val isChecking = AtomicBoolean(false)
    private val isCheckingPending = AtomicBoolean(false)
    @Volatile private var lastTapAtMs = 0L
    @Volatile private var lastInstallerOpenAtMs = 0L
    // The last file that passed every check as it is on disk (path, size, time, versions): it is not hashed again.
    @Volatile private var lastVerifiedFileKey: String? = null
    private val lifecycleRegistered = AtomicBoolean(false)

    @Volatile
    private var currentActivityRef: WeakReference<Activity>? = null

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /** [attachedSha256] is GitHub's own SHA-256 of the APK attached to the release, when it reports one. */
    internal data class Release(
        val tag: String,
        val versionName: String,
        val versionCode: Long,
        val apkUrl: String,
        val sha256: String?,
        val attachedSha256: String? = null
    )

    /** The releases from the installed version up to the newest one are not a row of real versions in order: nothing is installed. */
    private class ReleaseOrderException(val tag: String, val problem: String) : Exception("Release $tag: $problem")

    /**
     * Tracks whichever Activity is in the foreground (MainActivity or MessagingActivity)
     * so the installer prompt always launches from an active foreground Activity context.
     */
    private fun ensureLifecycleTracking(activity: Activity) {
        currentActivityRef = WeakReference(activity)
        if (lifecycleRegistered.compareAndSet(false, true)) {
            activity.application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(a: Activity, savedInstanceState: Bundle?) {
                    currentActivityRef = WeakReference(a)
                }

                override fun onActivityStarted(a: Activity) {
                    currentActivityRef = WeakReference(a)
                }

                override fun onActivityResumed(a: Activity) {
                    currentActivityRef = WeakReference(a)
                    // Back from the installer without installing. Before checkAndInstallPending, which may open it again.
                    if (_downloadState.value == DownloadState.OpeningInstaller) _downloadState.value = DownloadState.Idle
                    checkAndInstallPending(a)
                }

                override fun onActivityPaused(a: Activity) {}
                override fun onActivityStopped(a: Activity) {}
                override fun onActivitySaveInstanceState(a: Activity, outState: Bundle) {}
                override fun onActivityDestroyed(a: Activity) {
                    if (currentActivityRef?.get() === a) {
                        currentActivityRef = null
                    }
                }
            })
        }
    }

    /** True when this tap repeats the one just before it (a double tap): it must do nothing. */
    @Synchronized
    private fun isRepeatedTap(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (isDuplicateTap(now, lastTapAtMs, TAP_DEBOUNCE_MS)) return true
        lastTapAtMs = now
        return false
    }

    /** Opens the installer for a file that is already downloaded (once per version, unless the user asked). */
    private fun promptPendingInstall(activity: Activity, file: File, isManual: Boolean) {
        val prefs = activity.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val targetVer = prefs.getLong(KEY_VERSION_CODE, -1L)
        val alreadyPromptedVer = prefs.getLong(KEY_PROMPTED_VERSION_CODE, -1L)
        if (isManual || targetVer != alreadyPromptedVer) {
            prefs.edit().putLong(KEY_PROMPTED_VERSION_CODE, targetVer).apply()
            openInstaller(currentActivityRef?.get() ?: activity, file)
        }
    }

    /**
     * Order of everything that happens, nothing is skipped and nothing is installed before the last step passes:
     *  1. a repeated tap is ignored
     *  2. the newest release is asked for (one small request) and compared with the installed version
     *  3. every release between the installed version and the newest one must be there, in order (on 8.10.54 with
     *     8.10.59 as the newest: 55, 56, 57, 58, then 59), and each must be a version of its own, not another release
     *     with only the number changed: its update.json agrees with its number, its version code is above the one
     *     before it, and its file is its own. Only their small update.json is read, their APKs are never downloaded
     *  4. a file that is already downloaded is only installed if it IS that newest release, otherwise it is deleted
     *  5. the release's own update.json is checked (version = tag, valid SHA-256, newer than installed)
     *  6. enough free storage is checked, then the APK is downloaded
     *  7. the downloaded file is checked (checksum, package, version code and name, signing key)
     *  8. only then the system installer is opened
     */
    fun checkForUpdate(activity: Activity, isManual: Boolean = false) {
        // Before anything else: a second tap must not start a second check or open the installer a second time.
        if (isManual && isRepeatedTap()) return
        ensureLifecycleTracking(activity)
        val appContext = activity.applicationContext
        deleteInstalledUpdateIfSafe(appContext)

        if (isDownloading.get()) {
            if (isManual) toast(appContext, "Update download is already in progress...")
            return
        }

        val repository = if (BuildConfig.GITHUB_RELEASE_REPOSITORY.isNotBlank()) {
            BuildConfig.GITHUB_RELEASE_REPOSITORY.trim()
        } else {
            "thetech113-create/dialer"
        }

        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val checkDue = isManual || System.currentTimeMillis() - prefs.getLong(KEY_LAST_CHECK, 0L) >= CHECK_INTERVAL_MS
        if (!checkDue) {
            // No check is due yet, so a file that is already downloaded is still offered. It is checked byte by byte,
            // so not on the main thread (code check 2026-12-02).
            scope.launch {
                val pending = getDownloadedUpdateFile(appContext) ?: return@launch
                withContext(Dispatchers.Main) { promptPendingInstall(activity, pending, isManual = false) }
            }
            return
        }
        if (!isChecking.compareAndSet(false, true)) return

        // The screen answers the tap right now; the network steps below take a moment.
        if (isManual) {
            _downloadState.value = DownloadState.Checking
            toast(appContext, "Checking for updates...")
        }

        prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()

        scope.launch {
            try {
                // A file already on disk, checked byte by byte here rather than on the main thread.
                val pending = getDownloadedUpdateFile(appContext)
                val pendingCode = prefs.getLong(KEY_VERSION_CODE, -1L)
                val result = runCatching {
                    latestRelease(repository, installedPackageInfo(appContext).versionName.orEmpty(), installedVersionCode(appContext))
                }
                val outOfOrder = result.exceptionOrNull() as? ReleaseOrderException

                // The newest release is the only one offered: when a check on it fails nothing is installed.
                fun reject(tag: String, problem: String) {
                    Log.w(TAG, "Release $tag rejected: $problem")
                    if (isManual) {
                        _downloadState.value = DownloadState.Error("Update $tag was not installed: $problem")
                        toast(appContext, "Update $tag was not installed: $problem")
                    } else {
                        _downloadState.value = DownloadState.Idle
                    }
                }

                // A file already on disk is installed only if it is the newest release (or the check could not run).
                if (pending != null) {
                    val checkFailed = result.isFailure && outOfOrder == null
                    val action = pendingFileAction(pendingCode, result.getOrNull()?.versionCode, checkFailed)
                    if (action == PendingFileAction.INSTALL) {
                        _downloadState.value = DownloadState.Idle
                        withContext(Dispatchers.Main) { promptPendingInstall(activity, pending, isManual) }
                        return@launch
                    }
                    Log.w(TAG, "Discarding the downloaded update $pendingCode: it is not the newest release, or the releases are not in order")
                    pending.delete()
                    clearDownload(appContext)
                }

                result.onSuccess { release ->
                    if (release == null) {
                        if (isManual) {
                            _downloadState.value = DownloadState.UpToDate
                            toast(appContext, "You are using the latest version")
                        } else {
                            _downloadState.value = DownloadState.Idle
                        }
                        return@onSuccess
                    }
                    val problem = releaseProblem(
                        release.tag, release.versionName, release.versionCode, release.sha256, installedVersionCode(appContext)
                    )
                    if (problem != null) {
                        reject(release.tag, problem)
                        return@onSuccess
                    }
                    toast(appContext, "Update ${release.tag} found. Downloading...")
                    enqueueDownload(appContext, release)
                }.onFailure { error ->
                    if (outOfOrder != null) {
                        reject(outOfOrder.tag, outOfOrder.problem)
                        return@onFailure
                    }
                    Log.w(TAG, "Update metadata check failed", error)
                    val msg = error.localizedMessage ?: "Network error"
                    val nothingPublished = msg.contains("404") || msg.contains("No releases", ignoreCase = true) ||
                        msg.contains("Not Found", ignoreCase = true)
                    if (isManual) {
                        if (nothingPublished) {
                            _downloadState.value = DownloadState.UpToDate
                            toast(appContext, "You are using the latest version")
                        } else {
                            _downloadState.value = DownloadState.Error("Unable to check for updates: $msg")
                            toast(appContext, "Unable to check for updates: $msg")
                        }
                    } else {
                        _downloadState.value = DownloadState.Idle
                    }
                }
            } finally {
                isChecking.set(false)
            }
        }
    }

    fun onDownloadComplete(context: Context, downloadId: Long) {
        val expected = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_DOWNLOAD_ID, -1L)
        if (downloadId != -1L && downloadId == expected) {
            val file = getDownloadedUpdateFile(context) ?: return
            openInstaller(currentActivityRef?.get() ?: context, file)
        }
    }

    /**
     * The newest published release, or null when it is not newer than the installed version (one small request).
     * Before it is offered, every release between the installed version and it must be there, in order, and each must
     * be a version of its own: [ReleaseOrderException] when not.
     */
    private suspend fun latestRelease(repository: String, installedVersionName: String, installedVersionCode: Long): Release? {
        require(repository.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) { "Invalid GitHub repository: $repository" }
        var release = getJson("https://api.github.com/repos/$repository/releases/latest")
        // GitHub's API shows a new release 15 to 20 s after it is published, its git tag list within about 2 s (timed
        // at 8.10.150 and 8.10.151; user report 2026-12-02). While the tag list is ahead, the API is asked again.
        val tagged = newestVersionTag(gitTagList(repository), release.optString("tag_name"))
        var tries = 0
        while (tries < CATCH_UP_TRIES && isAhead(tagged, release.optString("tag_name"))) {
            delay(CATCH_UP_WAIT_MS)
            tries++
            release = getJson("https://api.github.com/repos/$repository/releases/latest")
        }
        val tag = release.optString("tag_name").removePrefix("v").trim()
        val newest = parseVersionParts(tag)
        val installed = parseVersionParts(installedVersionName)
        if (newest == null || installed == null) return releaseFromJson(release)
        if (compareVersionParts(newest, installed) <= 0) return null

        // The usual case, one step up, needs no list: there is nothing in between to look for.
        val between = if (isNextVersion(installed, newest)) emptyList() else {
            var published = publishedReleasesAbove(repository, installed, newest)
            // The list shows a new release a few seconds after "latest" does (timed at 8.10.152): it is asked again.
            var listTries = 0
            while (listTries < CATCH_UP_TRIES && listIsBehind(newest, published.map { it.first })) {
                delay(CATCH_UP_WAIT_MS)
                listTries++
                published = publishedReleasesAbove(repository, installed, newest)
            }
            releaseOrderProblem(installed, newest, published.map { it.first })?.let { throw ReleaseOrderException(tag, it) }
            published.filter { compareVersionParts(it.first, newest) < 0 }
                .distinctBy { versionText(it.first) }
                .sortedWith { a, b -> compareVersionParts(a.first, b.first) }
                .map { it.second }
        }
        // Each release in between is read as well (its small update.json, never its APK), a few at a time.
        val chain = between.chunked(8).flatMap { chunk ->
            coroutineScope { chunk.map { json -> async { releaseInOrder(tag, json) } }.awaitAll() }
        } + releaseInOrder(tag, release)
        releaseChainProblem(installedVersionCode, chain)?.let { throw ReleaseOrderException(tag, it) }
        return chain.last()
    }

    /** One release of the row. When it is not complete or not readable the newest release is refused. */
    private fun releaseInOrder(newestTag: String, json: JSONObject): Release = try {
        releaseFromJson(json)
    } catch (unreadable: Exception) {
        // No update.json, no APK, or text that is not JSON breaks the order; a network error is only a failed check.
        if (unreadable is IllegalStateException || unreadable is JSONException) {
            throw ReleaseOrderException(newestTag, unreadable.message ?: "a release could not be read")
        }
        throw unreadable
    }

    /**
     * The published releases above [installed], each with its version. The list comes newest first; it is read a page
     * at a time until a release at or below the installed version has been seen.
     */
    private fun publishedReleasesAbove(repository: String, installed: List<Long>, newest: List<Long>): List<Pair<List<Long>, JSONObject>> {
        val perPage = releasePageSize(installed, newest)
        val found = mutableListOf<Pair<List<Long>, JSONObject>>()
        for (page in 1..MAX_RELEASE_PAGES) {
            val releases = getJsonArray("https://api.github.com/repos/$repository/releases?per_page=$perPage&page=$page")
            val items = (0 until releases.length()).mapNotNull { releases.optJSONObject(it) }
            val published = items.filter { !it.optBoolean("draft") && !it.optBoolean("prerelease") }
                .mapNotNull { item -> parseVersionParts(item.optString("tag_name"))?.let { it to item } }
            found += published.filter { compareVersionParts(it.first, installed) > 0 }
            val reachedInstalled = published.any { compareVersionParts(it.first, installed) <= 0 }
            if (reachedInstalled || items.size < perPage) break
        }
        return found
    }

    /** Everything about a release comes from its own update.json; nothing is guessed from the tag. */
    private fun releaseFromJson(release: JSONObject): Release {
        val tag = release.optString("tag_name").removePrefix("v").trim()
        val assets = release.optJSONArray("assets") ?: error("Release $tag has no assets")
        val assetsByName = mutableMapOf<String, String>()
        val digestsByName = mutableMapOf<String, String>()
        for (index in 0 until assets.length()) {
            val asset = assets.optJSONObject(index) ?: continue
            val name = asset.optString("name")
            val url = asset.optString("browser_download_url")
            if (name.isNotBlank() && url.startsWith("https://")) assetsByName[name] = url
            // GitHub's own checksum of the uploaded file, "sha256:<64 hex>"; uploads from before it kept one have none.
            Regex("sha256:([0-9a-fA-F]{64})").matchEntire(asset.optString("digest"))?.let { digestsByName[name] = it.groupValues[1] }
        }
        val manifestUrl = assetsByName[MANIFEST_ASSET] ?: error("Release $tag has no update.json")
        val manifest = getJson(manifestUrl)
        val apkAsset = manifest.optString("apkAsset")
        val apkUrl = assetsByName[apkAsset] ?: error("Release $tag: the APK named in update.json is not attached")
        return Release(
            tag = tag,
            versionName = manifest.optString("versionName").trim(),
            versionCode = manifest.optLong("versionCode", -1L),
            apkUrl = apkUrl,
            sha256 = manifest.optString("sha256").trim().takeIf { it.isNotEmpty() },
            attachedSha256 = digestsByName[apkAsset]
        )
    }

    private fun getJson(url: String): JSONObject = JSONObject(getBody(url))

    private fun getJsonArray(url: String): JSONArray = JSONArray(getBody(url))

    /** The git tag list of the repository (git's own "info/refs" answer, never kept by GitHub), or "" when not read. */
    private fun gitTagList(repository: String): String = runCatching {
        val request = Request.Builder().url("https://github.com/$repository.git/info/refs?service=git-upload-pack")
            .header("User-Agent", "Caller-Android-Updater")
            .build()
        http.newCall(request).execute().use { response -> if (response.isSuccessful) response.body?.string().orEmpty() else "" }
    }.getOrDefault("")

    private fun getBody(url: String): String {
        val request = Request.Builder().url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "Caller-Android-Updater")
            .build()
        http.newCall(request).execute().use { response ->
            if (response.code == 404) {
                error("No GitHub releases published yet")
            }
            require(response.isSuccessful) { "GitHub returned HTTP ${response.code}" }
            return response.body?.string()?.trim()?.removePrefix("\uFEFF") ?: error("Empty GitHub response")
        }
    }

    /**
     * Downloads the APK directly inside this app process using OkHttpClient
     * so no external DownloadManager or browser app is ever invoked.
     */
    private fun enqueueDownload(context: Context, release: Release) {
        val directory = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "updates").apply { mkdirs() }
        val target = File(directory, "update-${release.versionCode}.apk")
        directDownloadInApp(context.applicationContext, release, target)
    }

    fun checkAndInstallPending(activity: Activity) {
        currentActivityRef = WeakReference(activity)
        val appContext = activity.applicationContext
        // The downloaded file is checked byte by byte (checksum, APK): not on the main thread, where it made the app
        // stutter each time it came to the front with an update waiting (code check 2026-12-02). One check at a time.
        if (!isCheckingPending.compareAndSet(false, true)) return
        scope.launch {
            try {
                deleteInstalledUpdateIfSafe(appContext)
                val file = getDownloadedUpdateFile(appContext) ?: return@launch
                withContext(Dispatchers.Main) {
                    val shown = currentActivityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed } ?: return@withContext
                    offerPendingInstall(shown, file)
                }
            } finally {
                isCheckingPending.set(false)
            }
        }
    }

    /** What [checkAndInstallPending] does with a checked file; it may open Settings or the installer, so on the main thread. */
    private fun offerPendingInstall(activity: Activity, file: File) {
        val prefs = activity.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val awaitingPermission = prefs.getBoolean(KEY_AWAITING_INSTALL_PERMISSION, false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            // Only open Settings automatically if we haven't already sent the user there
            if (!awaitingPermission) {
                openInstaller(activity, file)
            }
            return
        }

        // User just granted "Install unknown apps" and returned to the app, or download finished while backgrounded
        val targetVer = prefs.getLong(KEY_VERSION_CODE, -1L)
        val promptedVer = prefs.getLong(KEY_PROMPTED_VERSION_CODE, -1L)
        if (awaitingPermission || targetVer != promptedVer) {
            prefs.edit()
                .putBoolean(KEY_AWAITING_INSTALL_PERMISSION, false)
                .putLong(KEY_PROMPTED_VERSION_CODE, targetVer)
                .apply()
            openInstaller(activity, file)
        }
    }

    fun getDownloadedUpdateFile(context: Context): File? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val filePath = prefs.getString(KEY_FILE_PATH, null) ?: return null
        val file = File(filePath)
        if (file.isFile && file.length() > 0) {
            if (System.currentTimeMillis() - file.lastModified() > PENDING_MAX_AGE_MS) {
                Log.w(TAG, "Discarding the downloaded update: it has waited longer than 12 hours")
                file.delete()
                clearDownload(context)
                return null
            }
            val expectedVer = prefs.getLong(KEY_VERSION_CODE, -1L)
            val installedVer = installedVersionCode(context)
            if (expectedVer > installedVer) {
                // A file from before this check, or downloaded for another installed version, is not trusted: never use it.
                val fileKey = "${file.absolutePath}|${file.length()}|${file.lastModified()}|$installedVer|$expectedVer"
                val problem = when {
                    prefs.getLong(KEY_STEP_FROM, -1L) != installedVer -> "it was downloaded for a different installed version"
                    fileKey == lastVerifiedFileKey -> null
                    else -> verifyApkIntegrity(
                        context, file, expectedVer, prefs.getString(KEY_VERSION_NAME, "").orEmpty(), prefs.getString(KEY_SHA256, null)
                    ).also { if (it == null) lastVerifiedFileKey = fileKey }
                }
                if (problem == null) return file
                Log.w(TAG, "Discarding the downloaded update: $problem")
                file.delete()
                clearDownload(context)
            }
        }
        return null
    }

    private fun directDownloadInApp(context: Context, release: Release, target: File) {
        if (!isDownloading.compareAndSet(false, true)) return

        scope.launch {
            val tempFile = File(target.parentFile, "${target.name}.part")
            try {
                if (tempFile.exists()) tempFile.delete()
                if (target.exists()) target.delete()

                _downloadState.value = DownloadState.Downloading(0, 0L, 0L)

                val request = Request.Builder()
                    .url(release.apkUrl)
                    .header("User-Agent", "Caller-Android-Updater")
                    .build()

                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) error("HTTP ${response.code}")
                    val body = response.body ?: error("Empty response body")
                    val totalBytes = body.contentLength()
                    // Before any byte is written: room for the file, and about as much again for the installer.
                    val freeBytes = target.parentFile?.usableSpace ?: Long.MAX_VALUE
                    if (totalBytes > 0 && freeBytes < totalBytes * 2) {
                        error("Not enough free storage for the update (needs about ${totalBytes * 2 / (1024 * 1024)} MB)")
                    }
                    var downloadedBytes = 0L

                    body.byteStream().use { input ->
                        FileOutputStream(tempFile).use { output ->
                            val buffer = ByteArray(8192)
                            var bytesRead: Int
                            var lastEmitMs = 0L
                            while (input.read(buffer).also { bytesRead = it } != -1) {
                                output.write(buffer, 0, bytesRead)
                                downloadedBytes += bytesRead
                                val now = System.currentTimeMillis()
                                if (now - lastEmitMs > 100 || downloadedBytes == totalBytes) {
                                    lastEmitMs = now
                                    val progressPercent = if (totalBytes > 0) (downloadedBytes * 100 / totalBytes).toInt().coerceIn(0, 100) else -1
                                    _downloadState.value = DownloadState.Downloading(progressPercent, downloadedBytes, totalBytes)
                                }
                            }
                            output.fd.sync()
                        }
                    }
                }

                if (!tempFile.renameTo(target)) {
                    tempFile.copyTo(target, overwrite = true)
                    tempFile.delete()
                }

                val verificationError = verifyApkIntegrity(context, target, release.versionCode, release.versionName, release.sha256)
                if (verificationError != null) {
                    Log.e(TAG, "APK verification failed: $verificationError")
                    if (target.exists()) target.delete()
                    clearDownload(context)
                    _downloadState.value = DownloadState.Error(verificationError)
                    toast(context, verificationError)
                    return@launch
                }

                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY_FILE_PATH, target.absolutePath)
                    .putLong(KEY_VERSION_CODE, release.versionCode)
                    .putString(KEY_VERSION_NAME, release.versionName)
                    .putLong(KEY_STEP_FROM, installedVersionCode(context))
                    .putString(KEY_SHA256, release.sha256)
                    .remove(KEY_PROMPTED_VERSION_CODE)
                    .apply()

                Log.i(TAG, "In-app download complete for versionCode=${release.versionCode}; launching installer")
                toast(context, "Download complete! Opening installer...")

                withContext(Dispatchers.Main) {
                    val launchContext = currentActivityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed } ?: context
                    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putLong(KEY_PROMPTED_VERSION_CODE, release.versionCode)
                        .apply()
                    _downloadState.value = DownloadState.Idle
                    openInstaller(launchContext, target)
                }
            } catch (error: Exception) {
                Log.e(TAG, "Direct in-app download failed", error)
                if (tempFile.exists()) tempFile.delete()
                _downloadState.value = DownloadState.Error(error.localizedMessage ?: "Download failed")
                toast(context, "Download failed: ${error.localizedMessage ?: "Unknown error"}")
            } finally {
                isDownloading.set(false)
            }
        }
    }

    /**
     * Null when the file is exactly the update that was chosen and may be installed; otherwise the reason it must not be.
     * Every check has to pass: right checksum, this app, the expected version (and newer than the installed one), and
     * the same signing key as the installed app.
     */
    private fun verifyApkIntegrity(
        context: Context,
        file: File,
        expectedVersionCode: Long,
        expectedVersionName: String,
        expectedSha256: String?
    ): String? {
        if (!file.isFile || file.length() == 0L) return "Downloaded APK file is empty"
        if (expectedSha256.isNullOrBlank()) return "The release has no checksum, so it was not installed"
        if (!sha256(file).equals(expectedSha256.trim(), ignoreCase = true)) {
            return "The update file is damaged (checksum mismatch), so it was not installed"
        }
        val archive = packageInfoWithSigners(context, file.absolutePath)
            ?: return "Downloaded file is not a valid APK archive"
        if (archive.packageName != context.packageName) {
            return "APK package mismatch (${archive.packageName} != ${context.packageName})"
        }
        val archiveCode = archiveVersionCode(archive)
        if (archiveCode != expectedVersionCode) {
            return "The update file is version code $archiveCode, expected $expectedVersionCode, so it was not installed"
        }
        if (archiveCode <= installedVersionCode(context)) return "The update file is not newer than the installed version"
        if (expectedVersionName.isNotBlank() && archive.versionName != expectedVersionName) {
            return "The update file is version ${archive.versionName}, expected $expectedVersionName, so it was not installed"
        }
        // Android refuses a differently signed update at install time anyway; this says so before the installer opens.
        val installedSigners = packageInfoWithSigners(context, null)?.let(::signerDigests).orEmpty()
        val archiveSigners = signerDigests(archive)
        if (installedSigners.isNotEmpty() && archiveSigners.isNotEmpty() && installedSigners != archiveSigners) {
            return "The update is signed with a different key than the installed app, so it was not installed"
        }
        return null
    }

    private fun packageInfoWithSigners(context: Context, archivePath: String?): PackageInfo? = runCatching {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES
        else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val packageFlags = PackageManager.PackageInfoFlags.of(flags.toLong())
            if (archivePath != null) context.packageManager.getPackageArchiveInfo(archivePath, packageFlags)
            else context.packageManager.getPackageInfo(context.packageName, packageFlags)
        } else {
            @Suppress("DEPRECATION")
            if (archivePath != null) context.packageManager.getPackageArchiveInfo(archivePath, flags)
            else context.packageManager.getPackageInfo(context.packageName, flags)
        }
    }.getOrNull()

    private fun signerDigests(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        return signatures.orEmpty().map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    @Synchronized
    private fun installerRecentlyOpened(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (isDuplicateTap(now, lastInstallerOpenAtMs, INSTALLER_REOPEN_GUARD_MS)) return true
        lastInstallerOpenAtMs = now
        return false
    }

    private fun openInstaller(context: Context, file: File) {
        if (installerRecentlyOpened()) return
        _downloadState.value = DownloadState.OpeningInstaller
        try {
            val activeContext = currentActivityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed } ?: context
            val prefs = activeContext.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activeContext.packageManager.canRequestPackageInstalls()) {
                toast(activeContext, "Allow 'Install unknown apps' permission to finish update")
                prefs.edit()
                    .putString(KEY_FILE_PATH, file.absolutePath)
                    .putBoolean(KEY_AWAITING_INSTALL_PERMISSION, true)
                    .apply()
                val permissionIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activeContext.packageName}")
                ).apply {
                    if (activeContext !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activeContext.startActivity(permissionIntent)
                return
            }

            prefs.edit().putBoolean(KEY_AWAITING_INSTALL_PERMISSION, false).apply()

            val uri = FileProvider.getUriForFile(
                activeContext,
                "${activeContext.packageName}.update-file-provider",
                file
            )

            // Use ACTION_INSTALL_PACKAGE with read-only URI permission so Android opens
            // the official system Package Installer directly without offering third-party apps.
            // No "not unknown source" / installer-name extras: those claim a store or system install, which this
            // app is not, and Play Protect watches for apps that do (8.10.100).
            // Always in a task of its own (the user 2026-12-10): started from the open app it went into the app's
            // task, so its "Done / Open" screen, left without a tap when the update closed the app, came up again
            // inside the app the next time it was opened.
            @Suppress("DEPRECATION")
            val installIntent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                data = uri
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            if (installIntent.resolveActivity(activeContext.packageManager) != null) {
                activeContext.startActivity(installIntent)
            } else {
                val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activeContext.startActivity(viewIntent)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open installer", e)
            _downloadState.value = DownloadState.Idle
            toast(context, "Error opening installer: ${e.localizedMessage}")
        }
    }

    private fun deleteInstalledUpdateIfSafe(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val version = prefs.getLong(KEY_VERSION_CODE, -1L)
        if (version > 0 && installedVersionCode(context) >= version) {
            prefs.getString(KEY_FILE_PATH, null)?.let { File(it).takeIf(File::isFile)?.delete() }
            clearDownload(context)
            // A newer release that came out meanwhile is looked for at the next start, not after the 12 h wait.
            prefs.edit().remove(KEY_LAST_CHECK).apply()
        }
    }

    private fun clearDownload(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        .remove(KEY_DOWNLOAD_ID)
        .remove(KEY_VERSION_CODE)
        .remove(KEY_FILE_PATH)
        .remove(KEY_SHA256)
        .remove(KEY_VERSION_NAME)
        .remove(KEY_STEP_FROM)
        .remove(KEY_PROMPTED_VERSION_CODE)
        .putBoolean(KEY_AWAITING_INSTALL_PERMISSION, false)
        .apply()

    private fun installedPackageInfo(context: Context): PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }

    private fun installedVersionCode(context: Context): Long = archiveVersionCode(installedPackageInfo(context))

    private fun archiveVersionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()

    private fun sha256(file: File): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun toast(context: Context, message: String) =
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
        }
}

internal enum class PendingFileAction { INSTALL, DISCARD }

/** The one button of the Software update page. */
internal enum class UpdateButton(val label: String) {
    CHECK("Check for Updates"),
    CHECKING("Checking..."),
    DOWNLOADING("Downloading..."),
    OPENING("Opening installer..."),
    INSTALL("Install Downloaded Update Now")
}

/** Install takes the place of Check when a [downloaded] update waits, but never behind an installer that is open. */
internal fun updateButton(state: AppUpdateManager.DownloadState, downloaded: Boolean): UpdateButton = when {
    state is AppUpdateManager.DownloadState.Checking -> UpdateButton.CHECKING
    state is AppUpdateManager.DownloadState.Downloading -> UpdateButton.DOWNLOADING
    state is AppUpdateManager.DownloadState.OpeningInstaller -> UpdateButton.OPENING
    downloaded -> UpdateButton.INSTALL
    else -> UpdateButton.CHECK
}

/**
 * What to do with a file that is already downloaded once the newest release is known. It is installed only when it IS
 * the newest release (or the check could not run, so nothing says otherwise). If a newer release exists, or none is
 * newer than the installed version any more, it is deleted.
 */
internal fun pendingFileAction(pendingVersionCode: Long, newestVersionCode: Long?, checkFailed: Boolean): PendingFileAction =
    if (checkFailed || (newestVersionCode != null && newestVersionCode <= pendingVersionCode)) PendingFileAction.INSTALL
    else PendingFileAction.DISCARD

/** True when [nowMs] is within [windowMs] after [lastMs]: the same tap or action repeated. */
internal fun isDuplicateTap(nowMs: Long, lastMs: Long, windowMs: Long): Boolean = nowMs - lastMs in 0 until windowMs

/**
 * The highest version tag ("v8.10.151") in git's tag list, or null. Only tags with as many numbers as [like] (the API's
 * latest release) count: the repository also has old tags such as v117 and v8.8 with no release. Peeled lines ("^{}")
 * and other tags are skipped.
 */
internal fun newestVersionTag(refs: String, like: String): String? {
    val size = parseVersionParts(like)?.size ?: return null
    return Regex("refs/tags/(v?\\d+(?:\\.\\d+)*)\n").findAll(refs).map { it.groupValues[1] }
        .filter { parseVersionParts(it)?.size == size }
        .maxWithOrNull { a, b -> compareVersionParts(parseVersionParts(a)!!, parseVersionParts(b)!!) }
}

/** True when the release list does not show [newest] yet, although the API's latest release is it. */
internal fun listIsBehind(newest: List<Long>, published: List<List<Long>>): Boolean =
    published.none { compareVersionParts(it, newest) == 0 }

/** True when git's tag list names a newer version than the API's latest release: the API has not caught up yet. */
internal fun isAhead(tagged: String?, apiLatest: String): Boolean {
    val ahead = tagged?.let(::parseVersionParts) ?: return false
    val latest = parseVersionParts(apiLatest) ?: return false
    return compareVersionParts(ahead, latest) > 0
}

/** "v8.10.46" -> [8, 10, 46]; null when the text is not a dotted number. */
internal fun parseVersionParts(text: String): List<Long>? {
    val parts = text.trim().removePrefix("v").split(".").map { it.toLongOrNull() ?: return null }
    return parts.takeIf { it.isNotEmpty() }
}

internal fun compareVersionParts(a: List<Long>, b: List<Long>): Int {
    for (i in 0 until maxOf(a.size, b.size)) {
        val c = a.getOrElse(i) { 0L }.compareTo(b.getOrElse(i) { 0L })
        if (c != 0) return c
    }
    return 0
}

/** "8.10.55" for [8, 10, 55]. */
internal fun versionText(parts: List<Long>): String = parts.joinToString(".")

/**
 * True when [next] is the release that comes right after [previous]: one number goes up by exactly one and every
 * number after it starts again at 0 (8.10.55 -> 8.10.56, 8.10.55 -> 8.11.0, 8.10.55 -> 9.0.0).
 */
internal fun isNextVersion(previous: List<Long>, next: List<Long>): Boolean {
    val size = maxOf(previous.size, next.size)
    val a = List(size) { previous.getOrElse(it) { 0L } }
    val b = List(size) { next.getOrElse(it) { 0L } }
    val first = (0 until size).firstOrNull { a[it] != b[it] } ?: return false
    return b[first] == a[first] + 1 && (first + 1 until size).all { b[it] == 0L }
}

/**
 * Why the newest release must not be installed although it is newer, or null when the releases are in order. Starting
 * at the installed version, every published release up to [newest] must follow the one before it (55, 56, 57, 58, 59),
 * and nothing published may be above [newest]. [published] may come in any order and may hold older releases too.
 */
internal fun releaseOrderProblem(installed: List<Long>, newest: List<Long>, published: List<List<Long>>): String? {
    val above = published.filter { compareVersionParts(it, installed) > 0 }
        .sortedWith { a, b -> compareVersionParts(a, b) }
    above.lastOrNull { compareVersionParts(it, newest) > 0 }?.let {
        return "release ${versionText(it)} is above the one marked as the latest"
    }
    if (above.none { compareVersionParts(it, newest) == 0 }) return "it is not in the list of releases"
    var previous = installed
    for (version in above) {
        if (compareVersionParts(version, previous) == 0) continue
        if (!isNextVersion(previous, version)) {
            return "a release is missing between ${versionText(previous)} and ${versionText(version)}"
        }
        previous = version
    }
    return null
}

/**
 * Why the releases from the installed version up to the newest are not a row of real, different versions, or null when
 * they are. [chain] is in order, oldest first, and ends with the newest. A release that is another release with only
 * the number changed is caught here: each one needs an update.json that agrees with its number, a version code above
 * the one before it, and a file of its own (the file its checksum names, and not the file of another release).
 */
internal fun releaseChainProblem(installedVersionCode: Long, chain: List<AppUpdateManager.Release>): String? {
    var previousCode = installedVersionCode
    val fileOwners = mutableMapOf<String, String>()
    for (release in chain) {
        releaseProblem(release.tag, release.versionName, release.versionCode, release.sha256, Long.MIN_VALUE)?.let {
            return "release ${release.tag}: $it"
        }
        val sha = release.sha256.orEmpty().lowercase()
        if (release.attachedSha256 != null && !release.attachedSha256.equals(sha, ignoreCase = true)) {
            return "release ${release.tag}: the attached file is not the one its checksum names"
        }
        if (release.versionCode <= previousCode) {
            return "release ${release.tag} has version code ${release.versionCode}, which is not above $previousCode of the version before it"
        }
        fileOwners[sha]?.let { return "release ${release.tag} has the same file as release $it" }
        fileOwners[sha] = release.tag
        previousCode = release.versionCode
    }
    return null
}

/** How many releases to ask for at once, so that one request normally reaches from the newest down to the installed one. */
internal fun releasePageSize(installed: List<Long>, newest: List<Long>): Int {
    val sameSeries = installed.size == newest.size && installed.dropLast(1) == newest.dropLast(1)
    val steps = if (sameSeries) newest.last() - installed.last() else 30L
    return (steps + 1).coerceIn(10L, 100L).toInt()
}

/**
 * Why a release must not be installed, or null when it may be. The release's own update.json has to agree with its tag,
 * carry a real checksum, and be newer than what is installed.
 */
internal fun releaseProblem(tag: String, versionName: String, versionCode: Long, sha256: String?, installedVersionCode: Long): String? {
    val tagParts = parseVersionParts(tag)
    val nameParts = parseVersionParts(versionName)
    return when {
        tagParts == null || nameParts == null || compareVersionParts(tagParts, nameParts) != 0 ->
            "update.json says version \"$versionName\" but the release is $tag"
        sha256 == null || !sha256.matches(Regex("[0-9a-fA-F]{64}")) -> "the release has no valid checksum"
        versionCode <= installedVersionCode -> "it is not newer than the installed version"
        else -> null
    }
}

class UpdateDownloadReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == DownloadManager.ACTION_DOWNLOAD_COMPLETE) {
            AppUpdateManager.onDownloadComplete(context, intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L))
        }
    }
}
