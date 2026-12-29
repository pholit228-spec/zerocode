package com.zerocode.app

import android.content.Context
import android.os.Build
import android.system.Os
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * Manages an isolated Ubuntu 24.04 LTS (glibc) rootfs inside app storage.
 * Uses proot with --link2symlink, --sysvipc, and --kill-on-exit so apt/dpkg
 * hardlinks work cleanly under Android SELinux restrictions.
 */
class LinuxRuntimeManager(
    private val context: Context,
    private val onLog: (String) -> Unit,
    private val onStatus: (String, Boolean) -> Unit,
) {
    val filesDir: File = context.filesDir
    val rootfsDir: File = File(filesDir, "ubuntu")
    val zerocodeDir: File = File(rootfsDir, "root/zerocode")
    val projectsDir: File = File(rootfsDir, "root/projects")
    val fallbackZerocodeDir: File = File(filesDir, "zerocode")
    val fallbackProjectsDir: File = File(filesDir, "projects")
    val prootTmpDir: File = File(filesDir, "proot_tmp")

    @Volatile
    var serverProcess: Process? = null

    @Volatile
    var opencodeProcess: Process? = null

    @Volatile
    var isServerRunning: Boolean = false

    @Volatile
    var isOpencodeRunning: Boolean = false

    @Volatile
    var torProcess: Process? = null

    @Volatile
    var isTorRunning: Boolean = false

    @Volatile
    var lastTorError: String = ""

    @Volatile
    var warpProcess: Process? = null

    @Volatile
    var isWarpRunning: Boolean = false

    @Volatile
    var lastWarpError: String = ""

    @Volatile
    var isInstallingOpencode: Boolean = false

    private val serverProcLock = Any()
    private val opencodeProcLock = Any()

    @Volatile
    private var adoptedOpencodeGen: Int = 0

    @Volatile
    private var adoptedServerGen: Int = 0

    companion object {
        const val OPENCODE_PORT = 4096
        const val ZEROCODE_PORT = 8787
        const val TOR_SOCKS_PORT = 9050
        const val TOR_CONTROL_PORT = 9051
        const val WARP_SOCKS_PORT = 40000
        const val UBUNTU_BASE_INDEX = "https://cdimage.ubuntu.com/ubuntu-base/releases/noble/release/"
        const val INSTALL_OPENCODE_CMD = "curl -fsSL https://opencode.ai/install | bash"
    }

    fun getProotBinary(): File? {
        val libDir = File(context.applicationInfo.nativeLibraryDir)
        val candidates = listOf(
            File(libDir, "libproot.so"),
            File(filesDir, "bin/proot"),
        )
        return candidates.firstOrNull { it.exists() && it.canExecute() }
    }

    fun isRootfsInstalled(): Boolean {
        return File(rootfsDir, "bin/bash").exists() &&
            File(rootfsDir, "etc/os-release").exists()
    }

    private fun ubuntuArch(): String {
        val abis = Build.SUPPORTED_ABIS.map { it.lowercase() }
        return when {
            abis.any { it.contains("arm64") || it.contains("aarch64") } -> "arm64"
            abis.any { it.contains("x86_64") } -> "amd64"
            abis.any { it.contains("armeabi") || it.contains("arm") } -> "armhf"
            else -> "arm64"
        }
    }

    private val assetsLock = Any()

    @Volatile
    private var prootLibsReady = false

    @Volatile
    private var zerocodeAssetsReady = false

    suspend fun extractBundledAssets(forceZerocode: Boolean = false) = withContext(Dispatchers.IO) {
        synchronized(assetsLock) {
            val prootLibDir = File(filesDir, "proot_lib")
            prootLibDir.mkdirs()
            val tallocFile = File(prootLibDir, "libtalloc.so.2")
            if (!prootLibsReady && (!tallocFile.exists() || tallocFile.length() == 0L)) {
                try {
                    copyAssetDirAtomic("proot_lib", prootLibDir)
                    prootLibDir.listFiles()?.forEach { f ->
                        f.setReadable(true, false)
                        f.setExecutable(true, false)
                    }
                    prootLibsReady = true
                    onLog("[assets] proot companion libraries extracted.")
                } catch (_: Throwable) {
                }
            } else {
                prootLibsReady = true
            }

            if (forceZerocode || !zerocodeAssetsReady || !File(zerocodeDir, "server.py").exists()) {
                val targets = listOf(fallbackZerocodeDir, zerocodeDir)
                for (target in targets) {
                    target.mkdirs()
                    copyAssetDirAtomic("zerocode", target)
                    File(target, "zc-agent").takeIf { it.exists() }?.setExecutable(true, false)
                    File(target, "build.sh").takeIf { it.exists() }?.setExecutable(true, false)
                    File(target, "server.py").takeIf { it.exists() }?.setExecutable(true, false)
                }
                zerocodeAssetsReady = true
                onLog("[assets] zerocode files extracted.")
            }
        }
    }

    private fun copyAssetDirAtomic(assetPath: String, destDir: File) {
        val list = context.assets.list(assetPath) ?: return
        if (list.isEmpty()) {
            val tmp = File(destDir.parentFile, destDir.name + ".tmp")
            context.assets.open(assetPath).use { input ->
                FileOutputStream(tmp).use { output ->
                    input.copyTo(output)
                }
            }
            if (!tmp.renameTo(destDir)) {
                tmp.copyTo(destDir, overwrite = true)
                tmp.delete()
            }
            return
        }
        destDir.mkdirs()
        for (entry in list) {
            copyAssetDirAtomic("$assetPath/$entry", File(destDir, entry))
        }
    }

    private fun copyAssetDir(assetPath: String, destDir: File) {
        val list = context.assets.list(assetPath) ?: return
        if (list.isEmpty()) {
            context.assets.open(assetPath).use { input ->
                FileOutputStream(destDir).use { output ->
                    input.copyTo(output)
                }
            }
            return
        }
        destDir.mkdirs()
        for (entry in list) {
            copyAssetDir("$assetPath/$entry", File(destDir, entry))
        }
    }

    /**
     * Removes bogus PaxHeaders directories that older extractors may have left behind
     * (which cause dpkg to fail with "Is a directory").
     */
    private fun cleanupPaxHeaders(root: File): Int {
        val candidate = File(root, "etc/dpkg/dpkg.cfg.d/PaxHeaders")
        return if (candidate.exists() && candidate.deleteRecursively()) 1 else 0
    }

    suspend fun setupUbuntu(): Boolean = withContext(Dispatchers.IO) {
        try {
            onStatus("Установка Ubuntu 24.04...", false)
            rootfsDir.mkdirs()
            prootTmpDir.mkdirs()

            if (!isRootfsInstalled()) {
                val arch = ubuntuArch()
                onLog("[ubuntu] Resolving latest Ubuntu Base 24.04 ($arch)...")
                val filename = fetchLatestUbuntuBaseFilename(arch)
                val tarballUrl = "$UBUNTU_BASE_INDEX$filename"
                val tarballFile = File(filesDir, filename)

                onLog("[ubuntu] Downloading $tarballUrl")
                downloadFile(tarballUrl, tarballFile)

                onLog("[ubuntu] Extracting rootfs to ${rootfsDir.absolutePath}...")
                extractTarGz(tarballFile, rootfsDir)
                tarballFile.delete()
            } else {
                onLog("[ubuntu] Rootfs already installed.")
            }

            val paxRemoved = cleanupPaxHeaders(rootfsDir)
            if (paxRemoved > 0) {
                onLog("[ubuntu] Cleaned up $paxRemoved leftover PaxHeaders entries.")
            }

            File(rootfsDir, "etc").mkdirs()
            File(rootfsDir, "etc/resolv.conf").writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
            File(rootfsDir, "etc/hosts").writeText("127.0.0.1 localhost\n::1 localhost\n")
            File(rootfsDir, "tmp").mkdirs()
            File(rootfsDir, "root/workspace").mkdirs()

            extractBundledAssets()

            if (getProotBinary() != null) {
                onLog("[ubuntu] Configuring dpkg and installing base packages (python3, curl, ca-certificates, git, nodejs, npm)...")
                val code = runCommand(
                    "set -o pipefail; " +
                        "dpkg --configure -a || true; " +
                        "apt-get update && " +
                        "DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends " +
                        "-o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold " +
                        "python3 curl ca-certificates git bash nodejs npm"
                )
                if (code != 0) {
                    onLog("[ubuntu][warn] apt-get exited with code $code.")
                    onStatus("Ubuntu (ошибка apt)", false)
                    return@withContext false
                }
            } else {
                onLog("[ubuntu] Note: libproot.so not bundled yet in jniLibs/<abi>/.")
            }

            onLog("[ubuntu] Setup finished.")
            onStatus("Ubuntu готов", true)
            true
        } catch (e: Throwable) {
            onLog("[ubuntu][error] ${e.message}")
            onStatus("Ошибка Ubuntu", false)
            false
        }
    }

    private fun fetchLatestUbuntuBaseFilename(arch: String): String {
        val html = URL(UBUNTU_BASE_INDEX).readText()
        val regex = Regex("""ubuntu-base-24\.04(?:\.\d+)?-base-${Regex.escape(arch)}\.tar\.gz""")
        val matches = regex.findAll(html).map { it.value }.distinct().toList()
        return matches.maxOrNull()
            ?: throw IllegalStateException("Could not locate Ubuntu Base 24.04 tarball for $arch")
    }

    private fun downloadFile(urlStr: String, dest: File) {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 180_000
            instanceFollowRedirects = true
        }
        conn.inputStream.use { input ->
            FileOutputStream(dest).use { output ->
                val buf = ByteArray(16 * 1024)
                var total = 0L
                var lastMb = -1L
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    output.write(buf, 0, read)
                    total += read
                    val mb = total / (1024 * 1024)
                    if (mb != lastMb) {
                        lastMb = mb
                        onLog("[ubuntu] Downloaded ${mb} MB...")
                    }
                }
            }
        }
        conn.disconnect()
    }

    /**
     * Dependency-free .tar.gz extractor that properly skips POSIX PAX headers ('x', 'g', 'X')
     * and handles GNU long names/links ('L', 'K') so bogus PaxHeaders directories are never created.
     */
    private fun extractTarGz(tarGz: File, destDir: File) {
        GZIPInputStream(BufferedInputStream(FileInputStream(tarGz))).use { gz ->
            val header = ByteArray(512)
            var pendingLongName: String? = null
            var pendingLongLink: String? = null
            var pendingPaxPath: String? = null
            var pendingPaxLink: String? = null

            while (true) {
                val read = readFully(gz, header)
                if (read < 512 || header.all { it == 0.toByte() }) break

                val name = parseTarString(header, 0, 100)
                val prefix = parseTarString(header, 345, 155)
                val size = parseTarOctal(header, 124, 12)
                val mode = parseTarOctal(header, 100, 8).toInt()
                val typeFlag = header[156].toInt().toChar()
                val rawLinkName = parseTarString(header, 157, 100)

                val pad = ((512 - (size % 512)) % 512).toInt()

                // Handle tar metadata records (must NOT be extracted as files!)
                when (typeFlag) {
                    'x', 'X' -> {
                        val payload = readExactBytes(gz, size)
                        if (pad > 0) skipFully(gz, pad.toLong())
                        val pax = parsePaxHeaders(payload)
                        pax["path"]?.let { pendingPaxPath = it }
                        pax["linkpath"]?.let { pendingPaxLink = it }
                        continue
                    }
                    'g' -> {
                        skipFully(gz, size + pad)
                        continue
                    }
                    'L' -> {
                        val payload = readExactBytes(gz, size)
                        if (pad > 0) skipFully(gz, pad.toLong())
                        pendingLongName = String(payload, Charsets.UTF_8).trimEnd('\u0000')
                        continue
                    }
                    'K' -> {
                        val payload = readExactBytes(gz, size)
                        if (pad > 0) skipFully(gz, pad.toLong())
                        pendingLongLink = String(payload, Charsets.UTF_8).trimEnd('\u0000')
                        continue
                    }
                    'D', 'V', 'S' -> {
                        skipFully(gz, size + pad)
                        continue
                    }
                }

                val defaultFullName = if (prefix.isNotEmpty()) "$prefix/$name" else name
                val fullName = pendingPaxPath ?: pendingLongName ?: defaultFullName
                val linkName = pendingPaxLink ?: pendingLongLink ?: rawLinkName
                pendingPaxPath = null
                pendingPaxLink = null
                pendingLongName = null
                pendingLongLink = null

                val cleanName = fullName.removePrefix("./").removePrefix("/")
                if (
                    cleanName.isEmpty() ||
                    cleanName.contains("..") ||
                    cleanName.split('/').any { it == "PaxHeaders" }
                ) {
                    skipFully(gz, size + pad)
                    continue
                }

                val outFile = File(destDir, cleanName)
                when (typeFlag) {
                    '5' -> {
                        outFile.mkdirs()
                        if (size > 0) skipFully(gz, size)
                    }
                    '2' -> {
                        outFile.parentFile?.mkdirs()
                        if (outFile.exists()) outFile.delete()
                        try {
                            Os.symlink(linkName, outFile.absolutePath)
                        } catch (_: Exception) {
                        }
                        if (size > 0) skipFully(gz, size)
                    }
                    '1' -> {
                        outFile.parentFile?.mkdirs()
                        val target = File(destDir, linkName.removePrefix("./").removePrefix("/"))
                        if (target.exists() && !outFile.exists()) {
                            try {
                                Os.link(target.absolutePath, outFile.absolutePath)
                            } catch (_: Exception) {
                                try {
                                    Os.symlink(target.absolutePath, outFile.absolutePath)
                                } catch (_: Exception) {
                                    target.copyTo(outFile, overwrite = true)
                                }
                            }
                        }
                        if (size > 0) skipFully(gz, size)
                    }
                    else -> {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            var remaining = size
                            val buf = ByteArray(8192)
                            while (remaining > 0) {
                                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                val r = gz.read(buf, 0, toRead)
                                if (r <= 0) break
                                fos.write(buf, 0, r)
                                remaining -= r
                            }
                        }
                        if (mode and 0b001001001 != 0) {
                            outFile.setExecutable(true, false)
                        }
                    }
                }

                if (pad > 0) {
                    skipFully(gz, pad.toLong())
                }
            }
        }
    }

    private fun readExactBytes(input: InputStream, size: Long): ByteArray {
        val len = size.toInt()
        val buf = ByteArray(len)
        readFully(input, buf)
        return buf
    }

    private fun parsePaxHeaders(payload: ByteArray): Map<String, String> {
        val result = mutableMapOf<String, String>()
        val text = String(payload, Charsets.UTF_8)
        var pos = 0
        while (pos < text.length) {
            val sp = text.indexOf(' ', pos)
            if (sp <= pos) break
            val recLen = text.substring(pos, sp).toIntOrNull() ?: break
            val end = (pos + recLen).coerceAtMost(text.length)
            val record = text.substring(sp + 1, end).trimEnd('\n')
            val eq = record.indexOf('=')
            if (eq > 0) {
                result[record.substring(0, eq)] = record.substring(eq + 1)
            }
            pos = end
        }
        return result
    }

    private fun readFully(input: InputStream, buf: ByteArray): Int {
        var offset = 0
        while (offset < buf.size) {
            val r = input.read(buf, offset, buf.size - offset)
            if (r < 0) return offset
            offset += r
        }
        return offset
    }

    private fun skipFully(input: InputStream, bytes: Long) {
        var rem = bytes
        val buf = ByteArray(4096)
        while (rem > 0) {
            val r = input.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
            if (r <= 0) break
            rem -= r
        }
    }

    private fun parseTarString(buf: ByteArray, offset: Int, len: Int): String {
        var end = offset
        val limit = offset + len
        while (end < limit && buf[end] != 0.toByte()) end++
        return String(buf, offset, end - offset, Charsets.UTF_8).trim()
    }

    private fun parseTarOctal(buf: ByteArray, offset: Int, len: Int): Long {
        val raw = parseTarString(buf, offset, len).trim()
        if (raw.isEmpty()) return 0L
        return raw.toLongOrNull(8) ?: 0L
    }

    private fun buildShellProcessBuilder(command: String): ProcessBuilder {
        val proot = getProotBinary()
        val pb = if (proot != null && isRootfsInstalled()) {
            zerocodeDir.mkdirs()
            projectsDir.mkdirs()
            ProcessBuilder(
                proot.absolutePath,
                "--link2symlink",
                "--kill-on-exit",
                "-0",
                "-r", rootfsDir.absolutePath,
                "-b", "/dev",
                "-b", "/proc",
                "-b", "/sys",
                "-w", "/root/projects",
                "/usr/bin/env",
                "-i",
                "HOME=/root",
                "TERM=xterm-256color",
                "LANG=C.UTF-8",
                "DEBIAN_FRONTEND=noninteractive",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/root/.opencode/bin",
                "ZEROCODE_SHELL=/bin/bash",
                "ZEROCODE_HOME=/root/zerocode",
                "ZEROCODE_WORKDIR=/root/projects",
                "OPENCODE_URL=http://127.0.0.1:$OPENCODE_PORT",
                "OPENCODE_SERVER_PASSWORD=zerocode",
                "OPENCODE_PASSWORD=zerocode",
                "ZEROCODE_HOST=127.0.0.1",
                "ZEROCODE_PORT=$ZEROCODE_PORT",
                "/bin/bash", "-c", command,
            ).also {
                val env = it.environment()
                val libDir = context.applicationInfo.nativeLibraryDir
                val extraLibDir = File(filesDir, "proot_lib").absolutePath
                env["PROOT_TMP_DIR"] = prootTmpDir.absolutePath
                env["PROOT_NO_SECCOMP"] = "1"
                env["LD_LIBRARY_PATH"] = "$libDir:$extraLibDir"
                val loader = File(libDir, "libproot-loader.so").takeIf { f -> f.exists() }
                    ?: File(filesDir, "proot_lib/loader").takeIf { f -> f.exists() }
                if (loader != null) env["PROOT_LOADER"] = loader.absolutePath
                val loader32 = File(libDir, "libproot-loader32.so").takeIf { f -> f.exists() }
                    ?: File(filesDir, "proot_lib/loader32").takeIf { f -> f.exists() }
                if (loader32 != null) env["PROOT_LOADER_32"] = loader32.absolutePath
            }
        } else {
            ProcessBuilder("/system/bin/sh", "-c", command).also {
                fallbackProjectsDir.mkdirs()
                it.directory(fallbackProjectsDir)
                it.environment()["ZEROCODE_HOME"] = fallbackZerocodeDir.absolutePath
                it.environment()["ZEROCODE_WORKDIR"] = fallbackProjectsDir.absolutePath
                it.environment()["OPENCODE_URL"] = "http://127.0.0.1:$OPENCODE_PORT"
                it.environment()["OPENCODE_SERVER_PASSWORD"] = "zerocode"
                it.environment()["OPENCODE_PASSWORD"] = "zerocode"
                it.environment()["ZEROCODE_HOST"] = "127.0.0.1"
                it.environment()["ZEROCODE_PORT"] = ZEROCODE_PORT.toString()
            }
        }
        pb.redirectErrorStream(true)
        return pb
    }

    private fun stripAnsi(s: String): String {
        return s.replace(Regex("""\u001B\[[0-9;?]*[ -/]*[@-~]"""), "")
    }

    private fun readProcessOutputBounded(stream: InputStream, prefix: String = "") {
        val reader = InputStreamReader(stream, Charsets.UTF_8)
        val buf = CharArray(2048)
        val lineBuf = StringBuilder(256)
        var lastEmitMs = 0L
        var lastLine = ""

        fun emit(raw: String, force: Boolean = false) {
            val clean = stripAnsi(raw).trimEnd()
            if (clean.isEmpty()) return
            val bounded = if (clean.length > 400) clean.substring(0, 400) + "..." else clean
            val now = System.currentTimeMillis()
            if (!force && bounded == lastLine) return
            if (!force && bounded.contains('%') && (now - lastEmitMs) < 350L) return
            lastEmitMs = now
            lastLine = bounded
            onLog("$prefix$bounded")
        }

        while (true) {
            val n = reader.read(buf)
            if (n <= 0) break
            for (i in 0 until n) {
                val ch = buf[i]
                if (ch == '\n' || ch == '\r') {
                    if (lineBuf.isNotEmpty()) {
                        emit(lineBuf.toString())
                        lineBuf.setLength(0)
                    }
                } else {
                    if (lineBuf.length < 420) {
                        lineBuf.append(ch)
                    }
                }
            }
        }
        if (lineBuf.isNotEmpty()) {
            emit(lineBuf.toString(), force = true)
        }
    }

    suspend fun runCommand(command: String): Int = withContext(Dispatchers.IO) {
        onLog("$ $command")
        try {
            val proc = buildShellProcessBuilder(command).start()
            try { proc.outputStream.close() } catch (_: Exception) {}
            readProcessOutputBounded(proc.inputStream)
            val code = proc.waitFor()
            onLog("[exit $code]")
            code
        } catch (e: Throwable) {
            onLog("[error] ${e.message}")
            -1
        }
    }

    suspend fun installOpencode(): Int = withContext(Dispatchers.IO) {
        if (isInstallingOpencode) {
            onLog("[opencode] Установка уже выполняется, подождите...")
            return@withContext 0
        }
        isInstallingOpencode = true
        try {
            onLog("[opencode] Installing official OpenCode Linux build (glibc)...")
            runCommand(
                "set -euo pipefail; " +
                    "export NO_COLOR=1 TERM=dumb; " +
                    "if ! command -v curl >/dev/null 2>&1; then " +
                    "dpkg --configure -a || true; " +
                    "apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends curl ca-certificates; " +
                    "fi; " +
                    "curl -fsSL https://opencode.ai/install -o /tmp/oc.sh && bash /tmp/oc.sh --no-modify-path; " +
                    "ls -la /root/.opencode/bin/ /usr/local/bin/ 2>/dev/null || true"
            )
        } finally {
            isInstallingOpencode = false
        }
    }

    fun isTorInstalled(): Boolean {
        return File(rootfsDir, "usr/bin/tor").exists() ||
            File(rootfsDir, "usr/sbin/tor").exists()
    }

    suspend fun installTor(): Int = withContext(Dispatchers.IO) {
        onLog("[tor] Installing Tor inside Ubuntu...")
        runCommand(
            "set -euo pipefail; " +
                "export DEBIAN_FRONTEND=noninteractive; " +
                "dpkg --configure -a || true; " +
                "apt-get update && apt-get install -y --no-install-recommends tor"
        )
    }

    suspend fun startTor() = withContext(Dispatchers.IO) {
        stopTor()
        lastTorError = ""
        if (!isTorInstalled()) {
            lastTorError = "Tor не установлен в Ubuntu"
            onLog("[tor] Tor is not installed yet")
            return@withContext
        }
        try {
            // Write torrc directly from Kotlin (no bash heredoc quoting bugs in proot)
            val torDir = File(rootfsDir, "root/.tor")
            val dataDir = File(torDir, "data")
            dataDir.mkdirs()
            val torrc = File(torDir, "torrc")
            torrc.writeText(
                buildString {
                    appendLine("SocksPort 127.0.0.1:$TOR_SOCKS_PORT")
                    appendLine("ControlPort 127.0.0.1:$TOR_CONTROL_PORT")
                    appendLine("CookieAuthentication 0")
                    appendLine("DataDirectory /root/.tor/data")
                    appendLine("ClientOnly 1")
                    appendLine("RunAsDaemon 0")
                    appendLine("AvoidDiskWrites 1")
                    appendLine("Log notice stdout")
                },
            )
            onLog("[tor] Starting Tor SOCKS5 (127.0.0.1:$TOR_SOCKS_PORT) & ControlPort ($TOR_CONTROL_PORT)...")
            val cmd =
                "(command -v pkill >/dev/null 2>&1 && pkill -x tor >/dev/null 2>&1 || true); " +
                    "mkdir -p /root/.tor/data && chmod 700 /root/.tor /root/.tor/data; " +
                    "if [ -x /usr/bin/tor ]; then exec /usr/bin/tor -f /root/.tor/torrc --ignore-missing-torrc </dev/null; " +
                    "else exec /usr/sbin/tor -f /root/.tor/torrc --ignore-missing-torrc </dev/null; fi"
            val proc = buildShellProcessBuilder(cmd).start()
            torProcess = proc
            isTorRunning = true
            Thread {
                try {
                    val reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
                    while (true) {
                        val line = reader.readLine() ?: break
                        val clean = stripAnsi(line).trim()
                        if (clean.isEmpty()) continue
                        if (clean.contains("[err]") || clean.contains("[warn]") || clean.contains("Error") || clean.contains("failed")) {
                            lastTorError = clean.take(180)
                        }
                        onLog("[tor] $clean")
                    }
                } catch (_: Exception) {
                } finally {
                    if (torProcess === proc) isTorRunning = false
                }
            }.apply {
                isDaemon = true
                start()
            }
        } catch (e: Throwable) {
            isTorRunning = false
            lastTorError = e.message ?: "Ошибка запуска Tor"
            onLog("[tor][error] ${e.message}")
        }
    }

    fun stopTor() {
        killProc(torProcess)
        torProcess = null
        isTorRunning = false
    }

    suspend fun swapTorIp(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!isTorRunning) {
            val detail = if (lastTorError.isNotBlank()) ": $lastTorError" else ""
            return@withContext false to "Tor не запущен$detail"
        }
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", TOR_CONTROL_PORT), 4000)
                socket.soTimeout = 4000
                val out = socket.getOutputStream()
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))

                out.write("AUTHENTICATE\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                val authResp = reader.readLine().orEmpty()
                if (!authResp.startsWith("250")) {
                    return@withContext false to "Ошибка Tor auth: $authResp"
                }

                out.write("SIGNAL NEWNYM\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                val nymResp = reader.readLine().orEmpty()
                out.write("QUIT\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()

                if (nymResp.startsWith("250")) {
                    onLog("[tor] SIGNAL NEWNYM -> OK (новая цепочка)")
                    return@withContext true to "IP обновлён (новая цепочка Tor)"
                } else {
                    return@withContext false to "Tor отклонил запрос: $nymResp"
                }
            }
        } catch (e: Throwable) {
            onLog("[tor][error] swapTorIp failed: ${e.message}")
            return@withContext false to "Tor ещё запускается (${e.message ?: "нет связи"})"
        }
    }

    fun isWarpInstalled(): Boolean {
        return File(rootfsDir, "usr/local/bin/wireproxy").exists() &&
            File(rootfsDir, "usr/local/bin/wgcf").exists()
    }

    suspend fun installWarp(): Int = withContext(Dispatchers.IO) {
        val arch = ubuntuArch()
        val wgcfArch = if (arch == "amd64") "amd64" else "arm64"
        onLog("[warp] Installing wgcf + wireproxy ($wgcfArch) inside Ubuntu...")
        runCommand(
            "set -euo pipefail; mkdir -p /root/.warp /usr/local/bin; " +
                "curl -fsSL https://github.com/ViRb3/wgcf/releases/latest/download/wgcf_2.2.22_linux_${wgcfArch} -o /usr/local/bin/wgcf 2>/dev/null || " +
                "curl -fsSL https://github.com/ViRb3/wgcf/releases/download/v2.2.22/wgcf_2.2.22_linux_${wgcfArch} -o /usr/local/bin/wgcf; " +
                "chmod +x /usr/local/bin/wgcf; " +
                "curl -fsSL https://github.com/whyvl/wireproxy/releases/latest/download/wireproxy_linux_${wgcfArch}.tar.gz -o /tmp/wireproxy.tar.gz && " +
                "tar -xzf /tmp/wireproxy.tar.gz -C /usr/local/bin wireproxy && chmod +x /usr/local/bin/wireproxy && rm -f /tmp/wireproxy.tar.gz; " +
                "cd /root/.warp && (test -f wgcf-account.toml || wgcf register --accept-tos) && wgcf generate"
        )
    }

    suspend fun startWarp() = withContext(Dispatchers.IO) {
        stopWarp()
        lastWarpError = ""
        if (!isWarpInstalled()) {
            lastWarpError = "Cloudflare WARP (wgcf/wireproxy) не установлен"
            onLog("[warp] Not installed yet")
            return@withContext
        }
        try {
            val warpDir = File(rootfsDir, "root/.warp")
            warpDir.mkdirs()
            val profile = File(warpDir, "wgcf-profile.conf")
            if (!profile.exists()) {
                onLog("[warp] Generating WARP profile...")
                runCommand("cd /root/.warp && (test -f wgcf-account.toml || wgcf register --accept-tos) && wgcf generate")
            }
            if (!profile.exists()) {
                lastWarpError = "Не удалось создать профиль wgcf"
                return@withContext
            }
            val cfgText = profile.readText() + "\n[Socks5]\nBindAddress = 127.0.0.1:$WARP_SOCKS_PORT\n"
            File(warpDir, "wireproxy.conf").writeText(cfgText)
            onLog("[warp] Starting wireproxy SOCKS5 on 127.0.0.1:$WARP_SOCKS_PORT...")
            val proc = buildShellProcessBuilder("exec /usr/local/bin/wireproxy -c /root/.warp/wireproxy.conf").start()
            warpProcess = proc
            isWarpRunning = true
            streamProcessLogs(proc, "[warp] ") {
                if (warpProcess === proc) {
                    warpProcess = null
                    isWarpRunning = false
                }
            }
        } catch (e: Throwable) {
            isWarpRunning = false
            lastWarpError = e.message ?: "Ошибка запуска WARP"
            onLog("[warp][error] ${e.message}")
        }
    }

    fun stopWarp() {
        killProc(warpProcess)
        warpProcess = null
        isWarpRunning = false
    }

    suspend fun swapWarpIp(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!isWarpInstalled()) {
            return@withContext false to "WARP не установлен"
        }
        onLog("[warp] Refreshing WARP identity/key for new IP...")
        stopWarp()
        val code = runCommand("cd /root/.warp && rm -f wgcf-account.toml wgcf-profile.conf wireproxy.conf && wgcf register --accept-tos && wgcf generate")
        if (code != 0) {
            return@withContext false to "Не удалось обновить профиль WARP (см. логи)"
        }
        startWarp()
        return@withContext true to "Cloudflare WARP IP обновлён"
    }

    private fun isPortListening(port: Int): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", port), 300)
                true
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun waitForPortClosed(port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!isPortListening(port)) return true
            try {
                Thread.sleep(150)
            } catch (_: InterruptedException) {
                break
            }
        }
        return !isPortListening(port)
    }

    private fun httpProbe(urlStr: String, authBasic: String? = null, timeoutMs: Int = 1500): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
                if (authBasic != null) setRequestProperty("Authorization", "Basic $authBasic")
            }
            val code = conn.responseCode
            if (code in 200..299) {
                try {
                    conn.inputStream?.use { it.readBytes() }
                } catch (_: Throwable) {
                }
                true
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun isZeroCodeHealthy(): Boolean =
        httpProbe("http://127.0.0.1:$ZEROCODE_PORT/api/health", timeoutMs = 1200)

    private fun isOpencodeHealthy(): Boolean {
        val auth = android.util.Base64.encodeToString(
            "opencode:zerocode".toByteArray(Charsets.UTF_8),
            android.util.Base64.NO_WRAP,
        )
        return httpProbe("http://127.0.0.1:$OPENCODE_PORT/api/info", auth, timeoutMs = 1200)
    }

    private fun monitorAdoptedOpencode(gen: Int) {
        Thread {
            while (adoptedOpencodeGen == gen && isOpencodeRunning) {
                try {
                    Thread.sleep(2500)
                } catch (_: InterruptedException) {
                    break
                }
                if (adoptedOpencodeGen != gen) break
                if (!isOpencodeHealthy()) {
                    if (adoptedOpencodeGen == gen) {
                        isOpencodeRunning = false
                        onLog("[opencode] Внешний экземпляр OpenCode остановился")
                    }
                    break
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun monitorAdoptedServer(gen: Int) {
        Thread {
            while (adoptedServerGen == gen && isServerRunning) {
                try {
                    Thread.sleep(2500)
                } catch (_: InterruptedException) {
                    break
                }
                if (adoptedServerGen != gen) break
                if (!isZeroCodeHealthy()) {
                    if (adoptedServerGen == gen) {
                        isServerRunning = false
                        onLog("[server] Внешний экземпляр server.py остановился")
                    }
                    break
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    suspend fun startOpencode(useTor: Boolean = false, proxyMode: String = "tor") = withContext(Dispatchers.IO) {
        synchronized(opencodeProcLock) {
            stopOpencodeLocked()
            val gen = adoptedOpencodeGen
            if (isPortListening(OPENCODE_PORT)) {
                if (waitForPortClosed(OPENCODE_PORT, 4500)) {
                    // Port released by our previous process; continue to launch fresh.
                } else if (isOpencodeHealthy()) {
                    onLog("[opencode] Reusing already running OpenCode on 127.0.0.1:$OPENCODE_PORT")
                    isOpencodeRunning = true
                    monitorAdoptedOpencode(gen)
                    return@withContext
                } else {
                    onLog("[opencode][warn] Порт $OPENCODE_PORT занят, ждём освобождения...")
                    waitForPortClosed(OPENCODE_PORT, 5000)
                }
            }
            val port = if (proxyMode == "warp") WARP_SOCKS_PORT else TOR_SOCKS_PORT
            val mode = if (useTor) "via ${if (proxyMode == "warp") "Cloudflare WARP" else "Tor"} SOCKS5 ($port)" else "direct"
            onLog("[opencode] Starting opencode serve on 127.0.0.1:$OPENCODE_PORT ($mode)...")
            val proxyPrefix = if (useTor) {
                "export HTTP_PROXY=socks5h://127.0.0.1:$port " +
                    "HTTPS_PROXY=socks5h://127.0.0.1:$port " +
                    "ALL_PROXY=socks5h://127.0.0.1:$port " +
                    "NO_PROXY=127.0.0.1,localhost " +
                    "http_proxy=socks5h://127.0.0.1:$port " +
                    "https_proxy=socks5h://127.0.0.1:$port " +
                    "all_proxy=socks5h://127.0.0.1:$port " +
                    "no_proxy=127.0.0.1,localhost; "
            } else ""
            try {
                val proc = buildShellProcessBuilder(
                    "${proxyPrefix}exec opencode serve --hostname 127.0.0.1 --port $OPENCODE_PORT"
                ).start()
                opencodeProcess = proc
                isOpencodeRunning = true
                streamProcessLogs(proc, "[opencode] ") {
                    if (opencodeProcess === proc) {
                        opencodeProcess = null
                        isOpencodeRunning = false
                    }
                }
            } catch (e: Throwable) {
                isOpencodeRunning = false
                onLog("[opencode][error] ${e.message}")
            }
        }
    }

    suspend fun startZeroCodeServer() = withContext(Dispatchers.IO) {
        extractBundledAssets()
        synchronized(serverProcLock) {
            stopZeroCodeServerLocked()
            val gen = adoptedServerGen
            onStatus("Запуск server.py...", false)
            if (isPortListening(ZEROCODE_PORT)) {
                if (waitForPortClosed(ZEROCODE_PORT, 4500)) {
                    // Port released by our previous process.
                } else if (isZeroCodeHealthy()) {
                    onLog("[server] Reusing already running server.py on 127.0.0.1:$ZEROCODE_PORT")
                    isServerRunning = true
                    onStatus("ZeroCode работает", true)
                    monitorAdoptedServer(gen)
                    return@withContext
                } else {
                    onLog("[server][warn] Порт $ZEROCODE_PORT всё ещё занят, пробуем запустить заново...")
                    waitForPortClosed(ZEROCODE_PORT, 5000)
                }
            }
            onLog("[server] Starting ZeroCode server.py on 127.0.0.1:$ZEROCODE_PORT...")
            val cmd = if (getProotBinary() != null && isRootfsInstalled()) {
                "exec python3 /root/zerocode/server.py"
            } else {
                "python3 ${File(fallbackZerocodeDir, "server.py").absolutePath}"
            }
            try {
                val proc = buildShellProcessBuilder(cmd).start()
                serverProcess = proc
                isServerRunning = true
                onStatus("ZeroCode работает", true)
                streamProcessLogs(proc, "[server] ") {
                    if (serverProcess === proc) {
                        serverProcess = null
                        isServerRunning = false
                        onStatus("Server остановлен", false)
                    }
                }
            } catch (e: Throwable) {
                isServerRunning = false
                onStatus("Ошибка запуска", false)
                onLog("[server][error] ${e.message}")
            }
        }
    }

    private fun streamProcessLogs(proc: Process, prefix: String, onExit: () -> Unit) {
        Thread {
            try {
                readProcessOutputBounded(proc.inputStream, prefix)
            } catch (_: Exception) {
            } finally {
                onExit()
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun killProc(p: Process?) {
        if (p == null) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                p.destroyForcibly()
            } else {
                p.destroy()
            }
        } catch (_: Exception) {
        }
        try {
            if (!p.waitFor(1200, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                try {
                    p.destroyForcibly()
                } catch (_: Exception) {
                }
                p.waitFor(800, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        } catch (_: Exception) {
        }
    }

    private fun stopOpencodeLocked() {
        adoptedOpencodeGen++
        val p = opencodeProcess
        opencodeProcess = null
        isOpencodeRunning = false
        killProc(p)
    }

    fun stopOpencode() {
        synchronized(opencodeProcLock) {
            stopOpencodeLocked()
        }
    }

    private fun stopZeroCodeServerLocked() {
        adoptedServerGen++
        val p = serverProcess
        serverProcess = null
        isServerRunning = false
        killProc(p)
    }

    fun stopZeroCodeServer() {
        synchronized(serverProcLock) {
            stopZeroCodeServerLocked()
        }
    }

    fun stopAll() {
        stopOpencode()
        stopZeroCodeServer()
        stopTor()
        stopWarp()
    }
}
