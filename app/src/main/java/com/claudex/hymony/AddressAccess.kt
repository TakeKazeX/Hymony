package com.claudex.hymony

import android.content.ComponentName
import android.content.Context
import androidx.core.content.edit
import android.content.ServiceConnection
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.IBinder
import com.claudex.hymony.p2p.P2pLink
import kotlinx.coroutines.*
import rikka.shizuku.Shizuku
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

private const val ADDRESS = "/sys/class/net/p2p0/address"

class AddressReader : IAddressReader.Stub() {
    override fun destroy(): Unit = exitProcess(0)
    override fun readAddress(group: String): String = try {
        val process = ProcessBuilder("/system/bin/dumpsys", "-t", "3", "wifip2p").start()
        try {
            process.inputStream.bufferedReader().useLines { lines -> ownerAddress(lines, group) }
        } finally {
            process.destroy()
        }
    } catch (e: IOException) {
        throw IllegalStateException(e.message, e)
    }
}

internal fun ownerAddress(lines: Sequence<String>, group: String): String {
    val iterator = lines.iterator()
    for (line in iterator) {
        if (group.isEmpty() && line.isNotBlank() && !line.contains("Permission Denial")) return "ready"
        if (line.trim() != "mGroup network: $group") continue
        if (!iterator.hasNext() || iterator.next().trim() != "isGO: true") break
        if (!iterator.hasNext() || !iterator.next().trim().startsWith("GO:")) break
        if (iterator.hasNext()) return iterator.next().trim().substringAfter("deviceAddress: ", "")
    }
    return ""
}

enum class Access(val label: String) { SYSTEM("不使用"), SHIZUKU("Shizuku"), ROOT("Root") }

class AddressAccess(private val context: Context) {
    private val prefs = context.getSharedPreferences("direct", Context.MODE_PRIVATE)
    var mode: Access = Access.valueOf(prefs.getString("mode", Access.SYSTEM.name)!!)
        set(value) {
            field = value
            prefs.edit { putString("mode", value.name) }
        }

    suspend fun read(group: String = ""): String {
        val interactive = group.isEmpty()
        val value = when (mode) {
            Access.SYSTEM -> withContext(Dispatchers.IO) {
                try { File(ADDRESS).readText().trim() }
                catch (_: IOException) { throw IOException("无法自动获取直连地址，请在设置中选择 Shizuku 或 Root") }
            }
            Access.ROOT -> withContext(Dispatchers.IO) {
                val process = ProcessBuilder("su", "-c", "cat $ADDRESS").start()
                try {
                    if (!process.waitFor(if (interactive) 25L else 6L, TimeUnit.SECONDS))
                        throw IOException("Root 授权超时")
                    if (process.exitValue() != 0) throw IOException("请检查 Root 授权和 WLAN 状态")
                    process.inputStream.bufferedReader().use { it.readLine() }
                } finally {
                    process.destroy()
                }
            }
            Access.SHIZUKU -> {
                check(Shizuku.pingBinder()) { "请先启动 Shizuku" }
                if (Shizuku.checkSelfPermission() != PERMISSION_GRANTED) {
                    check(interactive) { "请先授权 Shizuku" }
                    requestPermission()
                }
                val address = readService(group)
                if (interactive && address == "ready") return address
                address
            }
        }
        if (!P2pLink.valid(value)) throw IOException("直连地址无效，请打开 WLAN 后重试")
        return value!!
    }

    /** Whether [assign] is allowed to work. */
    val assignable get() = mode == Access.ROOT

    /** Adds the address a group owner expects this device to use, which only Root can do. Blocks. */
    fun assign(link: String, address: String): Boolean {
        if (!assignable) return false
        val process = ProcessBuilder("su", "-c", "ip addr replace $address/24 dev $link")
            .redirectErrorStream(true).start()
        try {
            if (!process.waitFor(6, TimeUnit.SECONDS)) throw IOException("Root 授权超时")
            if (process.exitValue() != 0) throw IOException(process.inputStream.bufferedReader().use { it.readText().trim() })
            return true
        } finally {
            process.destroy()
        }
    }

    private suspend fun requestPermission() {
        val reply = CompletableDeferred<Boolean>()
        val listener = Shizuku.OnRequestPermissionResultListener { code, result ->
            if (code == 31) reply.complete(result == PERMISSION_GRANTED)
        }
        Shizuku.addRequestPermissionResultListener(listener)
        try {
            Shizuku.requestPermission(31)
            check(withTimeoutOrNull(30000) { reply.await() } == true) { "未获得 Shizuku 授权" }
        } finally {
            Shizuku.removeRequestPermissionResultListener(listener)
        }
    }

    private suspend fun readService(group: String): String {
        val args = Shizuku.UserServiceArgs(ComponentName(context, AddressReader::class.java))
            .daemon(false).processNameSuffix("address").version(1)
        val binder = CompletableDeferred<IBinder>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) { binder.complete(service) }
            override fun onServiceDisconnected(name: ComponentName) {
                binder.completeExceptionally(IOException("Shizuku 已断开"))
            }
        }
        Shizuku.bindUserService(args, connection)
        try {
            val service = withTimeoutOrNull(6000) { binder.await() } ?: throw IOException("连接 Shizuku 超时")
            return withContext(Dispatchers.IO) { IAddressReader.Stub.asInterface(service).readAddress(group) }
        } finally {
            if (Shizuku.pingBinder()) Shizuku.unbindUserService(args, connection, true)
        }
    }
}
