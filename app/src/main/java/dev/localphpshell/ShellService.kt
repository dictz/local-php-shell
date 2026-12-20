package dev.localphpshell

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.io.File
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit

class ShellService : Service() {

    private var phpProcess: Process? = null
    private var workerThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val rootDir = intent?.getStringExtra(EXTRA_ROOT_DIR)
            ?: prefs.getString(KEY_ROOT_DIR, null)

        if (rootDir.isNullOrBlank()) {
            sendError("Корневая папка не выбрана")
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(NOTIFICATION_ID, buildNotification("Запуск PHP…", null))
        restartServer(rootDir)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopPhpProcess()
        super.onDestroy()
    }

    private fun restartServer(rootDirPath: String) {
        stopPhpProcess()
        workerThread = Thread {
            try {
                val rootDir = File(rootDirPath).canonicalFile
                if (!rootDir.isDirectory) {
                    sendError("Папка не найдена: $rootDirPath")
                    return@Thread
                }

                val cfg = loadOrCreateConfig(rootDir)
                val docRoot = resolveDocRoot(rootDir, cfg.dir)
                    ?: run {
                        sendError("Недопустимый параметр dir в app.ini: ${cfg.dir}")
                        return@Thread
                    }
                if (!docRoot.isDirectory) {
                    sendError("Не найдена папка проекта: ${docRoot.absolutePath}")
                    return@Thread
                }

                val entryFile = File(docRoot, cfg.entry)
                if (!entryFile.isFile) {
                    sendError("Не найден стартовый файл: ${entryFile.absolutePath}")
                    return@Thread
                }

                val port = if (cfg.port in 1..65535) cfg.port else findFreePort()
                val bindHost = if (cfg.lan) "0.0.0.0" else "127.0.0.1"
                val phpBin = File(applicationInfo.nativeLibraryDir, "libphp.so")
                if (!phpBin.exists()) {
                    sendError("Не найден бинарник ${phpBin.absolutePath}")
                    return@Thread
                }

                val iniFile = preparePhpIni(rootDir)
                val routerFile = prepareRouterScript()

                val cmd = mutableListOf(
                    phpBin.absolutePath,
                    "-c", iniFile.absolutePath,
                    "-S", "$bindHost:$port",
                    "-t", docRoot.absolutePath,
                    routerFile.absolutePath
                )

                val proc = ProcessBuilder(cmd)
                    .directory(docRoot)
                    .redirectErrorStream(true)
                    .start()
                phpProcess = proc

                if (!waitForPort(port, 5000)) {
                    val out = runCatching {
                        proc.inputStream.bufferedReader().readText().takeLast(800)
                    }.getOrDefault("")
                    stopPhpProcess()
                    sendError("PHP не запустился на порту $port\n$out")
                    return@Thread
                }

                val localUrl = "http://127.0.0.1:$port/${cfg.entry.trimStart('/')}"
                val lanUrl = if (cfg.lan) {
                    findLanIpv4()?.let { ip -> "http://$ip:$port/${cfg.entry.trimStart('/')}" }
                } else {
                    null
                }
                val manager = getSystemService(NotificationManager::class.java)
                manager.notify(
                    NOTIFICATION_ID,
                    buildNotification(rootDir.name, lanUrl ?: localUrl)
                )

                sendBroadcast(Intent(ACTION_SERVER_READY).apply {
                    setPackage(packageName)
                    putExtra(EXTRA_PORT, port)
                    putExtra(EXTRA_URL, localUrl)
                    putExtra(EXTRA_TITLE, cfg.title)
                    putExtra(EXTRA_FULLSCREEN, cfg.fullscreen)
                })
            } catch (e: Exception) {
                sendError("Ошибка запуска: ${e.message}")
            }
        }.apply { start() }
    }

