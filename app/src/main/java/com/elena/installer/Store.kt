package com.elena.installer

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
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
enum class Phase { None, Download, Confirm, Install }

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

    fun init(ctx: Context) {
        app = ctx.applicationContext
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
        scope.launch {
            try {
                val entries = Catalog.load(app, http)
                val old = apps.value.associateBy { it.entry.pkg }
                apps.value = entries.map { e ->
                    val fresh = AppState(e, installedVersion(e.pkg))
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
                        val r = runCatching { latestTag(e) }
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
                message.value = "Cannot load the app list: ${e.message}"
            } finally {
                loading.value = false
            }
        }
    }

    /** Called when the screen comes back (for example after the system install dialog). */
    fun onResume() {
        apps.update { list -> list.map { it.copy(installed = installedVersion(it.entry.pkg)) } }
    }

    private fun latestTag(e: AppEntry): String {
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

    /** Tap on the button of a row: Install, Update or Open. */
    fun action(pkg: String) {
        val st = apps.value.firstOrNull { it.entry.pkg == pkg } ?: return
        if (st.busy) return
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

    private fun open(st: AppState) {
        if (st.entry.pkg == Catalog.SELF_PKG) return
        val i = app.packageManager.getLaunchIntentForPackage(st.entry.pkg)
        if (i == null) {
            message.value = "${st.entry.name} has no screen to open"
        } else {
            app.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun download(e: AppEntry, tag: String, onProgress: (Float) -> Unit): File {
        val dir = File(app.cacheDir, "apk").apply { mkdirs() }
        val out = File(dir, e.pkg + ".apk")
        out.delete()
        val url = "https://github.com/${e.repo}/releases/download/${Uri.encode(tag)}/${e.asset}"
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("Download failed (HTTP ${r.code}), is ${e.asset} in the release?")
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
        return out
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
            if (!st.busy || st.phase == Phase.Download) {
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
