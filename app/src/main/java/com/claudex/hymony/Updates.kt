package com.claudex.hymony

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.core.content.edit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

private const val RELEASES = "https://github.com/TakeKazeX/Hymony/releases"
private const val MANIFEST = "update.json"
private const val INTERVAL_MILLIS = 24 * 60 * 60_000L
private const val TIMEOUT_MILLIS = 15_000

/** Where updates come from. Each [base] holds the manifest that the release workflow writes, next to the package it names. */
enum class Channel(val label: String, val summary: String, val base: String) {
    STABLE("正式版", "只在发布新版本号时更新", "$RELEASES/latest/download"),
    SNAPSHOT("快照版", "跟随每次提交更新，可能不稳定", "$RELEASES/download/snapshot")
}

data class Release(val code: Long, val name: String, val url: String, val size: Long)

internal fun parseRelease(channel: Channel, manifest: String) = JSONObject(manifest).run {
    Release(getLong("versionCode"), getString("versionName"), "${channel.base}/${getString("apk")}", getLong("size"))
}

data class UpdateState(
    val automatic: Boolean, val channel: Channel, val checking: Boolean = false,
    /** A newer release than the installed one. */
    val found: Release? = null,
    /** Whether the dialog about [found] is open. */
    val shown: Boolean = false,
    /** The share of the package that is downloaded, or null while nothing is. */
    val progress: Float? = null,
    /** Lets the user confirm the installation. Opened by the UI, as the system blocks that from the background. */
    val confirmation: Intent? = null
)

/** Finds newer releases on GitHub and hands them to the system installer, which only accepts the key of the installed app. */
class Updates(private val app: Application, private val transfers: Transfers) {
    private companion object {
        const val AUTOMATIC = "automatic"
        const val CHANNEL = "channel"
        const val CHECKED = "checked"
    }

    private val prefs = app.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val installed = app.packageManager.getPackageInfo(app.packageName, 0)
    val version = installed.versionName!!
    val state = MutableStateFlow(UpdateState(prefs.getBoolean(AUTOMATIC, false),
        prefs.getString(CHANNEL, null)?.let(Channel::valueOf) ?: Channel.STABLE))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var checking: Job? = null
    private var download: Job? = null

    fun setAutomatic(automatic: Boolean) {
        prefs.edit { putBoolean(AUTOMATIC, automatic) }
        state.update { it.copy(automatic = automatic) }
        if (automatic) check(asked = false)
    }

    fun select(channel: Channel) {
        checking?.cancel()
        prefs.edit {
            putString(CHANNEL, channel.name)
            remove(CHECKED)
        }
        state.update { it.copy(channel = channel, checking = false, found = null) }
        enter()
    }

    /** Checks once a day if the user turned that on. */
    fun enter() {
        val due = System.currentTimeMillis() - prefs.getLong(CHECKED, 0) >= INTERVAL_MILLIS
        if (state.value.automatic && due) check(asked = false)
    }

    /** Only answers with a dialog or a notice when the user [asked]. */
    fun check(asked: Boolean) {
        if (state.value.checking || download?.isActive == true) return
        val channel = state.value.channel
        state.update { it.copy(checking = true) }
        checking = scope.launch {
            val release = try {
                withContext(Dispatchers.IO) { parseRelease(channel, fetch(channel)) }
            } catch (e: IOException) {
                return@launch fail(e, asked)
            } catch (e: JSONException) {
                return@launch fail(e, asked)
            }
            prefs.edit { putLong(CHECKED, System.currentTimeMillis()) }
            val found = release.takeIf { it.code > installed.longVersionCode }
            state.update { it.copy(checking = false, found = found, shown = asked && found != null) }
            if (asked && found == null) transfers.notice("已是最新版本")
        }
    }

    private fun fail(e: Exception, asked: Boolean) {
        Journal.w("检查更新失败", e)
        state.update { it.copy(checking = false) }
        if (asked) transfers.notice("检查更新失败，请确认能访问 GitHub")
    }

    private fun connect(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = TIMEOUT_MILLIS
        readTimeout = TIMEOUT_MILLIS
    }

    private fun fetch(channel: Channel) = connect("${channel.base}/$MANIFEST").inputStream.use { it.readBytes().decodeToString() }

    fun show() = state.update { it.copy(shown = true) }

    /** Closes the dialog and stops the download. */
    fun dismiss() {
        download?.cancel()
        state.update { it.copy(shown = false, progress = null) }
    }

    fun install() {
        val release = state.value.found ?: return
        // Replacing the app ends its process and with it the transfer.
        if (transfers.state.value.busy) return transfers.notice("传输结束后才能更新")
        if (download?.isActive == true) return
        state.update { it.copy(progress = 0f) }
        download = scope.launch {
            try {
                withContext(Dispatchers.IO) { deliver(release) }
            } catch (e: IOException) {
                Journal.w("下载更新失败", e)
                state.update { it.copy(progress = null) }
                transfers.notice("下载更新失败")
            }
        }
    }

    private suspend fun deliver(release: Release) {
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(app.packageName)
        params.setSize(release.size)
        val id = installer.createSession(params)
        var committed = false
        try {
            installer.openSession(id).use { session ->
                connect(release.url).inputStream.use { input ->
                    session.openWrite("base.apk", 0, release.size).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var written = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            written += count
                            state.update { it.copy(progress = written.toFloat() / release.size) }
                        }
                        session.fsync(output)
                    }
                }
                currentCoroutineContext().ensureActive()
                val result = PendingIntent.getBroadcast(app, id, Intent(app, InstallResult::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                session.commit(result.intentSender)
                committed = true
            }
        } finally {
            if (!committed) installer.abandonSession(id)
        }
    }

    internal fun report(result: Intent) {
        val status = result.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmation = result.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            return state.update { it.copy(shown = false, progress = null, confirmation = confirmation) }
        }
        state.update { it.copy(shown = false, progress = null) }
        if (status == PackageInstaller.STATUS_SUCCESS || status == PackageInstaller.STATUS_FAILURE_ABORTED) return
        Journal.w("安装更新失败 $status ${result.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
        transfers.notice(if (status == PackageInstaller.STATUS_FAILURE_CONFLICT) "安装失败，当前安装包的签名与官方版本不同" else "安装更新失败")
    }

    fun confirmed() = state.update { it.copy(confirmation = null) }
}

/** Hears from the system installer. */
class InstallResult : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = (context.applicationContext as Hymony).updates.report(intent)
}
