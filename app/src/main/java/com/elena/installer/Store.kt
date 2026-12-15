package com.elena.installer

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Where an install is: downloading the APK, waiting for the owner to confirm, or being installed by the system. */
enum class Phase { None, Download, Send, Confirm, Install, Fetch }

data class AppState(
    val entry: AppEntry,
    val installed: String? = null,
    val latest: String? = null,
    val checking: Boolean = true,
    val error: String? = null,
    val phase: Phase = Phase.None,
    val progress: Float = 0f,
    val phaseStart: Long = 0L,
    val jobId: Long = 0L,
    val raw: Float = 0f,
    val baseline: Float = 0f,
) {
    val busy: Boolean get() = phase != Phase.None
    val hasUpdate: Boolean
        get() = installed != null && latest != null && Versions.isNewer(latest, installed)
}

object Versions {
    private val num = Regex("\\d+")

    private fun lastNumber(s: String): Long? = num.findAll(s).lastOrNull()?.value?.toLongOrNull()

    /**
     * All Elena apps use the GitHub run number as the last part of the version
     * (tag v1.0.25, build-25 ...), so the last number is what is compared.
     */
    fun isNewer(tag: String, installed: String): Boolean {
        val r = lastNumber(tag)
        val l = lastNumber(installed)
        return if (r != null && l != null) r > l else show(tag) != installed
    }

    fun show(tag: String): String = tag.removePrefix("v")
}

/** All state of the app lives here so it survives screen rotation and install callbacks. */
object Store {
    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    // The GitHub API is not used: its anonymous limit is shared per IP and mobile networks hit HTTP 403.
    // The web redirect of /releases/latest gives the newest tag without that limit.
    private val noRedirect = http.newBuilder().followRedirects(false).build()

    val apps = MutableStateFlow<List<AppState>>(emptyList())
    val loading = MutableStateFlow(false)
    val message = MutableStateFlow<String?>(null)
    val notice = MutableStateFlow<String?>(null)

    /** Devices paired in Shadow Explorer, the one whose apps are shown (null = this phone), and what it is. */
    val peers = MutableStateFlow<List<Peer>>(emptyList())
    val peersNote = MutableStateFlow<String?>(null)
    val target = MutableStateFlow<Peer?>(null)
    val targetWindows = MutableStateFlow(false)
    val targetCanInstall = MutableStateFlow(true)
    @Volatile private var remoteApps: List<DevApp> = emptyList()

    fun init(ctx: Context) {
        app = ctx.applicationContext
    }

    fun reloadPeers() {
        scope.launch {
            try {
                val list = Remote.loadPeers(app)
                peers.value = list
                peersNote.value = if (list.isEmpty()) "No paired device yet. Pair one in Shadow Explorer first." else null
                val t = target.value
                if (t != null && list.none { it.id == t.id }) selectTarget(null)
            } catch (e: Exception) {
                peers.value = emptyList()
                peersNote.value = e.message
                if (target.value != null) selectTarget(null)
            }
        }
    }

    /** Switches between this phone and a paired device. */
    fun selectTarget(p: Peer?) {
        if (apps.value.any { it.busy }) {
            message.value = "Wait for the current job to finish"
            return
        }
        if (target.value?.id == p?.id && (p != null || !targetWindows.value)) return
        target.value = p
        targetWindows.value = false
        remoteApps = emptyList()
        apps.value = emptyList()
        loading.value = false
        refresh()
    }

    private fun remoteInstalled(e: AppEntry): String? {
        val list = remoteApps
        return if (targetWindows.value) {
            val m = e.win?.match ?: return null
            list.firstOrNull { it.name.contains(m, ignoreCase = true) }?.version?.ifBlank { "?" }
        } else {
            list.firstOrNull { it.pkg == e.pkg }?.version?.ifBlank { "?" }
        }
    }

