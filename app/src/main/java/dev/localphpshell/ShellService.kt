package dev.localphpshell

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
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
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ShellService : Service() {

    private val worker = Executors.newSingleThreadExecutor()
    private val isStopping = AtomicBoolean(false)
    private val consecutiveRestarts = AtomicInteger(0)

    @Volatile
    private var phpProcess: Process? = null
    @Volatile
    private var activeRootPath: String? = null
    @Volatile
    private var activePort: Int = 0
    @Volatile
    private var activeConfig: AppConfig? = null
    @Volatile
    private var currentLanEnabled: Boolean = false
    @Volatile
    private var wakeLockHeld: Boolean = false
    @Volatile
    private var lastLanUrl: String? = null
    @Volatile
    private var lastStderrTail: List<String> = emptyList()

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    data class AppConfig(
        val dir: String = "myapp",
        val entry: String = "app.php",
        val lan: Boolean = false,
        val port: Int = 8080,
        val workers: Int = 1,
        val title: String = "MyApp",
        val allowExternalLinks: Boolean = true,
        val log: Boolean = false,
        val lpsMenu: Boolean = false
    ) {
        val entryFilePath: String
            get() = entry.substringBefore('?').substringBefore('#')
                .trimStart('/').ifEmpty { "app.php" }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_EXIT -> {
                shutdownAndExit()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_WAKELOCK -> {
                toggleWakeLock()
                updateNotification()
                return START_STICKY
            }
            ACTION_RESTORE_NOTIFICATION -> {
                if (!isStopping.get()) {
                    updateNotification()
                }
                return START_STICKY
            }
            ACTION_RESTART -> {
                val root = intent.getStringExtra(EXTRA_ROOT_DIR) ?: getSavedRootPath(this)
                if (!root.isNullOrBlank()) {
                    saveRootPath(this, root)
                    isStopping.set(false)
                    consecutiveRestarts.set(0)
                    startForeground(NOTIFICATION_ID, buildNotification(activeConfig?.title ?: "MyApp"))
                    worker.execute { launchServer(root, forceRestart = true) }
                }
                return START_STICKY
            }
            ACTION_START -> {
                val root = intent.getStringExtra(EXTRA_ROOT_DIR) ?: getSavedRootPath(this)
                if (!root.isNullOrBlank()) {
                    saveRootPath(this, root)
                    isStopping.set(false)
                    startForeground(NOTIFICATION_ID, buildNotification(activeConfig?.title ?: "MyApp"))
                    worker.execute { launchServer(root, forceRestart = false) }
                }
                return START_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isStopping.set(true)
        stopPhpProcess()
        releaseWakeLock()
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun launchServer(rootPath: String, forceRestart: Boolean) {
        val rootDir = File(rootPath)
        if (!rootDir.isDirectory) {
            sendError(rootDir, "Selected root folder does not exist: $rootPath")
            return
        }

        val existing = phpProcess
        val existingCfg = activeConfig
        if (!forceRestart && existing != null && existing.isAlive &&
            activeRootPath == rootPath && activePort > 0 && existingCfg != null
        ) {
            broadcastReady(activePort, existingCfg)
            updateNotification()
            return
        }

        stopPhpProcess()
        if (isStopping.get()) return

        val config = loadOrCreateAppConfig(rootDir)
        activeConfig = config
        activeRootPath = rootPath
        currentLanEnabled = config.lan

        if (wakeLockHeld) {
            if (currentLanEnabled) {
                acquireWifiLock()
            } else {
                releaseWifiLock()
            }
        }

        val docRoot = resolveDocRoot(rootDir, config.dir)
        if (docRoot == null || !docRoot.isDirectory) {
            sendError(rootDir, "Project directory '${config.dir}' not found inside $rootPath")
            return
        }

        val entryFile = File(docRoot, config.entryFilePath)
        if (!entryFile.isFile) {
            sendError(rootDir, "Entry file '${config.entryFilePath}' not found inside ${docRoot.absolutePath}")
            return
        }

        val tmpDir = File(cacheDir, "php_tmp").apply { mkdirs() }
        val userPhpIni = ensureUserPhpIni(rootDir, tmpDir)
        val routerFile = ensureRouterScript(tmpDir)
        val caBundle = ensureCaBundle(tmpDir)

        val bindHost = if (config.lan) "0.0.0.0" else "127.0.0.1"
        val chosenPort = choosePort(config.port)
        val phpBinary = File(applicationInfo.nativeLibraryDir, "libphp.so")
        if (!phpBinary.exists()) {
            sendError(rootDir, "PHP binary not found at ${phpBinary.absolutePath}")
            return
        }

        val cmd = mutableListOf(
            phpBinary.absolutePath,
            "-n",
            "-c", userPhpIni.absolutePath,
            "-d", "sys_temp_dir=${tmpDir.absolutePath}",
            "-d", "upload_tmp_dir=${tmpDir.absolutePath}",
            "-d", "session.save_path=${tmpDir.absolutePath}",
            "-d", "display_errors=Off",
            "-d", "display_startup_errors=Off",
            "-d", "log_errors=On",
            "-d", "error_log=${File(tmpDir, "php_errors.log").absolutePath}",
            "-d", "opcache.enable=0",
            "-d", "opcache.enable_cli=0",
            "-d", "opcache.lockfile_path=${tmpDir.absolutePath}",
            "-d", "extension_dir=${applicationInfo.nativeLibraryDir}",
            "-d", "extension=libphp_gd.so"
        )
        if (caBundle != null) {
            cmd.addAll(
                listOf(
                    "-d", "openssl.cafile=${caBundle.absolutePath}",
                    "-d", "curl.cainfo=${caBundle.absolutePath}"
                )
            )
        }
        cmd.addAll(
            listOf(
                "-S", "$bindHost:$chosenPort",
                "-t", docRoot.absolutePath
            )
        )
        if (config.dir == "." || config.dir == "./") {
            cmd.add(routerFile.absolutePath)
        }

        val pb = ProcessBuilder(cmd).directory(docRoot)
        pb.environment().apply {
            put("TMPDIR", tmpDir.absolutePath)
            put("TEMP", tmpDir.absolutePath)
            put("TMP", tmpDir.absolutePath)
            put("LD_LIBRARY_PATH", applicationInfo.nativeLibraryDir)
            if (config.workers > 1) {
                put("PHP_CLI_SERVER_WORKERS", config.workers.toString())
            }
        }
        pb.redirectErrorStream(true)

        val logFile = File(rootDir, "php_server.log")
        if (config.log) {
            runCatching { logFile.writeText("") }
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
        } else {
            pb.redirectOutput(ProcessBuilder.Redirect.PIPE)
        }

        val startedAt = System.currentTimeMillis()
        val proc = try {
            pb.start()
        } catch (e: Exception) {
            sendError(rootDir, "Failed to start PHP process: ${e.message}")
            return
        }

        phpProcess = proc
        activePort = chosenPort

        if (!config.log) {
            startOutputDrainThread(proc)
        }

        val probeResult = waitForHttp(proc, chosenPort, config.entryFilePath, 6000L)
        if (probeResult != null) {
            val tail = if (config.log) {
                readTail(logFile, 12)
            } else {
                lastStderrTail.joinToString("\n")
            }
            val msg = buildString {
                append("PHP failed to start on port $chosenPort ($probeResult)")
                if (tail.isNotBlank()) {
                    append("\n")
                    append(tail)
                }
            }
            sendError(rootDir, msg)
            return
        }

        val localUrl = "http://127.0.0.1:$chosenPort/${config.entry}"
        val lanIp = if (config.lan) findLanIpv4() else null
        val lanUrl = if (config.lan && !lanIp.isNullOrBlank()) {
            "http://$lanIp:$chosenPort/${config.entry}"
        } else {
            null
        }
        lastLanUrl = lanUrl
        writeIpInfo(rootDir, localUrl, config.lan, lanUrl)
        runCatching { File(rootDir, "last_error.txt").delete() }

        updateNotification()
        broadcastReady(chosenPort, config)
        startCrashWatcher(proc, rootPath, startedAt)
    }

    private fun startOutputDrainThread(proc: Process) {
        val ring = ArrayDeque<String>()
        lastStderrTail = emptyList()
        Thread {
            try {
                BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        synchronized(ring) {
                            if (ring.size >= 15) ring.removeFirst()
                            ring.addLast(line)
                            lastStderrTail = ring.toList()
                        }
                        line = reader.readLine()
                    }
                }
            } catch (_: Exception) {
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun startCrashWatcher(proc: Process, rootPath: String, startedAt: Long) {
        Thread {
            val exitCode = try {
                proc.waitFor()
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (isStopping.get() || phpProcess !== proc) {
                return@Thread
            }
            val livedMs = System.currentTimeMillis() - startedAt
            if (livedMs > 15_000L) {
                consecutiveRestarts.set(0)
            }
            val attempt = consecutiveRestarts.incrementAndGet()
            if (attempt <= MAX_AUTO_RESTARTS) {
                try {
                    Thread.sleep(700L * attempt)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (!isStopping.get() && phpProcess === proc) {
                    worker.execute { launchServer(rootPath, forceRestart = true) }
                }
            } else {
                sendError(
                    File(rootPath),
                    "PHP process exited unexpectedly (code=$exitCode) after $MAX_AUTO_RESTARTS restart attempts."
                )
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun waitForHttp(
        proc: Process,
        port: Int,
        entryFilePath: String,
        timeoutMs: Long
    ): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastReason = "timeout"
        while (System.currentTimeMillis() < deadline) {
            if (isStopping.get()) return "stopping"
            if (!proc.isAlive) {
                val code = runCatching { proc.exitValue() }.getOrDefault(-1)
                return "alive=false exit=$code, process_exited"
            }
            try {
                Socket("127.0.0.1", port).use { sock ->
                    sock.soTimeout = 1000
                    val req = "GET /$entryFilePath HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
                    sock.getOutputStream().flush()
                    val buf = ByteArray(16)
                    val read = sock.getInputStream().read(buf)
                    if (read > 0 && proc.isAlive) {
                        return null
                    }
                    lastReason = if (!proc.isAlive) {
                        val code = runCatching { proc.exitValue() }.getOrDefault(-1)
                        "alive=false exit=$code, process_exited"
                    } else {
                        "alive=true, empty_response"
                    }
                }
            } catch (e: Exception) {
                lastReason = "alive=${proc.isAlive}, ${e.javaClass.simpleName}"
            }
            try {
                Thread.sleep(120)
            } catch (_: InterruptedException) {
                return "interrupted"
            }
        }
        return lastReason
    }

    private fun choosePort(requested: Int): Int {
        if (requested in 1..65535) {
            return requested
        }
        return runCatching {
            ServerSocket(0).use { it.localPort }
        }.getOrDefault(8080)
    }

    private fun resolveDocRoot(rootDir: File, dirValue: String): File? {
        val trimmed = dirValue.trim()
        if (trimmed.isEmpty() || trimmed == "." || trimmed == "./") {
            return rootDir
        }
        if (trimmed.startsWith("/") || trimmed.contains("..")) {
            return null
        }
        val candidate = File(rootDir, trimmed).canonicalFile
        val base = rootDir.canonicalFile
        return if (candidate.path == base.path || candidate.path.startsWith(base.path + File.separator)) {
            candidate
        } else {
            null
        }
    }

    private fun loadOrCreateAppConfig(rootDir: File): AppConfig {
        val iniFile = File(rootDir, "app.ini")
        if (!iniFile.exists()) {
            runCatching { iniFile.writeText(defaultAppIni()) }
            return AppConfig()
        }
        var dir = "myapp"
        var entry = "app.php"
        var lan = false
        var port = 8080
        var workers = 1
        var title = "MyApp"
        var allowExternal = true
        var log = false
        var lpsMenu = false

        val lines = runCatching { iniFile.readLines() }.getOrDefault(emptyList())
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";") || line.startsWith("[")) {
                continue
            }
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).trim().lowercase()
            val value = line.substring(eq + 1).trim().trim('"').trim('\'')
            when (key) {
                "dir" -> if (value.isNotEmpty()) dir = value
                "entry" -> if (value.isNotEmpty()) entry = value
                "lan" -> lan = parseBool(value, false)
                "port" -> port = value.toIntOrNull()?.coerceIn(0, 65535) ?: 8080
                "workers" -> workers = value.toIntOrNull()?.coerceIn(1, 16) ?: 1
                "title" -> if (value.isNotEmpty()) title = value
                "allow_external_links" -> allowExternal = parseBool(value, true)
                "log" -> log = parseBool(value, false)
                "lps_menu" -> lpsMenu = parseBool(value, false)
            }
        }
        return AppConfig(
            dir = dir,
            entry = entry,
            lan = lan,
            port = port,
            workers = workers,
            title = title,
            allowExternalLinks = allowExternal,
            log = log,
            lpsMenu = lpsMenu
        )
    }

    private fun parseBool(value: String, fallback: Boolean): Boolean {
        return when (value.lowercase()) {
            "true", "1", "yes", "on" -> true
            "false", "0", "no", "off" -> false
            else -> fallback
        }
    }

    private fun defaultAppIni(): String {
        return """
            [app]
            dir = myapp
            entry = app.php
            lan = false
            port = 8080
            workers = 1
            title = MyApp
            allow_external_links = true
            log = false
            lps_menu = false
        """.trimIndent() + "\n"
    }

    private fun ensureUserPhpIni(rootDir: File, tmpDir: File): File {
        val target = File(rootDir, "php.ini")
        if (!target.exists()) {
            val template = runCatching {
                assets.open("php.ini").bufferedReader().use { it.readText() }
            }.getOrElse {
                """
                upload_max_filesize = 64M
                post_max_size = 64M
                memory_limit = 256M
                date.timezone = Europe/Moscow
                sys_temp_dir = "__TMP_DIR__"
                upload_tmp_dir = "__TMP_DIR__"
                session.save_path = "__TMP_DIR__"
                display_errors = Off
                display_startup_errors = Off
                log_errors = On
                error_log = "__TMP_DIR__/php_errors.log"
                opcache.enable = 0
                opcache.enable_cli = 0
                """.trimIndent() + "\n"
            }
            val rendered = template.replace("__TMP_DIR__", tmpDir.absolutePath)
            runCatching { target.writeText(rendered) }
        }
        return target
    }

    private fun ensureRouterScript(tmpDir: File): File {
        val out = File(tmpDir, "router.php")
        val content = runCatching {
            assets.open("router.php").bufferedReader().use { it.readText() }
        }.getOrElse {
            """
            <?php
            ${'$'}path = parse_url(${'$'}_SERVER['REQUEST_URI'] ?? '/', PHP_URL_PATH) ?: '/';
            ${'$'}base = strtolower(basename(${'$'}path));
            if (in_array(${'$'}base, ['app.ini', 'php.ini', 'router.php'], true) || strpos(${'$'}path, '..') !== false) {
                http_response_code(403);
                exit('Forbidden');
            }
            return false;
            """.trimIndent() + "\n"
        }
        runCatching { out.writeText(content) }
        return out
    }

    private fun ensureCaBundle(tmpDir: File): File? {
        val out = File(tmpDir, "cert.pem")
        if (out.isFile && out.length() > 0L) {
            return out
        }
        return runCatching {
            assets.open("cert.pem").use { input ->
                out.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            if (out.isFile && out.length() > 0L) out else null
        }.getOrNull()
    }

    private fun writeIpInfo(rootDir: File, localUrl: String, lanEnabled: Boolean, lanUrl: String?) {
        val secondLine = when {
            !lanEnabled -> "LAN disabled"
            !lanUrl.isNullOrBlank() -> lanUrl
            else -> "LAN unavailable"
        }
        runCatching {
            File(rootDir, "ip.info").writeText("$localUrl\n$secondLine\n")
        }
    }

    private fun findLanIpv4(): String? {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress
                        if (!ip.isNullOrBlank()) return ip
                    }
                }
            }
            null
        }.getOrNull()
    }

    private fun readTail(file: File, maxLines: Int): String {
        if (!file.isFile) return ""
        return runCatching {
            file.readLines().filter { it.isNotBlank() }.takeLast(maxLines).joinToString("\n")
        }.getOrDefault("")
    }

    private fun stopPhpProcess() {
        val proc = phpProcess
        phpProcess = null
        if (proc != null) {
            val masterPid = extractPid(proc)
            val childPids = if (masterPid > 0) findChildPids(masterPid) else emptyList()

            runCatching { proc.destroy() }
            val start = System.currentTimeMillis()
            while (proc.isAlive && System.currentTimeMillis() - start < 900) {
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    break
                }
            }
            if (proc.isAlive) {
                runCatching { proc.destroyForcibly() }
            }

            for (pid in childPids) {
                runCatching { android.os.Process.killProcess(pid) }
            }
            if (masterPid > 0) {
                for (pid in findChildPids(masterPid)) {
                    runCatching { android.os.Process.killProcess(pid) }
                }
            }
        }
    }

    private fun extractPid(proc: Process): Int {
        return runCatching {
            val field = proc.javaClass.getDeclaredField("pid")
            field.isAccessible = true
            field.getInt(proc)
        }.getOrDefault(-1)
    }

    private fun findChildPids(parentPid: Int): List<Int> {
        val result = mutableListOf<Int>()
        val procDir = File("/proc")
        val entries = procDir.listFiles() ?: return result
        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue
            if (pid == parentPid) continue
            val stat = runCatching { File(entry, "stat").readText() }.getOrNull() ?: continue
            val rparen = stat.lastIndexOf(')')
            if (rparen <= 0 || rparen + 2 >= stat.length) continue
            val fields = stat.substring(rparen + 2).trim().split(' ')
            val ppid = fields.getOrNull(1)?.toIntOrNull() ?: continue
            if (ppid == parentPid) {
                result.add(pid)
            }
        }
        return result
    }

    private fun toggleWakeLock() {
        if (wakeLockHeld) {
            releaseWakeLock()
        } else {
            acquireWakeLock()
            requestBatteryOptimizationExemption()
        }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        if (wakeLock == null) {
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "LocalPhpShell::ServerWakeLock"
            ).apply {
                setReferenceCounted(false)
            }
        }
        if (wakeLock?.isHeld != true) {
            runCatching { wakeLock?.acquire() }
        }
        wakeLockHeld = (wakeLock?.isHeld == true)
        if (wakeLockHeld && currentLanEnabled) {
            acquireWifiLock()
        }
    }

    private fun acquireWifiLock() {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        if (wifiLock == null) {
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "LocalPhpShell::ServerWifiLock").apply {
                setReferenceCounted(false)
            }
        }
        if (wifiLock?.isHeld != true) {
            runCatching { wifiLock?.acquire() }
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
        wakeLockHeld = false
        releaseWifiLock()
    }

    private fun requestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        runCatching {
            val req = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(req)
        }
    }

    private fun shutdownAndExit() {
        isStopping.set(true)
        stopPhpProcess()
        releaseWakeLock()
        sendBroadcast(Intent(ACTION_CLOSE_APP).setPackage(packageName))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun broadcastReady(port: Int, config: AppConfig) {
        val intent = Intent(ACTION_SERVER_READY)
            .setPackage(packageName)
            .putExtra(EXTRA_PORT, port)
            .putExtra("entry", config.entry)
            .putExtra("title", config.title)
            .putExtra(EXTRA_ALLOW_EXTERNAL_LINKS, config.allowExternalLinks)
            .putExtra(EXTRA_LPS_MENU, config.lpsMenu)
        sendBroadcast(intent)
    }

    private fun sendError(rootDir: File, message: String) {
        runCatching { File(rootDir, "last_error.txt").writeText(message + "\n") }
        val lastLine = message.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() } ?: message
        updateNotification(overrideSubtitle = lastLine)
        sendBroadcast(
            Intent(ACTION_SERVER_ERROR)
                .setPackage(packageName)
                .putExtra(EXTRA_ERROR, message)
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Local PHP Server",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Controls for the embedded local PHP server"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(overrideSubtitle: String? = null) {
        if (isStopping.get()) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val title = activeConfig?.title?.takeIf { it.isNotBlank() } ?: "MyApp"
        nm.notify(NOTIFICATION_ID, buildNotification(title, overrideSubtitle))
    }

    private fun buildNotification(appTitle: String, overrideSubtitle: String? = null): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this,
            1,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val exitIntent = Intent(this, ShellService::class.java).setAction(ACTION_EXIT)
        val exitPi = PendingIntent.getService(
            this,
            2,
            exitIntent,
            PendingIntent.getService(this, 2, exitIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE).let { PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE }
        )

        val wakeIntent = Intent(this, ShellService::class.java).setAction(ACTION_TOGGLE_WAKELOCK)
        val wakePi = PendingIntent.getService(
            this,
            3,
            wakeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val restoreIntent = Intent(this, ShellService::class.java).setAction(ACTION_RESTORE_NOTIFICATION)
        val deletePi = PendingIntent.getService(
            this,
            4,
            restoreIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val wakeLabel = if (wakeLockHeld) "Release wakelock" else "Acquire wakelock"
        val subtitle = overrideSubtitle ?: buildString {
            val lan = lastLanUrl
            if (!lan.isNullOrBlank()) {
                append(lan)
            } else {
                append(appTitle)
            }
            if (wakeLockHeld) {
                append(" (wake lock held)")
            }
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle(appTitle)
            .setContentText(subtitle)
            .setStyle(NotificationCompat.BigTextStyle().bigText(subtitle))
            .setContentIntent(contentPi)
            .setDeleteIntent(deletePi)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Exit", exitPi)
            .addAction(0, wakeLabel, wakePi)
            .build()
    }

    companion object {
        const val ACTION_START = "dev.localphpshell.ACTION_START"
        const val ACTION_RESTART = "dev.localphpshell.ACTION_RESTART"
        const val ACTION_EXIT = "dev.localphpshell.ACTION_EXIT"
        const val ACTION_TOGGLE_WAKELOCK = "dev.localphpshell.ACTION_TOGGLE_WAKELOCK"
        const val ACTION_RESTORE_NOTIFICATION = "dev.localphpshell.ACTION_RESTORE_NOTIFICATION"

        const val ACTION_SERVER_READY = "dev.localphpshell.ACTION_SERVER_READY"
        const val ACTION_SERVER_ERROR = "dev.localphpshell.ACTION_SERVER_ERROR"
        const val ACTION_CLOSE_APP = "dev.localphpshell.ACTION_CLOSE_APP"

        const val EXTRA_ROOT_DIR = "extra_root_dir"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_ERROR = "extra_error"
        const val EXTRA_PICK_FOLDER = "extra_pick_folder"
        const val EXTRA_ALLOW_EXTERNAL_LINKS = "extra_allow_external_links"
        const val EXTRA_LPS_MENU = "extra_lps_menu"

        private const val CHANNEL_ID = "local_php_shell_channel"
        private const val NOTIFICATION_ID = 1001
        private const val MAX_AUTO_RESTARTS = 3
        private const val PREFS_NAME = "local_php_shell_prefs"
        private const val KEY_ROOT_PATH = "root_path"

        fun getSavedRootPath(context: Context): String? {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_ROOT_PATH, null)
        }

        fun saveRootPath(context: Context, path: String) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ROOT_PATH, path)
                .apply()
        }
    }
}
