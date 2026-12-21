package dev.localphpshell

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class AppConfig(
    val dir: String = "myapp",
    val entry: String = "app.php",
    val lan: Boolean = false,
    val port: Int = 8080,
    val title: String = "MyApp",
    val fullscreen: Boolean = false,
    val allowExternalLinks: Boolean = true
)

class ShellService : Service() {

    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var phpProcess: Process? = null

    @Volatile
    private var currentPort: Int = 0

    @Volatile
    private var currentRootPath: String? = null

    @Volatile
    private var currentEntry: String = "app.php"

    @Volatile
    private var currentTitle: String = "MyApp"

    @Volatile
    private var currentFullscreen: Boolean = false

    @Volatile
    private var currentAllowExternalLinks: Boolean = true

    @Volatile
    private var currentLanEnabled: Boolean = false

    @Volatile
    private var isStopping: Boolean = false

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        when (action) {
            ACTION_EXIT -> {
                shutdownAndExit()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_WAKELOCK -> {
                toggleWakeLock()
                updateNotification(currentTitle)
                return START_STICKY
            }
            ACTION_REPOST_NOTIFICATION -> {
                if (!isStopping) {
                    updateNotification(currentTitle)
                }
                return START_STICKY
            }
            ACTION_STOP -> {
                isStopping = true
                stopPhpProcess()
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESTART, ACTION_START -> {
                isStopping = false
                val incomingRoot = intent?.getStringExtra(EXTRA_ROOT_DIR)?.takeIf { it.isNotBlank() }
                if (incomingRoot != null) {
                    saveRootPath(this, incomingRoot)
                }
                val rootPath = incomingRoot ?: getSavedRootPath(this)
                if (rootPath.isNullOrBlank()) {
                    startForegroundCompat(buildNotification("MyApp"))
                    sendError(null, "Root folder is not selected.")
                    return START_NOT_STICKY
                }
                currentTitle = readQuickTitle(File(rootPath))
                startForegroundCompat(buildNotification(currentTitle))

                val forceRestart = (action == ACTION_RESTART)
                val existing = phpProcess
                if (!forceRestart && existing != null && existing.isAlive &&
                    currentRootPath == rootPath && currentPort > 0
                ) {
                    updateNotification(currentTitle)
                    sendReady(
                        currentPort,
                        currentEntry,
                        currentTitle,
                        currentFullscreen,
                        currentAllowExternalLinks
                    )
                    return START_STICKY
                }
                executor.execute { startServer(rootPath) }
                return START_STICKY
            }
            else -> return START_STICKY
        }
    }

    override fun onDestroy() {
        isStopping = true
        stopPhpProcess()
        releaseWakeLock()
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun startServer(rootPath: String) {
        stopPhpProcess()
        val rootDir = File(rootPath)
        if (!rootDir.exists() || !rootDir.isDirectory) {
            sendError(null, "Folder not found: $rootPath")
            return
        }

        val appIni = File(rootDir, "app.ini")
        if (!appIni.exists()) {
            runCatching { appIni.writeText(defaultAppIni(), Charsets.UTF_8) }
        }

        val config = parseAppIni(appIni)
        currentTitle = config.title
        currentFullscreen = config.fullscreen
        currentAllowExternalLinks = config.allowExternalLinks
        currentLanEnabled = config.lan
        if (isWakeLockHeld()) {
            if (config.lan) {
                acquireWifiLock()
            } else {
                releaseWifiLock()
            }
        }
        updateNotification(currentTitle)

        val docRoot = resolveDocRoot(rootDir, config.dir)
        if (docRoot == null || !docRoot.exists() || !docRoot.isDirectory) {
            sendError(rootDir, "Project folder '${config.dir}' not found inside $rootPath")
            return
        }

        val cleanEntry = config.entry.trim().trimStart('/').ifEmpty { "app.php" }
        val entryPathOnly = cleanEntry.substringBefore('?').substringBefore('#').ifEmpty { "app.php" }
        val entryFile = File(docRoot, entryPathOnly)
        if (!entryFile.exists()) {
            sendError(rootDir, "Entry file '$entryPathOnly' not found in ${docRoot.absolutePath}")
            return
        }

        val phpBin = File(applicationInfo.nativeLibraryDir, "libphp.so")
        if (!phpBin.exists()) {
            sendError(rootDir, "PHP binary not found: ${phpBin.absolutePath}")
            return
        }
        if (!phpBin.canExecute()) {
            phpBin.setExecutable(true, false)
        }

        val tmpDir = File(cacheDir, "php_tmp").apply { mkdirs() }
        val userPhpIni = ensureUserPhpIni(rootDir, tmpDir)
        val routerFile = ensureRouterFile()
        val port = pickPort(config.port)
        val bindHost = if (config.lan) "0.0.0.0" else "127.0.0.1"
        val logFile = File(rootDir, "php_server.log")
        runCatching { logFile.writeText("", Charsets.UTF_8) }

        val nativeLibDir = applicationInfo.nativeLibraryDir
        val gdLib = File(nativeLibDir, "libphp_gd.so")

        val cmd = mutableListOf(
            phpBin.absolutePath,
            "-n",
            "-c", userPhpIni.absolutePath,
            "-d", "sys_temp_dir=${tmpDir.absolutePath}",
            "-d", "upload_tmp_dir=${tmpDir.absolutePath}",
            "-d", "session.save_path=${tmpDir.absolutePath}",
            "-d", "error_log=${File(tmpDir, "php_errors.log").absolutePath}",
            "-d", "opcache.enable=0",
            "-d", "opcache.enable_cli=0",
            "-d", "opcache.lockfile_path=${tmpDir.absolutePath}"
        )
        if (gdLib.exists()) {
            cmd.addAll(listOf("-d", "extension_dir=$nativeLibDir", "-d", "extension=libphp_gd.so"))
        }
        cmd.addAll(listOf("-S", "$bindHost:$port", "-t", docRoot.absolutePath, routerFile.absolutePath))

        try {
            val pb = ProcessBuilder(cmd)
                .directory(docRoot)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.to(logFile))
            val env = pb.environment()
            env["TMPDIR"] = tmpDir.absolutePath
            env["TEMP"] = tmpDir.absolutePath
            env["TMP"] = tmpDir.absolutePath
            env["LD_LIBRARY_PATH"] = nativeLibDir

            val proc = pb.start()
            phpProcess = proc
            currentPort = port
            currentRootPath = rootPath
            currentEntry = cleanEntry

            val probe = waitForHttp(port, entryPathOnly, proc, 6000L)
            if (!probe.ok) {
                val tail = runCatching {
                    logFile.readLines(Charsets.UTF_8).takeLast(12).joinToString("\n")
                }.getOrDefault("")
                val status = if (proc.isAlive) {
                    "alive=true"
                } else {
                    val code = runCatching { proc.exitValue() }.getOrDefault(-1)
                    "alive=false exit=$code"
                }
                stopPhpProcess()
                val msg = buildString {
                    append("PHP failed to start on port $port ($status, ${probe.reason})")
                    if (tail.isNotBlank()) {
                        append("\n")
                        append(tail)
                    }
                }
                sendError(rootDir, msg)
                return
            }

            runCatching { File(rootDir, "last_error.txt").delete() }
            writeIpInfoFile(rootDir, port, cleanEntry, config.lan)
            updateNotification(currentTitle)
            sendReady(port, cleanEntry, currentTitle, config.fullscreen, config.allowExternalLinks)
        } catch (e: Exception) {
            sendError(rootDir, "Failed to start PHP: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun writeIpInfoFile(rootDir: File, port: Int, entry: String, lan: Boolean) {
        val localUrl = "http://127.0.0.1:$port/$entry"
        val secondLine = if (!lan) {
            "LAN disabled"
        } else {
            val lanIp = findLanIpv4()
            if (lanIp != null) "http://$lanIp:$port/$entry" else "LAN unavailable"
        }
        runCatching {
            File(rootDir, "ip.info").writeText("$localUrl\n$secondLine\n", Charsets.UTF_8)
        }
    }

    private fun ensureUserPhpIni(rootDir: File, tmpDir: File): File {
        val userIni = File(rootDir, "php.ini")
        if (!userIni.exists()) {
            val raw = runCatching {
                assets.open("php.ini").bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.getOrElse { defaultPhpIni() }
            val prepared = raw.replace("__TMP_DIR__", tmpDir.absolutePath)
            runCatching { userIni.writeText(prepared, Charsets.UTF_8) }
        }
        return userIni
    }

    private fun ensureRouterFile(): File {
        val outFile = File(filesDir, "router.php")
        val content = runCatching {
            assets.open("router.php").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrElse { "<?php return false;\n" }
        outFile.writeText(content, Charsets.UTF_8)
        return outFile
    }

    private fun defaultAppIni(): String = """
        [app]
        dir = myapp
        entry = app.php
        lan = false
        port = 8080
        title = MyApp
        fullscreen = false
        allow_external_links = true
    """.trimIndent() + "\n"

    private fun defaultPhpIni(): String = """
        [PHP]
        engine = On
        expose_php = Off
        memory_limit = 256M
        max_execution_time = 60
        upload_max_filesize = 64M
        post_max_size = 64M
        sys_temp_dir = "__TMP_DIR__"
        upload_tmp_dir = "__TMP_DIR__"
        session.save_path = "__TMP_DIR__"
        error_log = "__TMP_DIR__/php_errors.log"
        log_errors = On
        display_errors = On
        [opcache]
        opcache.enable = 0
        opcache.enable_cli = 0
    """.trimIndent() + "\n"

    private fun readQuickTitle(rootDir: File): String {
        val ini = File(rootDir, "app.ini")
        if (!ini.exists()) return "MyApp"
        return parseAppIni(ini).title
    }

    private fun parseAppIni(file: File): AppConfig {
        if (!file.exists()) return AppConfig()
        val map = mutableMapOf<String, String>()
        runCatching {
            file.forEachLine(Charsets.UTF_8) { rawLine ->
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#") || line.startsWith(";") || line.startsWith("[")) {
                    return@forEachLine
                }
                val idx = line.indexOf('=')
                if (idx > 0) {
                    val key = line.substring(0, idx).trim().lowercase()
                    val value = line.substring(idx + 1).trim().trim('"')
                    map[key] = value
                }
            }
        }
        val lanVal = map["lan"]?.lowercase()
        val isLan = lanVal == "true" || lanVal == "1" || lanVal == "yes"
        val portVal = map["port"]?.toIntOrNull()?.takeIf { it in 0..65535 } ?: 8080
        val titleVal = map["title"]?.takeIf { it.isNotBlank() } ?: "MyApp"
        val allowExternal = when (map["allow_external_links"]?.lowercase()) {
            "false", "0", "no" -> false
            else -> true
        }
        return AppConfig(
            dir = map["dir"]?.takeIf { it.isNotBlank() } ?: "myapp",
            entry = map["entry"]?.takeIf { it.isNotBlank() } ?: "app.php",
            lan = isLan,
            port = portVal,
            title = titleVal,
            fullscreen = map["fullscreen"]?.lowercase() in setOf("true", "1", "yes"),
            allowExternalLinks = allowExternal
        )
    }

    private fun resolveDocRoot(rootDir: File, dirSetting: String): File? {
        val cleaned = dirSetting.trim().replace('\\', '/')
        if (cleaned == "." || cleaned.isEmpty()) return rootDir
        if (cleaned.startsWith("/") || cleaned.split("/").any { it == ".." }) return null
        val rootCanonical = rootDir.canonicalFile
        val targetCanonical = File(rootCanonical, cleaned).canonicalFile
        val rootPrefix = rootCanonical.path.trimEnd(File.separatorChar) + File.separator
        return if (targetCanonical.path == rootCanonical.path || targetCanonical.path.startsWith(rootPrefix)) {
            targetCanonical
        } else {
            null
        }
    }

    private fun pickPort(requested: Int): Int {
        if (requested in 1..65535) return requested
        ServerSocket(0).use { return it.localPort }
    }

    private data class ProbeResult(val ok: Boolean, val reason: String)

    private fun waitForHttp(port: Int, entryPath: String, proc: Process, timeoutMs: Long): ProbeResult {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastReason = "timeout"
        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive) {
                return ProbeResult(false, "process_exited")
            }
            try {
                Socket().use { socket ->
                    socket.soTimeout = 1000
                    socket.connect(InetSocketAddress("127.0.0.1", port), 300)
                    val out = socket.getOutputStream()
                    val req = "GET /$entryPath HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
                    out.write(req.toByteArray(Charsets.US_ASCII))
                    out.flush()
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.US_ASCII))
                    val firstLine = reader.readLine()
                    if (!firstLine.isNullOrEmpty() && firstLine.startsWith("HTTP/")) {
                        return ProbeResult(true, "ok")
                    }
                    lastReason = "empty_response"
                }
            } catch (e: Exception) {
                lastReason = "${e.javaClass.simpleName}: ${e.message ?: ""}".trim()
            }
            Thread.sleep(120)
        }
        return ProbeResult(false, lastReason)
    }

