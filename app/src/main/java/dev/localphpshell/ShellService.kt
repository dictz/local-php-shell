package dev.localphpshell

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.io.File
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ShellService : Service() {

    companion object {
        const val ACTION_START = "dev.localphpshell.action.START"
        const val ACTION_RESTART = "dev.localphpshell.action.RESTART"
        const val ACTION_STOP = "dev.localphpshell.action.STOP"

        const val ACTION_SERVER_READY = "dev.localphpshell.action.SERVER_READY"
        const val ACTION_SERVER_ERROR = "dev.localphpshell.action.SERVER_ERROR"
        const val ACTION_STATUS = ACTION_SERVER_READY

        const val EXTRA_ROOT_DIR = "root_dir"
        const val EXTRA_URL = "url"
        const val EXTRA_PORT = "port"
        const val EXTRA_TITLE = "title"
        const val EXTRA_FULLSCREEN = "fullscreen"
        const val EXTRA_THEME = "theme"
        const val EXTRA_ALLOW_EXTERNAL = "allow_external"
        const val EXTRA_ERROR = "error"

        const val PREFS_NAME = "local_php_shell"
        const val KEY_ROOT_DIR = "root_dir"

        private const val CHANNEL_ID = "local_php_shell_channel"
        private const val NOTIFICATION_ID = 1001
    }

    private val executor = Executors.newSingleThreadExecutor()
    @Volatile
    private var phpProcess: Process? = null
    @Volatile
    private var currentConfig: AppConfig? = null
    @Volatile
    private var activeRootPath: String? = null
    @Volatile
    private var activePort: Int = 0
    @Volatile
    private var activeEntry: String = "app.php"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val incomingRoot = intent?.getStringExtra(EXTRA_ROOT_DIR)?.takeIf { it.isNotBlank() }
        if (incomingRoot != null) {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ROOT_DIR, incomingRoot)
                .apply()
        }

        val action = intent?.action ?: ACTION_START
        when (action) {
            ACTION_STOP -> {
                stopPhp()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val targetRoot = incomingRoot
                    ?: getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_ROOT_DIR, null)
                val running = phpProcess
                val cfg = currentConfig
                if (running != null && running.isAlive && cfg != null && targetRoot == activeRootPath && activePort > 0) {
                    emitReady(activePort, activeEntry, cfg)
                    return START_STICKY
                }
                startForeground(NOTIFICATION_ID, buildNotification("Запуск локального PHP-сервера...", null))
                executor.execute { restartServer() }
            }
            ACTION_RESTART -> {
                startForeground(NOTIFICATION_ID, buildNotification("Перезапуск локального PHP-сервера...", null))
                executor.execute { restartServer() }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopPhp()
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun restartServer() {
        stopPhp()

        val rootPath = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ROOT_DIR, null)
        if (rootPath.isNullOrBlank()) {
            sendError("Корневая папка не выбрана.", null)
            return
        }

        val rootDir = File(rootPath)
        if (!rootDir.exists() || !rootDir.isDirectory) {
            sendError("Папка не найдена: $rootPath", null)
            return
        }

        val appIni = File(rootDir, "app.ini")
        if (!appIni.exists()) {
            appIni.writeText(defaultAppIni())
        }

        val config = parseAppIni(appIni)
        currentConfig = config

        val docRoot = resolveDocRoot(rootDir, config.dir)
        if (docRoot == null || !docRoot.exists() || !docRoot.isDirectory) {
            sendError("Не найдена папка проекта '${config.dir}' внутри $rootPath", rootDir)
            return
        }

        val entryFile = File(docRoot, config.entry)
        if (!entryFile.exists() || !entryFile.isFile) {
            sendError("Не найден стартовый файл '${config.entry}' в ${docRoot.absolutePath}", rootDir)
            return
        }

        val port = if (config.port in 1..65535) config.port else findFreePort()
        val bindHost = if (config.lan) "0.0.0.0" else "127.0.0.1"

        val phpBin = File(applicationInfo.nativeLibraryDir, "libphp.so")
        if (!phpBin.exists()) {
            sendError("Не найден встроенный бинарник PHP: ${phpBin.absolutePath}", rootDir)
            return
        }

        val tmpDir = File(cacheDir, "php_tmp").apply { mkdirs() }
        val userPhpIni = ensureUserPhpIni(rootDir, tmpDir)
        val routerFile = prepareRouterScript()

        val command = mutableListOf(
            phpBin.absolutePath,
            "-n",
            "-c", userPhpIni.absolutePath,
            "-d", "opcache.enable=0",
            "-d", "opcache.enable_cli=0",
            "-d", "opcache.file_cache_only=0",
            "-d", "opcache.lockfile_path=${tmpDir.absolutePath}",
            "-d", "sys_temp_dir=${tmpDir.absolutePath}",
            "-d", "upload_tmp_dir=${tmpDir.absolutePath}",
            "-d", "session.save_path=${tmpDir.absolutePath}",
            "-S", "$bindHost:$port",
            "-t", docRoot.absolutePath
        )
        if (config.dir == "." && routerFile != null) {
            command.add(routerFile.absolutePath)
        }

        val logFile = File(rootDir, "php_server.log")
        val process = try {
            ProcessBuilder(command)
                .directory(docRoot)
                .apply {
                    environment()["TMPDIR"] = tmpDir.absolutePath
                    environment()["TEMP"] = tmpDir.absolutePath
                    environment()["TMP"] = tmpDir.absolutePath
                }
                .redirectErrorStream(true)
                .redirectOutput(logFile)
                .start()
        } catch (e: Exception) {
            sendError("Ошибка запуска PHP: ${e.message}", rootDir)
            return
        }

        phpProcess = process

        val cleanEntry = config.entry.trimStart('/')
        val probe = waitForHttp("127.0.0.1", port, cleanEntry, 6000L, process)
        if (!probe.ok) {
            val tail = if (logFile.exists()) {
                logFile.readLines().takeLast(15).joinToString("\n")
            } else {
                ""
            }
            val procState = if (process.isAlive) {
                "alive=true"
            } else {
                "alive=false exit=${runCatching { process.exitValue() }.getOrNull()}"
            }
            sendError("Не запустился PHP на порту $port ($procState, ${probe.detail})\n$tail".trim(), rootDir)
            return
        }

        activeRootPath = rootPath
        activePort = port
        activeEntry = cleanEntry

        val lanUrl = if (config.lan) {
            findLocalIpv4()?.let { ip -> "http://$ip:$port/$cleanEntry" }
        } else {
            null
        }

        val subtitle = lanUrl ?: rootDir.absolutePath
        updateNotification(buildNotification(subtitle, lanUrl))
        emitReady(port, cleanEntry, config)
    }

    private fun emitReady(port: Int, cleanEntry: String, config: AppConfig) {
        val localUrl = "http://127.0.0.1:$port/$cleanEntry"
        sendBroadcast(
            Intent(ACTION_SERVER_READY).apply {
                setPackage(packageName)
                putExtra(EXTRA_URL, localUrl)
                putExtra(EXTRA_PORT, port)
                putExtra("entry", cleanEntry)
                putExtra(EXTRA_TITLE, config.title)
                putExtra(EXTRA_FULLSCREEN, config.fullscreen)
                putExtra(EXTRA_THEME, config.theme)
                putExtra(EXTRA_ALLOW_EXTERNAL, config.allowExternalLinks)
            }
        )
    }

    private fun ensureUserPhpIni(rootDir: File, tmpDir: File): File {
        val targetIni = File(rootDir, "php.ini")
        if (!targetIni.exists()) {
            val rawTemplate = try {
                assets.open("php.ini").bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (_: Exception) {
                defaultPhpIniTemplate()
            }
            val rendered = rawTemplate.replace("__TMP_DIR__", tmpDir.absolutePath)
            targetIni.writeText(rendered, Charsets.UTF_8)
        }
        return targetIni
    }

    private fun prepareRouterScript(): File? {
        return try {
            val out = File(filesDir, "router.php")
            assets.open("router.php").use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
            out
        } catch (_: Exception) {
            null
        }
    }

    private fun stopPhp() {
        activeRootPath = null
        activePort = 0
        val proc = phpProcess ?: return
        phpProcess = null
        try {
            proc.destroy()
            if (!proc.waitFor(1, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
            }
        } catch (_: Exception) {
        }
    }

    private fun waitForHttp(
        host: String,
        port: Int,
        entry: String,
        timeoutMs: Long,
        process: Process
    ): ProbeResult {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastDetail = "timeout"
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive) {
                return ProbeResult(false, "process_exited")
            }
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), 250)
                    socket.soTimeout = 1000
                    val req = "GET /$entry HTTP/1.1\r\nHost: $host:$port\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
                    socket.getOutputStream().flush()
                    val statusLine = socket.getInputStream().bufferedReader(Charsets.US_ASCII).readLine()
                    if (!statusLine.isNullOrEmpty() && process.isAlive) {
                        return ProbeResult(true, statusLine)
                    }
                    lastDetail = "empty_response"
                }
            } catch (e: Exception) {
                lastDetail = "${e.javaClass.simpleName}: ${e.message}"
                Thread.sleep(100)
            }
        }
        return ProbeResult(false, lastDetail)
    }

    private fun findFreePort(): Int {
        java.net.ServerSocket(0).use { return it.localPort }
    }

    private fun resolveDocRoot(rootDir: File, dirValue: String): File? {
        val trimmed = dirValue.trim().ifEmpty { "myapp" }
        if (trimmed == ".") return rootDir
        if (trimmed.startsWith("/") || trimmed.contains("..")) return null
        val rootCanonical = rootDir.canonicalFile
        val targetCanonical = File(rootCanonical, trimmed).canonicalFile
        return if (targetCanonical.path.startsWith(rootCanonical.path)) targetCanonical else null
    }

    private fun parseAppIni(file: File): AppConfig {
        val map = mutableMapOf<String, String>()
        file.forEachLine(Charsets.UTF_8) { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";") || line.startsWith("[")) {
                return@forEachLine
            }
            val eq = line.indexOf('=')
            if (eq > 0) {
                val key = line.substring(0, eq).trim().lowercase()
                val value = line.substring(eq + 1).trim().trim('"')
                map[key] = value
            }
        }
        return AppConfig(
            dir = map["dir"] ?: "myapp",
            entry = map["entry"] ?: "app.php",
            lan = map["lan"].equals("true", ignoreCase = true) || map["lan"] == "1",
            port = map["port"]?.toIntOrNull() ?: 8080,
            title = map["title"]?.ifEmpty { "MyApp" } ?: "MyApp",
            fullscreen = map["fullscreen"].equals("true", ignoreCase = true) || map["fullscreen"] == "1",
            theme = map["theme"] ?: "auto",
            allowExternalLinks = map["allow_external_links"].equals("true", ignoreCase = true)
        )
    }

    private fun defaultAppIni(): String = """
        [app]
        dir = myapp
        entry = app.php
        lan = false
        port = 8080
        title = MyApp
        fullscreen = false
        theme = auto
        allow_external_links = false
    """.trimIndent() + "\n"

    private fun defaultPhpIniTemplate(): String = """
        [PHP]
        memory_limit = 256M
        post_max_size = 64M
        upload_max_filesize = 64M
        sys_temp_dir = "__TMP_DIR__"
        upload_tmp_dir = "__TMP_DIR__"
        error_log = "__TMP_DIR__/php_errors.log"
        log_errors = On
        display_errors = Off

        [Date]
        date.timezone = Europe/Moscow

        [Session]
        session.save_handler = files
        session.save_path = "__TMP_DIR__"

        [opcache]
        opcache.enable = 0
        opcache.enable_cli = 0
        opcache.lockfile_path = "__TMP_DIR__"
    """.trimIndent() + "\n"

    private fun findLocalIpv4(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun sendError(message: String, rootDir: File?) {
        if (rootDir != null && rootDir.exists() && rootDir.isDirectory) {
            try {
                File(rootDir, "last_error.txt").writeText(message + "\n", Charsets.UTF_8)
            } catch (_: Exception) {
            }
        }
        val shortLine = message.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .lastOrNull()
            ?: message
        updateNotification(buildNotification(shortLine, null))
        sendBroadcast(
            Intent(ACTION_SERVER_ERROR).apply {
                setPackage(packageName)
                putExtra(EXTRA_ERROR, message)
            }
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Локальный PHP-сервер",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String, lanUrl: String?): Notification {
        val pickIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("pick_folder", true)
        }
        val pickPending = PendingIntent.getActivity(
            this,
            1,
            pickIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val restartIntent = Intent(this, ShellService::class.java).apply {
            action = ACTION_RESTART
        }
        val restartPending = PendingIntent.getService(
            this,
            2,
            restartIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = if (lanUrl != null) "Wi-Fi: $lanUrl" else text
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentTitle(currentConfig?.title ?: "Local PHP Shell")
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_compass, "Сменить папку", pickPending)
            .addAction(android.R.drawable.ic_popup_sync, "Перезапустить", restartPending)
            .build()
    }

    private fun updateNotification(notification: Notification) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
    }

    private data class ProbeResult(val ok: Boolean, val detail: String)

    private data class AppConfig(
        val dir: String,
        val entry: String,
        val lan: Boolean,
        val port: Int,
        val title: String,
        val fullscreen: Boolean,
        val theme: String,
        val allowExternalLinks: Boolean
    )
}