    private fun stopPhpProcess() {
        val proc = phpProcess
        phpProcess = null
        if (proc != null) {
            proc.destroy()
            if (!proc.waitFor(1, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
            }
        }
        workerThread?.interrupt()
        workerThread = null
    }

    private fun loadOrCreateConfig(rootDir: File): AppConfig {
        val ini = File(rootDir, "app.ini")
        if (!ini.exists()) {
            ini.writeText(
                "[app]\n" +
                "dir = myapp\n" +
                "entry = app.php\n" +
                "lan = false\n" +
                "port = 8080\n" +
                "title = MyApp\n" +
                "fullscreen = false\n" +
                "theme = auto\n" +
                "allow_external_links = false\n"
            )
        }
        val map = mutableMapOf<String, String>()
        ini.readLines().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";") || line.startsWith("[")) {
                return@forEach
            }
            val eq = line.indexOf('=')
            if (eq > 0) {
                val key = line.substring(0, eq).trim().lowercase()
                val value = line.substring(eq + 1).trim().trim('"')
                map[key] = value
            }
        }
        return AppConfig(
            dir = map["dir"].orEmpty().ifBlank { "myapp" },
            entry = map["entry"].orEmpty().ifBlank { "app.php" },
            lan = map["lan"].equals("true", ignoreCase = true) || map["lan"] == "1",
            port = map["port"]?.toIntOrNull() ?: 8080,
            title = map["title"].orEmpty().ifBlank { "MyApp" },
            fullscreen = map["fullscreen"].equals("true", ignoreCase = true) || map["fullscreen"] == "1"
        )
    }

    private fun resolveDocRoot(rootDir: File, dirValue: String): File? {
        if (dirValue.startsWith("/") || dirValue.contains("..")) return null
        val target = if (dirValue == ".") rootDir else File(rootDir, dirValue).canonicalFile
        return if (target == rootDir || target.path.startsWith(rootDir.path + File.separator)) {
            target
        } else {
            null
        }
    }

    private fun preparePhpIni(rootDir: File): File {
        val custom = File(rootDir, "php.ini")
        if (custom.isFile) return custom
        val tmpDir = File(cacheDir, "php_tmp").apply { mkdirs() }
        val template = assets.open("php.ini").bufferedReader().use { it.readText() }
        val out = File(filesDir, "php.ini")
        out.writeText(template.replace("__TMP_DIR__", tmpDir.absolutePath))
        return out
    }

    private fun prepareRouterScript(): File {
        val out = File(filesDir, "router.php")
        assets.open("router.php").use { input ->
            out.outputStream().use { output -> input.copyTo(output) }
        }
        return out
    }

    private fun findFreePort(): Int = ServerSocket(0).use { it.localPort }

    private fun waitForPort(port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress("127.0.0.1", port), 150)
                    return true
                }
            } catch (_: Exception) {
                Thread.sleep(100)
            }
        }
        return false
    }

    private fun findLanIpv4(): String? {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (nif in interfaces) {
            if (!nif.isUp || nif.isLoopback) continue
            for (addr in nif.inetAddresses) {
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    return addr.hostAddress
                }
            }
        }
        return null
    }

    private fun sendError(message: String) {
        sendBroadcast(Intent(ACTION_SERVER_ERROR).apply {
            setPackage(packageName)
            putExtra(EXTRA_ERROR, message)
        })
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Local PHP Server",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, subtitle: String?): Notification {
        val pickIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_PICK_FOLDER, true)
        }
        val pickPending = PendingIntent.getActivity(
            this,
            1,
            pickIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val restartIntent = Intent(this, ShellService::class.java).apply {
            action = ACTION_START
        }
        val restartPending = PendingIntent.getService(
            this,
            2,
            restartIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentTitle(title)
            .setContentText(subtitle ?: "Локальный сервер активен")
            .setOngoing(true)
            .addAction(0, "Сменить папку", pickPending)
            .addAction(0, "Перезапустить", restartPending)
            .build()
    }

    private data class AppConfig(
        val dir: String,
        val entry: String,
        val lan: Boolean,
        val port: Int,
        val title: String,
        val fullscreen: Boolean
    )

    companion object {
        const val PREFS_NAME = "local_php_shell_prefs"
        const val KEY_ROOT_DIR = "root_dir"
        const val CHANNEL_ID = "local_php_shell_channel"
        const val NOTIFICATION_ID = 101

        const val ACTION_START = "dev.localphpshell.START"
        const val ACTION_SERVER_READY = "dev.localphpshell.SERVER_READY"
        const val ACTION_SERVER_ERROR = "dev.localphpshell.SERVER_ERROR"

        const val EXTRA_ROOT_DIR = "root_dir"
        const val EXTRA_PORT = "port"
        const val EXTRA_URL = "url"
        const val EXTRA_TITLE = "title"
        const val EXTRA_FULLSCREEN = "fullscreen"
        const val EXTRA_ERROR = "error"
    }
}