    private fun installedVersion(pkg: String): String? = try {
        @Suppress("DEPRECATION")
        app.packageManager.getPackageInfo(pkg, 0).versionName ?: "?"
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    private fun patch(pkg: String, f: (AppState) -> AppState) {
        apps.update { list -> list.map { if (it.entry.pkg == pkg) f(it) else it } }
    }

    fun refresh() {
        if (loading.value) return
        loading.value = true
        val tg = target.value
        scope.launch {
            try {
                if (tg != null) {
                    val j = Remote.apps(tg)
                    targetWindows.value = j.optString("platform", "android") == "windows"
                    targetCanInstall.value = j.optBoolean("canInstall", true)
                    val a = j.optJSONArray("apps")
                    val list = ArrayList<DevApp>()
                    if (a != null) {
                        for (i in 0 until a.length()) {
                            val o = a.getJSONObject(i)
                            list += DevApp(o.optString("n"), o.optString("p"), o.optString("v"))
                        }
                    }
                    remoteApps = list
                }
                if (target.value?.id != tg?.id) return@launch
                val win = tg != null && targetWindows.value
                val all = Catalog.load(app, http)
                val entries = if (win) all.filter { it.win != null && it.pkg != Catalog.SELF_PKG } else all
                val old = apps.value.associateBy { it.entry.pkg }
                apps.value = entries.map { e ->
                    val fresh = AppState(e, if (tg != null) remoteInstalled(e) else installedVersion(e.pkg))
                    val o = old[e.pkg]
                    if (o != null && o.busy) {
                        fresh.copy(
                            phase = o.phase, progress = o.progress, phaseStart = o.phaseStart,
                            jobId = o.jobId, raw = o.raw, baseline = o.baseline, latest = o.latest,
                        )
                    } else {
                        fresh
                    }
                }
                entries.map { e ->
                    async {
                        val r = runCatching { latestTag(e, win) }
                        patch(e.pkg) {
                            it.copy(
                                latest = r.getOrNull(),
                                error = r.exceptionOrNull()?.message,
                                checking = false,
                            )
                        }
                    }
                }.awaitAll()
            } catch (e: Exception) {
                message.value = if (tg != null) "${tg.name}: ${e.message}" else "Cannot load the app list: ${e.message}"
            } finally {
                loading.value = false
            }
        }
    }

    /** Called when the screen comes back (for example after the system install dialog). */
    fun onResume() {
        reloadPeers()
        if (target.value != null) return
        apps.update { list -> list.map { it.copy(installed = installedVersion(it.entry.pkg)) } }
    }

    private fun latestTag(e: AppEntry, windows: Boolean = false): String {
        val prefix = if (windows) e.win?.tagPrefix.orEmpty() else ""
        if (prefix.isNotEmpty()) return latestWithPrefix(e.repo, prefix)
        val req = Request.Builder().url("https://github.com/${e.repo}/releases/latest").build()
        noRedirect.newCall(req).execute().use { r ->
            val loc = r.header("Location")
                ?: throw IOException(if (r.code == 404) "Repo not found" else "HTTP ${r.code}")
            val marker = "/releases/tag/"
            val i = loc.indexOf(marker)
            if (i < 0) throw IOException("No release yet")
            return Uri.decode(loc.substring(i + marker.length).trimEnd('/'))
        }
    }

    /** Windows builds are pre-releases between many Android releases: the release feed lists enough of them. */
    private fun latestWithPrefix(repo: String, prefix: String): String {
        val req = Request.Builder().url("https://github.com/$repo/releases.atom").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            val text = r.body?.string().orEmpty()
            for (m in Regex("/releases/tag/([^\"<\\s]+)").findAll(text)) {
                val t = Uri.decode(m.groupValues[1])
                if (t.startsWith(prefix)) return t
            }
        }
        throw IOException("No Windows release yet")
    }

