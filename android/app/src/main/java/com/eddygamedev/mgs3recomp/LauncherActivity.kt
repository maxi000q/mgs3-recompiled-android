package com.eddygamedev.mgs3recomp

import android.Manifest
import android.app.Activity
import android.app.NativeActivity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FileWriter
import java.io.PrintWriter
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.Inflater

class LauncherActivity : Activity() {

    private class DiscInfo(val name: String, val size: Long)

    private companion object {
        const val PICK_ISO_REQUEST = 1001
        const val STORAGE_REQUEST = 1002

        const val ZLIB_OFFSET = 0x1004
        const val PAYLOAD_VADDR = 0x100000
        const val ENTRY_POINT = 0x100024

        const val SECTOR = 2048
        const val COPY_BUFFER_BYTES = 8 shl 20
        const val COPY_REPORT_BYTES = 64L shl 20
    }

    private lateinit var statusText: TextView
    private lateinit var selectButton: Button
    private lateinit var grantButton: Button
    private var importing = false
    private var runLog: PrintWriter? = null
    private var runLogFile: File? = null

    private val gameDir: File by lazy {
        File(getExternalFilesDir(null), "game").apply { mkdirs() }
    }
    private val workDir: File by lazy {
        File(filesDir, "game").apply { mkdirs() }
    }