    private fun stopPhpProcess() {
        val proc = phpProcess
        phpProcess = null
        currentPort = 0
        if (proc != null) {
            runCatching { proc.destroy() }
            runCatching {
                if (!proc.waitFor(1000, TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly()
                }
            }
        }
    }

    private fun isWakeLockHeld(): Boolean = wakeLock?.isHeld == true

    @SuppressLint("BatteryLife", "WakelockTimeout")
    private fun toggleWakeLock() {
        if (isWakeLockHeld()) {
            releaseWakeLock()
            return
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = wakeLock ?: pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "LocalPhpShell::ServerWakeLock"
        ).apply { setReferenceCounted(false) }
        wakeLock = wl
        runCatching { wl.acquire() }

        if (currentLanEnabled) {
            acquireWifiLock()
        } else {
            releaseWifiLock()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            !pm.isIgnoringBatteryOptimizations(packageName)
        ) {
            runCatching {
                val batteryIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(batteryIntent)
            }
        }
    }

    private fun acquireWifiLock() {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        val wfl = wifiLock ?: wm.createWifiLock(mode, "LocalPhpShell::WifiLock")
            .apply { setReferenceCounted(false) }
        wifiLock = wfl
        runCatching {
            if (!wfl.isHeld) wfl.acquire()
        }
    }

    private fun releaseWifiLock() {
        runCatching {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
        releaseWifiLock()
    }

    private fun shutdownAndExit() {
        isStopping = true
        stopPhpProcess()
        releaseWakeLock()
        sendBroadcast(Intent(ACTION_CLOSE_APP).setPackage(packageName))
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun sendReady(
        port: Int,
        entry: String,
        title: String,
        fullscreen: Boolean,
        allowExternalLinks: Boolean
    ) {
        val intent = Intent(ACTION_SERVER_READY)
            .setPackage(packageName)
            .putExtra(EXTRA_PORT, port)
            .putExtra("entry", entry)
            .putExtra("title", title)
            .putExtra(EXTRA_FULLSCREEN, fullscreen)
            .putExtra(EXTRA_ALLOW_EXTERNAL_LINKS, allowExternalLinks)
        sendBroadcast(intent)
    }

    private fun sendError(rootDir: File?, message: String) {
        if (rootDir != null) {
            runCatching {
                File(rootDir, "last_error.txt").writeText(message + "\n", Charsets.UTF_8)
            }
        }
        updateNotification(currentTitle)
        val intent = Intent(ACTION_SERVER_ERROR)
            .setPackage(packageName)
            .putExtra(EXTRA_ERROR, message)
        sendBroadcast(intent)
    }

    private fun findLanIpv4(): String? {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress
                        if (!ip.isNullOrBlank()) return ip
                    }
                }
            }
            null
        }.getOrNull()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Local PHP Server",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPending = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val exitIntent = Intent(this, ShellService::class.java).setAction(ACTION_EXIT)
        val exitPending = PendingIntent.getService(
            this,
            1,
            exitIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val wlIntent = Intent(this, ShellService::class.java).setAction(ACTION_TOGGLE_WAKELOCK)
        val wlPending = PendingIntent.getService(
            this,
            2,
            wlIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val held = isWakeLockHeld()
        val wlLabel = if (held) "Release wakelock" else "Acquire wakelock"

        val repostIntent = Intent(this, ShellService::class.java).setAction(ACTION_REPOST_NOTIFICATION)
        val deletePending = PendingIntent.getService(
            this,
            3,
            repostIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val displayTitle = title.ifBlank { "MyApp" }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(displayTitle)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentPending)
            .setDeleteIntent(deletePending)
            .addAction(0, "Exit", exitPending)
            .addAction(0, wlLabel, wlPending)

        if (held) {
            builder.setContentText("Wake lock held")
        }

        return builder.build()
    }

    private fun updateNotification(title: String) {
        if (isStopping) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(title))
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val CHANNEL_ID = "local_php_shell_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START = "dev.localphpshell.action.START"
        const val ACTION_RESTART = "dev.localphpshell.action.RESTART"
        const val ACTION_STOP = "dev.localphpshell.action.STOP"
        const val ACTION_EXIT = "dev.localphpshell.action.EXIT"
        const val ACTION_TOGGLE_WAKELOCK = "dev.localphpshell.action.TOGGLE_WAKELOCK"
        const val ACTION_REPOST_NOTIFICATION = "dev.localphpshell.action.REPOST_NOTIFICATION"

        const val ACTION_SERVER_READY = "dev.localphpshell.event.SERVER_READY"
        const val ACTION_SERVER_ERROR = "dev.localphpshell.event.SERVER_ERROR"
        const val ACTION_CLOSE_APP = "dev.localphpshell.event.CLOSE_APP"

        const val EXTRA_ROOT_DIR = "root_dir"
        const val EXTRA_PORT = "port"
        const val EXTRA_ERROR = "error"
        const val EXTRA_PICK_FOLDER = "pick_folder"
        const val EXTRA_FULLSCREEN = "fullscreen"
        const val EXTRA_ALLOW_EXTERNAL_LINKS = "allow_external_links"

        private const val PREFS_NAME = "shell_prefs"
        private const val KEY_ROOT_DIR = "root_dir"

        fun getSavedRootPath(context: Context): String? {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_ROOT_DIR, null)
        }

        fun saveRootPath(context: Context, path: String) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ROOT_DIR, path)
                .apply()
        }
    }
}
