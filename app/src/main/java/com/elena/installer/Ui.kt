package com.elena.installer

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.delay

private val Bg = Color(0xFF0B1426)
private val Card = Color(0xFF14223D)
private val Blue = Color(0xFF3D8BFF)
private val Green = Color(0xFF2EAD5B)
private val Muted = Color(0xFF9FB1CF)
private val Warn = Color(0xFFFFB74D)
private val Bad = Color(0xFFFF8A80)

@Composable
fun ElenaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Blue,
            background = Bg,
            surface = Card,
            onSurface = Color.White,
            onBackground = Color.White,
        ),
        content = content,
    )
}

/** Button with a clear white ring when focused, so it can be used with a keypad / D-pad. */
@Composable
fun FocusButton(text: String, color: Color, enabled: Boolean = true, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Button(
        onClick = onClick,
        enabled = enabled,
        colors = ButtonDefaults.buttonColors(containerColor = color),
        modifier = Modifier
            .onFocusChanged { focused = it.isFocused }
            .border(if (focused) 3.dp else 0.dp, if (focused) Color.White else Color.Transparent, RoundedCornerShape(50))
            .defaultMinSize(minWidth = 96.dp),
    ) { Text(text) }
}

@Composable
fun Root() {
    val apps by Store.apps.collectAsState()
    val loading by Store.loading.collectAsState()
    val msg by Store.message.collectAsState()
    val notice by Store.notice.collectAsState()
    val peers by Store.peers.collectAsState()
    val peersNote by Store.peersNote.collectAsState()
    val target by Store.target.collectAsState()
    val tgWin by Store.targetWindows.collectAsState()
    val tgCan by Store.targetCanInstall.collectAsState()
    val anyBusy = apps.any { it.busy }
    val selfUpdate = if (target != null) null else apps.firstOrNull { it.entry.pkg == Catalog.SELF_PKG && it.hasUpdate }

    Column(
        Modifier
            .fillMaxSize()
            .background(Bg)
            .systemBarsPadding()
            .padding(horizontal = 16.dp),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Elena Installer", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Text("Version ${BuildConfig.VERSION_NAME}", fontSize = 13.sp, color = Muted)
            }
            FocusButton(if (loading) "Checking..." else "Refresh", Blue, enabled = !loading) { Store.refresh() }
        }

        Text(
            if (target == null) "Showing this phone"
            else "Showing ${target?.name} (${if (tgWin) "Windows PC" else "Android"})",
            fontSize = 13.sp, color = Muted,
        )
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FocusButton("This phone", if (target == null) Blue else Color(0xFF3B4A6B), enabled = !anyBusy) { Store.selectTarget(null) }
            for (pr in peers) {
                FocusButton(pr.name, if (target?.id == pr.id) Blue else Color(0xFF3B4A6B), enabled = !anyBusy) { Store.selectTarget(pr) }
            }
        }
        if (peersNote != null && peers.isEmpty()) {
            Text(peersNote.orEmpty(), fontSize = 12.sp, color = Muted, modifier = Modifier.padding(bottom = 8.dp))
        }
        if (target != null && !tgWin && !tgCan) {
            Text(
                "That device has not allowed \"Install unknown apps\" for Shadow Explorer yet. Its settings page opens there on the first install.",
                fontSize = 12.sp, color = Warn, modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        if (tgWin && target != null) {
            Text(
                "Windows PC: only apps that have a Windows build are listed, and the PC asks for OK first.",
                fontSize = 12.sp, color = Muted, modifier = Modifier.padding(bottom = 8.dp),
            )
        }

        if (selfUpdate != null) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF3A2A0B))
                    .padding(14.dp),
            ) {
                Text(
                    "Installer update available: ${selfUpdate.installed} -> ${Versions.show(selfUpdate.latest.orEmpty())}",
                    color = Warn,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(8.dp))
                FocusButton("Update installer", Green, enabled = !anyBusy) { Store.action(Catalog.SELF_PKG) }
            }
        }

        if (msg != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF3A1414))
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(msg.orEmpty(), color = Bad, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                FocusButton("OK", Blue) { Store.message.value = null }
            }
        }

        if (notice != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF12301E))
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(notice.orEmpty(), color = Color(0xFF7BE0A0), fontSize = 13.sp, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                FocusButton("OK", Blue) { Store.notice.value = null }
            }
        }

        LazyColumn(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(apps, key = { it.entry.pkg }) { AppRow(it, anyBusy, target?.name) }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

@Composable
private fun AppRow(st: AppState, anyBusy: Boolean, device: String?) {
    val e = st.entry
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Card)
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AppIcon(e.pkg, st.installed, e.name)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(e.name, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                VersionLine(st)
                if (e.desc.isNotBlank()) Text(e.desc, fontSize = 12.sp, color = Muted)
                if (st.error != null && st.latest == null) Text(st.error, fontSize = 12.sp, color = Bad)
            }
            Spacer(Modifier.width(10.dp))
            RowAction(st, anyBusy)
        }
        if (st.busy) {
            Spacer(Modifier.height(10.dp))
            InstallStatus(st, device)
        } else if (device == null) {
            val can = (st.installed != null || st.latest != null) && !anyBusy
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FocusButton("Download APK", Color(0xFF3B4A6B), enabled = can) { Store.exportApk(e.pkg, false) }
                FocusButton("Share APK", Color(0xFF3B4A6B), enabled = can) { Store.exportApk(e.pkg, true) }
            }
        }
    }
}