    private val discFile: File get() = File(gameDir, "disc.iso")
    private val bootFile: File get() = File(workDir, "boot.elf")
    private val analysisFile: File get() = File(gameDir, "MGS3_analysis.elf")
    private val sourceInfoFile: File get() = File(gameDir, "source_info.txt")
    private val runLogMarkerFile: File get() = File(gameDir, "runtime_log_path.txt")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        ensureRunLog()
        requestStorageIfNeeded()
        refreshUi(initialStatus())
    }

    override fun onResume() {
        super.onResume()
        ensureRunLog()
        if (!importing) {
            refreshUi(initialStatus())
        }
    }

    override fun onDestroy() {
        runLog?.close()
        runLog = null
        super.onDestroy()
    }

    private fun initialStatus(): String {
        val storageGranted = hasSharedStorage()
        if (!storageGranted) {
            return "Grant storage access so game logs can be saved, then select your disc image"
        }
        val ready = analysisFile.exists() && discFile.exists()
        return if (ready) "Disc image imported, select it again to play"
        else "Select your game disc image to start the game"
    }

    private fun buildUi() {
        val pad = (resources.displayMetrics.density * 16).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#101018"))
            setPadding(pad * 2, pad * 2, pad * 2, pad * 2)
        }

        val title = TextView(this).apply {
            text = "Metal Gear Solid 3 Native Android Port"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        statusText = TextView(this).apply {
            setTextColor(Color.parseColor("#9fd0ff"))
            textSize = 14f
            setPadding(0, pad, 0, pad)
        }

        grantButton = Button(this).apply {
            text = "Grant storage access"
            setOnClickListener { grantStorageAccess() }
        }

        selectButton = Button(this).apply {
            text = "Select disc image"
            setOnClickListener { pickIso() }
        }

        val note = TextView(this).apply {
            text = ("Your disc image is copied into this app's private storage and streamed in place, " +
                    "no game data is included with this app and a legally obtained dump of your own " +
                    "disc is required, logs are saved automatically as txt files in the mgs3 folder " +
                    "of device storage for every run")
            textSize = 12f
            setTextColor(Color.GRAY)
            setPadding(0, pad, 0, 0)
        }

        root.addView(title)
        root.addView(statusText)
        root.addView(grantButton)
        root.addView(selectButton)
        root.addView(note)
        setContentView(root)
    }

    private fun refreshUi(message: String) {
        val storageGranted = hasSharedStorage()
        grantButton.visibility = if (storageGranted) Button.GONE else Button.VISIBLE
        selectButton.isEnabled = storageGranted && !importing
        statusText.text = if (storageGranted) message else initialStatus()
    }

    private fun hasSharedStorage(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                    PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestStorageIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                STORAGE_REQUEST
            )
        }
    }

    private fun grantStorageAccess() {
        log("Storage access requested")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (t: Throwable) {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                )
            }
        } else {
            requestPermissions(
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                STORAGE_REQUEST
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != STORAGE_REQUEST) return
        if (grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            log("Storage access granted")
        } else {
            log("Storage access denied")
            Toast.makeText(
                this,
                "Storage access is required so game logs can be saved",
                Toast.LENGTH_LONG
            ).show()
        }
        if (!importing) {
            refreshUi(initialStatus())
        }
    }

    private fun sharedLogDir(): File {
        return File(Environment.getExternalStorageDirectory(), "mgs3")
    }

    private fun openRunLogIn(dir: File): Boolean {
        return try {
            if (!dir.exists() && !dir.mkdirs()) return false
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val path = File(dir, "mgs3_log_$stamp.txt")
            val writer = PrintWriter(FileWriter(path, true), true)
            writer.println("MGS3 Recompiled launcher log")
            writer.println(
                "Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}"
            )
            runLog?.close()
            runLog = writer
            runLogFile = path
            writer.println("[${logStamp()}] Launcher started, log file ${path.absolutePath}")
            true
        } catch (t: Throwable) {
            false
        }
    }

    private fun ensureRunLog() {
        if (hasSharedStorage()) {
            val shared = sharedLogDir()
            val current = runLogFile
            if (current != null && current.parentFile?.absolutePath == shared.absolutePath) return
            if (openRunLogIn(shared)) return
        }
        if (runLogFile == null) {
            openRunLogIn(File(getExternalFilesDir(null), "mgs3"))
        }
    }

    private fun logStamp(): String {
        return SimpleDateFormat("HHmmss", Locale.US).format(Date())
    }

    private fun log(message: String) {
        runLog?.println("[${logStamp()}] $message")
    }

    private fun pickIso() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, PICK_ISO_REQUEST)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_ISO_REQUEST || resultCode != RESULT_OK || data?.data == null) return
        importDisc(data.data!!)
    }

    private fun queryDiscInfo(uri: Uri): DiscInfo {
        var name = ""
        var size = -1L
        try {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                        name = cursor.getString(nameIndex) ?: ""
                    }
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                        size = cursor.getLong(sizeIndex)
                    }
                }
            }
        } catch (t: Throwable) {
        }
        return DiscInfo(name, size)
    }

    private fun isSameDiscImported(info: DiscInfo): Boolean {
        if (info.name.isEmpty() || info.size <= 0L) return false
        if (!discFile.exists() || !analysisFile.exists() || !sourceInfoFile.exists()) return false
        if (discFile.length() != info.size) return false
        val saved = try {
            sourceInfoFile.readLines()
        } catch (t: Throwable) {
            emptyList()
        }
        return saved.isNotEmpty() && saved[0] == info.name
    }

    private fun progressText(copied: Long, total: Long): String {
        val copiedMb = copied / (1024L * 1024L)
        return if (total > 0) {
            "Copying disc image, $copiedMb MB of ${total / (1024L * 1024L)} MB"
        } else {
            "Copying disc image, $copiedMb MB"
        }
    }

    private fun importDisc(uri: Uri) {
        importing = true
        refreshUi("Reading selected disc image")
        Thread {
            try {
                val info = queryDiscInfo(uri)
                log("Disc selected, ${info.name}, ${info.size} bytes")
                if (isSameDiscImported(info)) {
                    log("Disc already imported, skipping import")
                } else {
                    runOnUiThread { refreshUi("Copying disc image") }
                    log("Copying disc image")
                    copyUriToFile(uri, discFile) { copied, total ->
                        runOnUiThread { refreshUi(progressText(copied, total)) }
                    }
                    runOnUiThread { refreshUi("Extracting boot executable from ISO") }
                    log("Extracting boot executable from ISO")
                    val boot = extractBootElf(discFile, workDir)
                    runOnUiThread { refreshUi("Building boot ELF") }
                    log("Building boot ELF")
                    buildAnalysisElf(boot, analysisFile)
                    try {
                        sourceInfoFile.writeText("${info.name}\n${info.size}\n")
                    } catch (t: Throwable) {
                    }
                    log("Disc imported, boot ELF ${analysisFile.length()} bytes")
                }
                runOnUiThread {
                    importing = false
                    refreshUi("Starting game")
                    startGame()
                }
            } catch (t: Throwable) {
                log("Import failed, ${t.message}")
                runOnUiThread {
                    importing = false
                    refreshUi("Import failed, ${t.message}")
                    Toast.makeText(this, "Import failed, ${t.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun startGame() {
        if (!analysisFile.exists() || !discFile.exists()) {
            refreshUi("Select your game disc image to start the game")
            return
        }
        try {
            runLogMarkerFile.writeText(runLogFile?.absolutePath ?: "")
        } catch (t: Throwable) {
        }
        log("Starting game")
        startActivity(Intent(this, NativeActivity::class.java))
    }

    private fun copyUriToFile(uri: Uri, target: File, onProgress: (Long, Long) -> Unit) {
        val afd = contentResolver.openAssetFileDescriptor(uri, "r")
            ?: error("Cannot open the selected file")
        val total = if (afd.length > 0) afd.length else -1L
        val rawFd = afd.fileDescriptor
        afd.parcelFileDescriptor.detachFd()
        FileInputStream(rawFd).use { source ->
            val input = source.channel
            RandomAccessFile(target, "rw").use { raf ->
                if (total > 0) raf.setLength(total)
                val output = raf.channel
                val buffer = ByteBuffer.allocateDirect(COPY_BUFFER_BYTES)
                var copied = 0L
                var lastReport = 0L
                while (true) {
                    buffer.clear()
                    if (total > 0 && total - copied < COPY_BUFFER_BYTES) {
                        buffer.limit((total - copied).toInt())
                    }
                    var endOfInput = false
                    while (buffer.hasRemaining()) {
                        if (input.read(buffer) < 0) {
                            endOfInput = true
                            break
                        }
                    }
                    buffer.flip()
                    while (buffer.hasRemaining()) output.write(buffer)
                    copied += buffer.position()
                    if (total > 0 && copied - lastReport >= COPY_REPORT_BYTES) {
                        lastReport = copied
                        onProgress(copied, total)
                    }
                    if (endOfInput) break
                    if (total > 0 && copied >= total) break
                }
                if (total > 0 && copied < total) error("Disc image copy ended early")
            }
        }
    }

    private class DirEntry(val extent: Int, val size: Int, val isDir: Boolean, val name: String)

    private fun readSector(raf: RandomAccessFile, sector: Int): ByteArray {
        raf.seek(sector.toLong() * SECTOR)
        val buf = ByteArray(SECTOR)
        raf.readFully(buf)
        return buf
    }

    private fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun parseDirRecord(data: ByteArray, offset: Int): DirEntry? {
        val len = data[offset].toInt() and 0xFF
        if (len == 0) return null
        val extent = le32(data, offset + 2)
        val size = le32(data, offset + 10)
        val flags = data[offset + 25].toInt()
        val nameLen = data[offset + 32].toInt() and 0xFF
        val name = String(data, offset + 33, nameLen, Charsets.US_ASCII)
        return DirEntry(extent, size, (flags and 2) != 0, name)
    }

    private fun readDir(raf: RandomAccessFile, extent: Int, size: Int): List<DirEntry> {
        raf.seek(extent.toLong() * SECTOR)
        val data = ByteArray(size)
        raf.readFully(data)
        val out = ArrayList<DirEntry>()
        var pos = 0
        while (pos < data.size) {
            val recLen = data[pos].toInt() and 0xFF
            if (recLen == 0) {
                pos = ((pos / SECTOR) + 1) * SECTOR
                continue
            }
            parseDirRecord(data, pos)?.let { out.add(it) }
            pos += recLen
        }
        return out
    }

    private fun lookup(raf: RandomAccessFile, root: DirEntry, path: String): DirEntry? {
        var node = root
        val parts = path.replace("\\", "/").split("/").filter { it.isNotEmpty() }
        for (rawPart in parts) {
            val part = rawPart.uppercase()
            var found: DirEntry? = null
            for (entry in readDir(raf, node.extent, node.size)) {
                val n = entry.name.uppercase()
                if (n == part || n.startsWith("$part;")) {
                    found = entry
                    break
                }
            }
            node = found ?: return null
        }
        return node
    }

    private fun parseBoot2(cnf: String): String? {
        for (line in cnf.lines()) {
            val t = line.trim()
            if (t.startsWith("BOOT2")) {
                val value = t.substringAfter('=').trim().trimEnd(';').trim()
                return value
                    .removePrefix("cdrom0:\\")
                    .removePrefix("cdrom0:/")
                    .replace("\\", "/")
            }
        }
        return null
    }

    private fun readRange(raf: RandomAccessFile, extent: Int, size: Int): ByteArray {
        raf.seek(extent.toLong() * SECTOR)
        val data = ByteArray(size)
        raf.readFully(data)
        return data
    }

    private fun copyRange(raf: RandomAccessFile, extent: Int, size: Int, out: File) {
        raf.seek(extent.toLong() * SECTOR)
        FileOutputStream(out).use { fos ->
            val buf = ByteArray(1 shl 20)
            var remaining = size
            while (remaining > 0) {
                val chunk = minOf(buf.size, remaining)
                raf.readFully(buf, 0, chunk)
                fos.write(buf, 0, chunk)
                remaining -= chunk
            }
        }
    }

    private fun extractBootElf(iso: File, outDir: File): File {
        outDir.mkdirs()
        RandomAccessFile(iso, "r").use { raf ->
            val pvd = readSector(raf, 16)
            val id = String(pvd, 1, 5, Charsets.US_ASCII)
            require(id == "CD001") { "Not a valid ISO9660 image" }
            val root = parseDirRecord(pvd, 156) ?: error("ISO root directory missing")

            val cnf = lookup(raf, root, "SYSTEM.CNF")
                ?: error("SYSTEM.CNF not found, is this a PS2 disc?")
            val cnfText = String(readRange(raf, cnf.extent, cnf.size), Charsets.US_ASCII)
            val bootPath = parseBoot2(cnfText) ?: error("BOOT2 line missing in SYSTEM.CNF")

            val boot = lookup(raf, root, bootPath)
                ?: error("Boot file $bootPath not found on disc")
            val out = File(outDir, "boot.elf")
            copyRange(raf, boot.extent, boot.size, out)
            return out
        }
    }

    private fun buildAnalysisElf(boot: File, out: File) {
        val bootBytes = boot.readBytes()
        require(bootBytes.size > ZLIB_OFFSET + 16) { "Boot ELF too small" }
        require(
            bootBytes[0] == 0x7F.toByte() && bootBytes[1] == 'E'.code.toByte() &&
                bootBytes[2] == 'L'.code.toByte() && bootBytes[3] == 'F'.code.toByte()
        ) { "Boot file is not an ELF" }

        val inflater = Inflater()
        inflater.setInput(bootBytes, ZLIB_OFFSET, bootBytes.size - ZLIB_OFFSET)
        val payload = ByteArrayOutputStream(1 shl 20)
        val buf = ByteArray(1 shl 16)
        try {
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n > 0) {
                    payload.write(buf, 0, n)
                } else if (inflater.needsInput()) {
                    error("Truncated zlib stream in boot executable")
                }
            }
        } finally {
            inflater.end()
        }
        val image = payload.toByteArray()
        require(image.size > ENTRY_POINT - PAYLOAD_VADDR) {
            "Payload in boot executable is too small to boot"
        }

        val eFlags = le32(bootBytes, 36)

        out.parentFile?.mkdirs()
        FileOutputStream(out).use { it.write(makeAnalysisElfBytes(image, eFlags)) }
    }

    private fun makeAnalysisElfBytes(image: ByteArray, eFlags: Int): ByteArray {
        val ehSize = 52
        val phEntSize = 32
        val phNum = 1
        val shEntSize = 40
        val shNum = 3
        val phOff = ehSize
        val dataOff = phOff + phNum * phEntSize
        val shstrtab = byteArrayOf(
            0, '.'.code.toByte(), 't'.code.toByte(), 'e'.code.toByte(), 'x'.code.toByte(), 't'.code.toByte(), 0,
            '.'.code.toByte(), 's'.code.toByte(), 'h'.code.toByte(), 's'.code.toByte(), 't'.code.toByte(),
            'r'.code.toByte(), 't'.code.toByte(), 'a'.code.toByte(), 'b'.code.toByte(), 0
        )
        var shOff = dataOff + image.size + shstrtab.size
        val pad = (4 - (shOff % 4)) % 4
        shOff += pad

        val b = ByteBuffer.allocate(shOff + shNum * shEntSize).order(ByteOrder.LITTLE_ENDIAN)

        b.put(0x7F.toByte())
        b.put('E'.code.toByte())
        b.put('L'.code.toByte())
        b.put('F'.code.toByte())
        b.put(1)
        b.put(1)
        b.put(1)
        b.put(0)
        b.put(0)
        repeat(7) { b.put(0) }
        b.putShort(2)
        b.putShort(8)
        b.putInt(1)
        b.putInt(ENTRY_POINT)
        b.putInt(phOff)
        b.putInt(shOff)
        b.putInt(eFlags)
        b.putShort(ehSize.toShort())
        b.putShort(phEntSize.toShort())
        b.putShort(phNum.toShort())
        b.putShort(shEntSize.toShort())
        b.putShort(shNum.toShort())
        b.putShort(2)

        b.putInt(1)
        b.putInt(0)
        b.putInt(PAYLOAD_VADDR)
        b.putInt(PAYLOAD_VADDR)
        b.putInt(image.size)
        b.putInt(image.size)
        b.putInt(7)
        b.putInt(0x1000)

        b.put(image)
        b.put(shstrtab)
        repeat(pad) { b.put(0) }

        repeat(shEntSize) { b.put(0) }

        b.putInt(1)
        b.putInt(1)
        b.putInt(6)
        b.putInt(PAYLOAD_VADDR)
        b.putInt(dataOff)
        b.putInt(image.size)
        b.putInt(0)
        b.putInt(4)
        b.putInt(0)
        b.putInt(0)

        b.putInt(7)
        b.putInt(3)
        b.putInt(0)
        b.putInt(0)
        b.putInt(dataOff + image.size)
        b.putInt(shstrtab.size)
        b.putInt(0)
        b.putInt(1)
        b.putInt(0)
        b.putInt(0)

        check(b.remaining() == 0) { "ELF builder size mismatch" }
        return b.array()
    }
}
