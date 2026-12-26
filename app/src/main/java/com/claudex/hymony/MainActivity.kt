package com.claudex.hymony

import android.Manifest.permission.*
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build.VERSION.SDK_INT
import android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

class MainActivity : ComponentActivity() {
    private val session get() = (application as Hymony).transfers
    private val updates get() = (application as Hymony).updates
    internal var functionRequest by mutableStateOf<Intent?>(null)
    /** The device tapped before any file was chosen. */
    private var target: String? = null
    private val permission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        session.refresh()
        if (!session.granted() && Transfers.permissions.none(::shouldShowRequestPermissionRationale))
            open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }
    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        session.choose(it, target)
        target = null
    }

    private val gallery = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) {
        session.choose(it, target)
        target = null
    }

    private val folder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        if (it != null) session.chooseFolder(it, target)
        target = null
    }

    private val media = if (SDK_INT >= UPSIDE_DOWN_CAKE)
        arrayOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, READ_MEDIA_VISUAL_USER_SELECTED)
    else arrayOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO)
    private val albums = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        // With access to selected photos only, the albums hold just those.
        if (it.containsValue(true)) session.openAlbums() else session.notice("需要照片和视频权限才能按相册分享")
    }

    fun choose(album: Album) {
        session.choose(album, target)
        target = null
    }

    fun pick(source: Source, peer: String? = null) {
        target = peer
        when (source) {
            Source.MEDIA -> gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
            Source.FILES -> picker.launch(arrayOf("*/*"))
            Source.FOLDER -> folder.launch(null)
            Source.ALBUM -> {
                val granted = checkSelfPermission(READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
                if (granted) session.openAlbums() else albums.launch(media)
            }
        }
    }

    fun setAudience(audience: Audience) {
        session.select(audience)
        if (audience != Audience.NOBODY && !session.granted()) resolve(Blocker.PERMISSION)
    }

    fun resolve(blocker: Blocker) = when (blocker) {
        Blocker.PERMISSION -> permission.launch(Transfers.permissions + POST_NOTIFICATIONS)
        Blocker.BLUETOOTH -> open(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        Blocker.WIFI -> open(Intent(Settings.Panel.ACTION_WIFI))
    }

    fun open(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            session.notice("没有可以打开它的应用")
        }
    }

    fun openDownloads() = open(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))

    /** HyperOS answers with its own page for the battery use of the app. */
    @SuppressLint("BatteryLife")
    fun openBattery() = open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", packageName, null)))

    /** The page of HyperOS with the apps that may start by themselves; other systems have no such limit. */
    val autostart: Intent? get() = Intent().setComponent(ComponentName("com.miui.securitycenter",
        "com.miui.permcenter.autostart.AutoStartManagementActivity"))
        .takeIf { packageManager.resolveActivity(it, 0) != null }

    fun openVisibleChannel() = open(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName).putExtra(Settings.EXTRA_CHANNEL_ID, VISIBLE))

    private fun share(intent: Intent) {
        if (intent.component?.className == FUNCTION_ACTIVITY) {
            functionRequest = intent
            return
        }
        val files = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> return
        }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        when {
            files.isNotEmpty() -> session.choose(files)
            !text.isNullOrBlank() -> session.choose(text)
            else -> session.notice("没有可以分享的内容")
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        share(intent)
    }

    override fun onStart() {
        super.onStart()
        session.enter()
        updates.enter()
    }

    override fun onStop() {
        session.leave()
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        session.hideTasks()
        if (savedInstanceState == null) share(intent)
        setContent {
            MiuixTheme(remember { ThemeController() }) {
                App(session, updates, this@MainActivity)
            }
        }
    }
}