/** Phase, percent, time passed and a rough time left for the row that is being installed. */
@Composable
private fun InstallStatus(st: AppState, device: String?) {
    val now by produceState(System.currentTimeMillis(), st.phase, st.phaseStart) {
        while (true) {
            value = System.currentTimeMillis()
            delay(500)
        }
    }
    val secs = ((now - st.phaseStart) / 1000L).coerceAtLeast(0L)
    val p = st.progress.coerceIn(0f, 1f)
    val percent = (p * 100).toInt()
    val eta = if (p >= 0.05f && secs >= 2 && p < 1f) (secs * (1f - p) / p).toLong() else null
    fun clock(t: Long) = if (t >= 60) "${t / 60}m ${t % 60}s" else "${t}s"

    when (st.phase) {
        Phase.Download -> {
            LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
            Text(
                "Downloading $percent%  |  ${clock(secs)}" + (eta?.let { "  |  about ${clock(it)} left" } ?: ""),
                fontSize = 12.sp, color = Muted,
            )
        }
        Phase.Confirm -> {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(
                if (device != null) "Waiting: tap Install on $device (screen or notification)  |  ${clock(secs)}"
                else "Waiting for the system to start the install... ${clock(secs)}",
                fontSize = 12.sp, color = Warn,
            )
        }
        Phase.Install -> {
            if (p > 0.01f) {
                LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            Text(
                (if (device != null) "Installing on $device..." else "Installing") + (if (p > 0.01f) " $percent%" else "") + "  |  ${clock(secs)}" +
                    (eta?.let { "  |  about ${clock(it)} left" } ?: ""),
                fontSize = 12.sp, color = Muted,
            )
        }
        Phase.Send -> {
            LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
            Text(
                "Sending to ${device ?: "device"} $percent%  |  ${clock(secs)}" + (eta?.let { "  |  about ${clock(it)} left" } ?: ""),
                fontSize = 12.sp, color = Muted,
            )
        }
        Phase.Fetch -> {
            if (p > 0.01f) {
                LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            Text(
                "Preparing APK" + (if (p > 0.01f) " $percent%" else "") + "  |  ${clock(secs)}" +
                    (eta?.let { "  |  about ${clock(it)} left" } ?: ""),
                fontSize = 12.sp, color = Muted,
            )
        }
        Phase.None -> Unit
    }
}

@Composable
private fun VersionLine(st: AppState) {
    val latest = st.latest?.let { Versions.show(it) }
    val (text, color) = when {
        st.installed == null && latest != null -> "Not installed  |  Latest $latest" to Muted
        st.installed == null -> (if (st.checking) "Not installed  |  checking..." else "Not installed") to Muted
        st.hasUpdate -> "Installed ${st.installed}  ->  $latest available" to Warn
        latest != null -> "Installed ${st.installed}  |  up to date" to Color(0xFF7BE0A0)
        st.checking -> "Installed ${st.installed}  |  checking..." to Muted
        else -> "Installed ${st.installed}" to Muted
    }
    Text(text, fontSize = 13.sp, color = color)
}

@Composable
private fun RowAction(st: AppState, anyBusy: Boolean) {
    val pkg = st.entry.pkg
    when {
        // While this app is being installed there is no button at all, so it cannot be started twice.
        st.busy -> Unit
        st.installed == null -> FocusButton("Install", Blue, enabled = st.latest != null && !anyBusy) { Store.action(pkg) }
        st.hasUpdate -> FocusButton("Update", Green, enabled = !anyBusy) { Store.action(pkg) }
        pkg == Catalog.SELF_PKG -> Unit
        Store.target.value != null && Store.targetWindows.value -> Unit
        else -> FocusButton("Open", Blue) { Store.action(pkg) }
    }
}

@Composable
private fun AppIcon(pkg: String, installed: String?, name: String) {
    val ctx = LocalContext.current
    val bmp = remember(pkg, installed) {
        try {
            ctx.packageManager.getApplicationIcon(pkg).toBitmap(96, 96).asImageBitmap()
        } catch (e: Exception) {
            null
        }
    }
    if (bmp != null) {
        Image(bmp, contentDescription = name, modifier = Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)))
    } else {
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(Color(0xFF24396B)),
            contentAlignment = Alignment.Center,
        ) {
            Text(name.take(1).uppercase(), color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
    }
}