    /** Tap on the button of a row: Install, Update or Open. */
    fun action(pkg: String) {
        val st = apps.value.firstOrNull { it.entry.pkg == pkg } ?: return
        if (st.busy) return
        val tg = target.value
        if (tg != null) {
            remoteAction(tg, st)
            return
        }
        if (st.installed != null && !st.hasUpdate) {
            open(st)
            return
        }
        val tag = st.latest ?: run {
            message.value = "${st.entry.name}: ${st.error ?: "no version found yet, tap Refresh"}"
            return
        }
        if (apps.value.any { it.busy }) {
            message.value = "Wait for the current install to finish"
            return
        }
        if (!app.packageManager.canRequestPackageInstalls()) {
            message.value = "Allow \"Install unknown apps\" for Elena Installer, then tap again"
            try {
                app.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (e: Exception) {
            }
            return
        }
        val job = System.currentTimeMillis()
        patch(pkg) { it.copy(phase = Phase.Download, progress = 0f, phaseStart = job, jobId = job, raw = 0f, baseline = 0f) }
        scope.launch {
            try {
                val f = download(st.entry, tag) { p -> patch(pkg) { it.copy(progress = p) } }
                patch(pkg) { it.copy(phase = Phase.Install, progress = 0f, phaseStart = System.currentTimeMillis()) }
                Installer.install(app, f, pkg)
            } catch (e: Exception) {
                patch(pkg) { it.copy(phase = Phase.None) }
                message.value = "${st.entry.name}: ${e.message}"
                return@launch
            }
            // Safety net: if the system never answers (screen left on the confirm page, for example), unlock the row.
            delay(5 * 60 * 1000L)
            val now = apps.value.firstOrNull { it.entry.pkg == pkg }
            if (now != null && now.busy && now.jobId == job) {
                patch(pkg) { it.copy(phase = Phase.None) }
                message.value = "${st.entry.name}: no answer from the system. Tap Refresh to see if it was installed."
            }
        }
    }

    /** Gets the APK of an app as a file named after the app and version: the installed copy if it is current, else the latest release. */
    private fun apkFile(st: AppState, onProgress: (Float) -> Unit): File {
        val useLocal = st.installed != null && !st.hasUpdate
        val version = if (useLocal) st.installed!! else Versions.show(st.latest ?: error("no version found yet, tap Refresh"))
        val safe = (st.entry.name + "-" + version).replace(Regex("[^A-Za-z0-9._-]"), "_") + ".apk"
        val dir = File(app.cacheDir, "apk/share").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, safe)
        if (useLocal) {
            val src = File(app.packageManager.getApplicationInfo(st.entry.pkg, 0).sourceDir)
            src.copyTo(out, overwrite = true)
        } else {
            download(st.entry, st.latest!!, onProgress = onProgress).copyTo(out, overwrite = true)
            File(app.cacheDir, "apk/${st.entry.pkg}.apk").delete()
        }
        return out
    }

