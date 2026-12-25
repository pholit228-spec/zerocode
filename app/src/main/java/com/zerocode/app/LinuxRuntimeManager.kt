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
    val fallbackZerocodeDir: File = File(filesDir, "zerocode")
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
    var isInstallingOpencode: Boolean = false

    companion object {
        const val OPENCODE_PORT = 4096
        const val ZEROCODE_PORT = 8787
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

    suspend fun extractBundledAssets() = withContext(Dispatchers.IO) {
        val targets = listOf(fallbackZerocodeDir, zerocodeDir)
        for (target in targets) {
            target.mkdirs()
            copyAssetDir("zerocode", target)
            File(target, "zc-agent").takeIf { it.exists() }?.setExecutable(true, false)
            File(target, "build.sh").takeIf { it.exists() }?.setExecutable(true, false)
            File(target, "server.py").takeIf { it.exists() }?.setExecutable(true, false)
        }
        val prootLibDir = File(filesDir, "proot_lib")
        prootLibDir.mkdirs()
        try {
            copyAssetDir("proot_lib", prootLibDir)
            prootLibDir.listFiles()?.forEach { f ->
                f.setReadable(true, false)
                f.setExecutable(true, false)
            }
            onLog("[assets] proot companion libraries extracted.")
        } catch (_: Exception) {
        }
        onLog("[assets] zerocode files extracted.")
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
        if (!root.exists()) return 0
        var removed = 0
        val toDelete = mutableListOf<File>()
        root.walkTopDown().forEach { f ->
            if (f.name == "PaxHeaders") {
                toDelete.add(f)
            }
        }
        for (dir in toDelete.sortedByDescending { it.absolutePath.length }) {
            if (dir.exists() && dir.deleteRecursively()) {
                removed++
            }
        }
        return removed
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
        } catch (e: Exception) {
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
            ProcessBuilder(
                proot.absolutePath,
                "--link2symlink",
                "--kill-on-exit",
                "--sysvipc",
                "-0",
                "-r", rootfsDir.absolutePath,
                "-b", "/dev",
                "-b", "/proc",
                "-b", "/sys",
                "-w", "/root/workspace",
                "/usr/bin/env",
                "-i",
                "HOME=/root",
                "TERM=xterm-256color",
                "LANG=C.UTF-8",
                "DEBIAN_FRONTEND=noninteractive",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/root/.opencode/bin",
                "ZEROCODE_SHELL=/bin/bash",
                "ZEROCODE_WORKDIR=/root/workspace",
                "OPENCODE_URL=http://127.0.0.1:$OPENCODE_PORT",
                "ZEROCODE_HOST=127.0.0.1",
                "ZEROCODE_PORT=$ZEROCODE_PORT",
                "/bin/bash", "-c", command,
            ).also {
                val env = it.environment()
                val libDir = context.applicationInfo.nativeLibraryDir
                val extraLibDir = File(filesDir, "proot_lib").absolutePath
                env["PROOT_TMP_DIR"] = prootTmpDir.absolutePath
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
                it.directory(fallbackZerocodeDir)
                it.environment()["ZEROCODE_WORKDIR"] = fallbackZerocodeDir.absolutePath
                it.environment()["OPENCODE_URL"] = "http://127.0.0.1:$OPENCODE_PORT"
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
        } catch (e: Exception) {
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
            cleanupPaxHeaders(rootfsDir)
            runCommand(
                "set -euo pipefail; " +
                    "export NO_COLOR=1 TERM=dumb; " +
                    "if ! command -v curl >/dev/null 2>&1; then " +
                    "dpkg --configure -a || true; " +
                    "apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends curl ca-certificates; " +
                    "fi; " +
                    INSTALL_OPENCODE_CMD + " --no-modify-path </dev/null || " + INSTALL_OPENCODE_CMD + " </dev/null; " +
                    "ls -la /root/.opencode/bin/ /usr/local/bin/ 2>/dev/null || true"
            )
        } finally {
            isInstallingOpencode = false
        }
    }

    suspend fun startOpencode() = withContext(Dispatchers.IO) {
        stopOpencode()
        onLog("[opencode] Starting opencode serve on 127.0.0.1:$OPENCODE_PORT...")
        try {
            val proc = buildShellProcessBuilder(
                "opencode serve --hostname 127.0.0.1 --port $OPENCODE_PORT"
            ).start()
            opencodeProcess = proc
            isOpencodeRunning = true
            streamProcessLogs(proc, "[opencode] ") {
                isOpencodeRunning = false
            }
        } catch (e: Exception) {
            isOpencodeRunning = false
            onLog("[opencode][error] ${e.message}")
        }
    }

    suspend fun startZeroCodeServer() = withContext(Dispatchers.IO) {
        stopZeroCodeServer()
        extractBundledAssets()
        cleanupPaxHeaders(rootfsDir)
        onStatus("Запуск server.py...", false)
        onLog("[server] Starting ZeroCode server.py on 127.0.0.1:$ZEROCODE_PORT...")
        val cmd = if (getProotBinary() != null && isRootfsInstalled()) {
            "python3 /root/zerocode/server.py"
        } else {
            "python3 ${File(fallbackZerocodeDir, "server.py").absolutePath}"
        }
        try {
            val proc = buildShellProcessBuilder(cmd).start()
            serverProcess = proc
            isServerRunning = true
            onStatus("ZeroCode работает", true)
            streamProcessLogs(proc, "[server] ") {
                isServerRunning = false
                onStatus("Server остановлен", false)
            }
        } catch (e: Exception) {
            isServerRunning = false
            onStatus("Ошибка запуска", false)
            onLog("[server][error] ${e.message}")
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

    fun stopOpencode() {
        try {
            opencodeProcess?.destroy()
        } catch (_: Exception) {
        }
        opencodeProcess = null
        isOpencodeRunning = false
    }

    fun stopZeroCodeServer() {
        try {
            serverProcess?.destroy()
        } catch (_: Exception) {
        }
        serverProcess = null
        isServerRunning = false
    }

    fun stopAll() {
        stopOpencode()
        stopZeroCodeServer()
    }
}
