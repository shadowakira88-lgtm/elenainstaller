package com.elena.installer

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File

/** How an app is built for Windows: the release file, the tag prefix of Windows releases, and the name Windows lists it under. */
data class WinBuild(val asset: String, val tagPrefix: String, val match: String)

/** One app in the list. [repo] is "owner/repo" on GitHub, [asset] is the APK file name inside the release. */
data class AppEntry(
    val name: String,
    val pkg: String,
    val repo: String,
    val asset: String,
    val desc: String,
    val win: WinBuild? = null,
)

/**
 * The list of Elena apps. It is read from apps.json in this repo on GitHub, so a new app can be added
 * by editing that file only (no new installer build needed). The last good copy is cached, and a copy
 * bundled in the APK is the final fallback when offline.
 */
object Catalog {
    const val SELF_PKG = "com.elena.installer"
    private const val REMOTE =
        "https://raw.githubusercontent.com/shadowakira88-lgtm/elenainstaller/main/app/src/main/assets/apps.json"

    val self = AppEntry(
        name = "Elena Installer",
        pkg = SELF_PKG,
        repo = "shadowakira88-lgtm/elenainstaller",
        asset = "ElenaInstaller.apk",
        desc = "This app. Installs and updates all Elena apps",
    )

    fun parse(text: String): List<AppEntry> {
        val arr = JSONObject(text).getJSONArray("apps")
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            AppEntry(
                name = o.getString("name"),
                pkg = o.getString("pkg"),
                repo = o.getString("repo"),
                asset = o.getString("asset"),
                desc = o.optString("desc", ""),
                win = o.optJSONObject("windows")?.let {
                    WinBuild(it.getString("asset"), it.optString("tagPrefix", ""), it.optString("match", o.getString("name")))
                },
            )
        }
    }

    private fun fetchRemote(cache: File, http: OkHttpClient): List<AppEntry>? = try {
        val req = Request.Builder().url(REMOTE).header("Cache-Control", "no-cache").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) {
                null
            } else {
                val text = r.body?.string().orEmpty()
                val list = parse(text)
                cache.writeText(text)
                list
            }
        }
    } catch (e: Exception) {
        null
    }

    private fun readCache(cache: File): List<AppEntry>? = try {
        if (cache.exists()) parse(cache.readText()) else null
    } catch (e: Exception) {
        null
    }

    fun load(ctx: Context, http: OkHttpClient): List<AppEntry> {
        val cache = File(ctx.filesDir, "apps_cache.json")
        val list = fetchRemote(cache, http)
            ?: readCache(cache)
            ?: parse(ctx.assets.open("apps.json").bufferedReader().use { it.readText() })
        return listOf(self) + list.filter { it.pkg != SELF_PKG }
    }
}
