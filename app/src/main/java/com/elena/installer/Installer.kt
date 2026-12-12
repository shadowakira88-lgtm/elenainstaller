package com.elena.installer

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Hands a downloaded APK to the system installer through a PackageInstaller session. */
object Installer {
    const val ACTION = "com.elena.installer.INSTALL_RESULT"

    private val sessions = ConcurrentHashMap<Int, String>()
    private var registered = false

    private val callback = object : PackageInstaller.SessionCallback() {
        override fun onCreated(sessionId: Int) {}
        override fun onBadgingChanged(sessionId: Int) {}
        override fun onActiveChanged(sessionId: Int, active: Boolean) {}
        override fun onProgressChanged(sessionId: Int, progress: Float) {
            sessions[sessionId]?.let { Store.onInstallProgress(it, progress) }
        }

        override fun onFinished(sessionId: Int, success: Boolean) {
            sessions.remove(sessionId)
        }
    }

    private fun ensureCallback(ctx: Context) {
        if (registered) return
        registered = true
        ctx.packageManager.packageInstaller.registerSessionCallback(callback, Handler(Looper.getMainLooper()))
    }

    fun install(ctx: Context, apk: File, pkg: String) {
        ensureCallback(ctx)
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        // The system refuses the APK when it is not this package, a safety check against a wrong list entry.
        params.setAppPackageName(pkg)
        if (Build.VERSION.SDK_INT >= 31) {
            // Updates of apps that this installer installed earlier go in without the confirm screen
            // (needs the UPDATE_PACKAGES_WITHOUT_USER_ACTION permission in the manifest).
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            params.setInstallScenario(PackageManager.INSTALL_SCENARIO_FAST)
        }
        val id = pi.createSession(params)
        sessions[id] = pkg
        try {
            pi.openSession(id).use { session ->
                val total = apk.length()
                apk.inputStream().use { input ->
                    session.openWrite("app.apk", 0, total).use { out ->
                        val buf = ByteArray(128 * 1024)
                        var done = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            session.setStagingProgress(if (total > 0) done.toFloat() / total else 1f)
                        }
                        session.fsync(out)
                    }
                }
                val intent = Intent(ctx, InstallReceiver::class.java).setAction(ACTION).putExtra("pkg", pkg)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val pending = PendingIntent.getBroadcast(ctx, id, intent, flags)
                session.commit(pending.intentSender)
            }
        } catch (e: Exception) {
            sessions.remove(id)
            try {
                pi.abandonSession(id)
            } catch (x: Exception) {
            }
            throw e
        }
    }
}

/** Receives the result of the install session: asks the user to confirm, or reports success / failure. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Store.init(context)
        val pkg = intent.getStringExtra("pkg") ?: return
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirm != null) {
                    Store.onConfirmNeeded(pkg)
                    context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } else {
                    Store.onInstallFailed(pkg, "system did not show the install screen")
                }
            }
            PackageInstaller.STATUS_SUCCESS -> Store.onInstalled(pkg)
            PackageInstaller.STATUS_FAILURE_ABORTED -> Store.onInstallFailed(pkg, "Cancelled")
            else -> {
                val raw = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                val hint = when {
                    raw == null -> null
                    raw.contains("INCOMPATIBLE", true) || raw.contains("signature", true) ->
                        "$raw. The installed copy was signed with another key, uninstall it once and install again"
                    else -> raw
                }
                Store.onInstallFailed(pkg, hint)
            }
        }
    }
}