    /** Download APK (save to the Downloads folder) or Share APK (hand it to any app) for one row. */
    fun exportApk(pkg: String, share: Boolean) {
        if (target.value != null) return
        val st = apps.value.firstOrNull { it.entry.pkg == pkg } ?: return
        if (apps.value.any { it.busy }) {
            message.value = "Wait for the current job to finish"
            return
        }
        if (st.installed == null && st.latest == null) {
            message.value = "${st.entry.name}: ${st.error ?: "no version found yet, tap Refresh"}"
            return
        }
        notice.value = null
        val job = System.currentTimeMillis()
        patch(pkg) { it.copy(phase = Phase.Fetch, progress = 0f, phaseStart = job, jobId = job) }
        scope.launch {
            try {
                val f = apkFile(st) { p -> patch(pkg) { it.copy(progress = p) } }
                if (share) {
                    val uri = FileProvider.getUriForFile(app, "com.elena.installer.files", f)
                    val send = Intent(Intent.ACTION_SEND)
                        .setType("application/vnd.android.package-archive")
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .putExtra(Intent.EXTRA_SUBJECT, f.name)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    send.clipData = android.content.ClipData.newRawUri(f.name, uri)
                    app.startActivity(
                        Intent.createChooser(send, "Share ${st.entry.name} APK")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION),
                    )
                } else {
                    val where = saveToDownloads(f)
                    notice.value = "${st.entry.name}: saved $where"
                }
            } catch (e: Exception) {
                message.value = "${st.entry.name}: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                patch(pkg) { if (it.jobId == job) it.copy(phase = Phase.None) else it }
            }
        }
    }

    private fun saveToDownloads(f: File): String {
        val mime = "application/vnd.android.package-archive"
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ElenaApps")
            }
            val uri = app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                ?: throw IOException("cannot create the file in Downloads")
            app.contentResolver.openOutputStream(uri)!!.use { o -> f.inputStream().use { it.copyTo(o) } }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ElenaApps")
            dir.mkdirs()
            f.copyTo(File(dir, f.name), overwrite = true)
        }
        return "Downloads/ElenaApps/${f.name}"
    }

    /** Install / Update / Open for a row while a paired device is selected. */
    private fun remoteAction(tg: Peer, st: AppState) {
        val pkg = st.entry.pkg
        val win = targetWindows.value
        if (st.installed != null && !st.hasUpdate) {
            if (!win) {
                scope.launch {
                    try {
                        Remote.launch(tg, pkg)
                        notice.value = "Asked ${tg.name} to open ${st.entry.name}. If nothing opens, tap the notification on that device."
                    } catch (e: Exception) {
                        message.value = "${st.entry.name}: ${e.message}"
                    }
                }
            }
            return
        }
        val tag = st.latest ?: run {
            message.value = "${st.entry.name}: ${st.error ?: "no version found yet, tap Refresh"}"
            return
        }
        if (apps.value.any { it.busy }) {
            message.value = "Wait for the current install to finish"
            return
        }
        val asset = if (win) st.entry.win?.asset ?: return else st.entry.asset
        notice.value = null
        val job = System.currentTimeMillis()
        patch(pkg) { it.copy(phase = Phase.Download, progress = 0f, phaseStart = job, jobId = job) }
        scope.launch {
            try {
                val f = download(st.entry, tag, asset) { p -> patch(pkg) { it.copy(progress = p) } }
                patch(pkg) { it.copy(phase = Phase.Send, progress = 0f, phaseStart = System.currentTimeMillis()) }
                try {
                    val params = if (win) listOf("name" to asset, "app" to pkg) else listOf("pkg" to pkg)
                    Remote.pushInstall(tg, f, params) { p -> patch(pkg) { it.copy(progress = p) } }
                } finally {
                    f.delete()
                }
                if (win) {
                    patch(pkg) { it.copy(phase = Phase.None) }
                    notice.value = "${st.entry.name}: started on ${tg.name}. Confirm on that PC."
                    delay(4000)
                    refresh()
                } else {
                    waitRemote(tg, st.entry, job)
                }
            } catch (e: Exception) {
                patch(pkg) { it.copy(phase = Phase.None) }
                message.value = "${st.entry.name}: ${e.message ?: "failed"}"
            }
        }
    }

    /** Follows the install on the other device until it says it is done or failed. */
    private suspend fun waitRemote(tg: Peer, e: AppEntry, job: Long) {
        val pkg = e.pkg
        patch(pkg) { it.copy(phase = Phase.Confirm, progress = 0f, phaseStart = System.currentTimeMillis()) }
        var tries = 0
        while (tries < 150) {
            delay(2000)
            tries++
            if (target.value?.id != tg.id) return
            val st = try {
                Remote.installStatus(tg, pkg)
            } catch (x: Exception) {
                continue
            }
            when (st.optString("state")) {
                "confirm" -> patch(pkg) { if (it.phase != Phase.Confirm) it.copy(phase = Phase.Confirm, phaseStart = System.currentTimeMillis()) else it }
                "installing" -> patch(pkg) { if (it.phase != Phase.Install) it.copy(phase = Phase.Install, phaseStart = System.currentTimeMillis()) else it }
                "success" -> {
                    patch(pkg) { it.copy(phase = Phase.None) }
                    notice.value = "${e.name} installed on ${tg.name}"
                    refresh()
                    return
                }
                "failed" -> {
                    patch(pkg) { it.copy(phase = Phase.None) }
                    message.value = "${e.name}: ${st.optString("msg").ifBlank { "install failed" }}"
                    return
                }
            }
        }
        patch(pkg) { if (it.jobId == job) it.copy(phase = Phase.None) else it }
        message.value = "${e.name}: no answer from ${tg.name} yet. Check that device, then tap Refresh."
        refresh()
    }


    private fun open(st: AppState) {
        if (st.entry.pkg == Catalog.SELF_PKG) return
        val i = app.packageManager.getLaunchIntentForPackage(st.entry.pkg)
        if (i == null) {
            message.value = "${st.entry.name} has no screen to open"
        } else {
            app.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun download(e: AppEntry, tag: String, asset: String = e.asset, onProgress: (Float) -> Unit): File {
        val dir = File(app.cacheDir, "apk").apply { mkdirs() }
        val out = File(dir, if (asset == e.asset) e.pkg + ".apk" else e.pkg + "-" + asset)
        out.delete()
        val url = "https://github.com/${e.repo}/releases/download/${Uri.encode(tag)}/$asset"
        fetchFile(url, out, asset, onProgress)
        return out
    }

    /**
     * Downloads [url] to [out]. The file comes in 6 parts at the same time: some internet providers slow down
     * every single connection to GitHub, and the parts add up. One plain connection is the fallback.
     */
    private fun fetchFile(url: String, out: File, asset: String, onProgress: (Float) -> Unit) {
        val probe = http.newCall(Request.Builder().url(url).header("Range", "bytes=0-0").build()).execute().use { r ->
            if (r.code == 206) {
                val total = r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: -1L
                Pair(r.request.url.toString(), total)
            } else if (!r.isSuccessful) {
                throw IOException("Download failed (HTTP ${r.code}), is $asset in the release?")
            } else {
                null
            }
        }
        if (probe != null && probe.second > 4L * 1024 * 1024) {
            try {
                fetchParts(probe.first, probe.second, out, onProgress)
                return
            } catch (e: Exception) {
                out.delete()
            }
        }
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("Download failed (HTTP ${r.code}), is $asset in the release?")
            val body = r.body ?: throw IOException("Empty response")
            val total = body.contentLength()
            var done = 0L
            var last = 0L
            body.byteStream().use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (total > 0 && now - last > 150) {
                            last = now
                            onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            }
        }
    }

    private fun fetchParts(url: String, total: Long, out: File, onProgress: (Float) -> Unit) {
        val parts = 6
        val done = java.util.concurrent.atomic.AtomicLong(0)
        val failure = java.util.concurrent.atomic.AtomicReference<Exception?>(null)
        java.io.RandomAccessFile(out, "rw").use { it.setLength(total) }
        val size = (total + parts - 1) / parts
        val threads = (0 until parts).map { p ->
            val from = p * size
            val to = minOf(total - 1, from + size - 1)
            Thread {
                try {
                    var pos = from
                    var tries = 0
                    while (pos <= to && failure.get() == null) {
                        try {
                            val req = Request.Builder().url(url).header("Range", "bytes=$pos-$to").build()
                            http.newCall(req).execute().use { r ->
                                if (r.code != 206) throw IOException("HTTP ${r.code}")
                                val body = r.body ?: throw IOException("Empty response")
                                java.io.RandomAccessFile(out, "rw").use { raf ->
                                    raf.seek(pos)
                                    val buf = ByteArray(128 * 1024)
                                    val input = body.byteStream()
                                    while (pos <= to) {
                                        val n = input.read(buf, 0, minOf(buf.size.toLong(), to - pos + 1).toInt())
                                        if (n < 0) throw IOException("Connection closed early")
                                        raf.write(buf, 0, n)
                                        pos += n
                                        done.addAndGet(n.toLong())
                                    }
                                }
                            }
                        } catch (e: IOException) {
                            if (++tries >= 4) throw e
                            Thread.sleep(1000L * tries)
                        }
                    }
                } catch (e: Exception) {
                    failure.compareAndSet(null, e)
                }
            }.apply { isDaemon = true; start() }
        }
        while (threads.any { it.isAlive }) {
            onProgress((done.get().toFloat() / total).coerceIn(0f, 1f))
            Thread.sleep(150)
        }
        failure.get()?.let { throw it }
        if (done.get() < total) throw IOException("Download incomplete")
        onProgress(1f)
    }

    /** The system wants the owner to confirm this install. */
    fun onConfirmNeeded(pkg: String) {
        patch(pkg) { it.copy(phase = Phase.Confirm, phaseStart = System.currentTimeMillis(), baseline = it.raw) }
    }

    /**
     * Progress of the install session reported by Android. The first 80% of it is the APK being handed over
     * (already done by now), the last 20% is the system installing it, so only that part is shown.
     */
    fun onInstallProgress(pkg: String, raw: Float) {
        patch(pkg) { st ->
            if (!st.busy || st.phase == Phase.Download || st.phase == Phase.Fetch || st.phase == Phase.Send || target.value != null) {
                st
            } else {
                val p = ((raw - 0.8f) / 0.2f).coerceIn(0f, 1f)
                when {
                    st.phase == Phase.Confirm && raw > st.baseline + 0.001f ->
                        st.copy(raw = raw, phase = Phase.Install, progress = p, phaseStart = System.currentTimeMillis())
                    st.phase == Phase.Confirm -> st.copy(raw = raw)
                    else -> st.copy(raw = raw, progress = maxOf(st.progress, p))
                }
            }
        }
    }

    fun onInstalled(pkg: String) {
        patch(pkg) { it.copy(phase = Phase.None, installed = installedVersion(pkg)) }
        message.value = null
        File(app.cacheDir, "apk/$pkg.apk").delete()
    }

    fun onInstallFailed(pkg: String, reason: String?) {
        patch(pkg) { it.copy(phase = Phase.None) }
        val name = apps.value.firstOrNull { it.entry.pkg == pkg }?.entry?.name ?: pkg
        message.value = "$name: ${reason ?: "install cancelled"}"
    }
}
