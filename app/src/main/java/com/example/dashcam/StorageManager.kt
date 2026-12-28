package com.example.dashcam

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import androidx.documentfile.provider.DocumentFile
import java.io.File

/**
 * Chooses where clips are saved and does the loop-recording cleanup.
 * Order: USB drive (if selected) -> SD card -> internal memory.
 */
class StorageManager(private val ctx: Context, private val s: Settings) {

    sealed class Target {
        data class Dir(val dir: File) : Target()
        data class Saf(val dir: DocumentFile) : Target()   // USB drive, reached through Android's file picker
    }

    data class Clip(
        val name: String, val modified: Long, val size: Long, val locked: Boolean,
        val place: String, val file: File?, val doc: DocumentFile?
    )

    companion object { @Volatile private var usbSkipUntil = 0L }

    private val state = ctx.getSharedPreferences("dashcam_state", Context.MODE_PRIVATE)
    private val reserve = 1_000_000_000L   // keep 1 GB free on phone storage

    // ---- locked clips (protected from loop deletion) ----
    private fun lockedSet(): MutableSet<String> = HashSet(state.getStringSet("locked", emptySet()) ?: emptySet())
    fun isLocked(name: String) = lockedSet().contains(name)
    fun lock(name: String) { state.edit().putStringSet("locked", lockedSet().apply { add(name) }).apply() }
    fun unlock(name: String) { state.edit().putStringSet("locked", lockedSet().apply { remove(name) }).apply() }

    // ---- USB drive folder chosen by the user ----
    fun usbTree(): Uri? = state.getString("usb_tree", null)?.let { Uri.parse(it) }
    fun setUsbTree(u: Uri?) { state.edit().putString("usb_tree", u?.toString()).apply() }
    fun skipUsbForAWhile() { usbSkipUntil = SystemClock.elapsedRealtime() + 60_000 }

    private fun usbDashDir(): DocumentFile? {
        val tree = usbTree() ?: return null
        if (SystemClock.elapsedRealtime() < usbSkipUntil) return null
        return try {
            val root = DocumentFile.fromTreeUri(ctx, tree) ?: return null
            if (!root.exists() || !root.canWrite()) return null
            root.findFile("DashCam")?.takeIf { it.isDirectory } ?: root.createDirectory("DashCam")
        } catch (e: Exception) { null }
    }

    // ---- SD card / internal ----
    private fun removableRoot(): File? =
        ctx.getExternalFilesDirs(null).filterNotNull().firstOrNull {
            try {
                Environment.isExternalStorageRemovable(it) &&
                    Environment.getExternalStorageState(it) == Environment.MEDIA_MOUNTED
            } catch (e: Exception) { false }
        }

    private fun internalRoot(): File = ctx.getExternalFilesDir(null) ?: ctx.filesDir

    /**
     * Returns where to save the next clip, deleting the oldest unlocked clips if needed.
     * Null = no room anywhere.
     */
    fun prepareTarget(active: Collection<String>): Target? {
        if (s.storageMode == "usb") {
            usbDashDir()?.let { d -> if (pruneSaf(d, active)) return Target.Saf(d) }
        }
        if (s.storageMode != "internal") {
            removableRoot()?.let { tryDir(it, active) }?.let { return Target.Dir(it) }
        }
        return tryDir(internalRoot(), active)?.let { Target.Dir(it) }
    }

    private fun tryDir(base: File, active: Collection<String>): File? {
        val dir = File(base, "DashCam").apply { mkdirs() }
        if (!dir.exists()) return null
        val cap = s.capGb * 1_000_000_000L
        while (true) {
            val clips = fileClips(dir, "")
            val total = clips.sumOf { it.size }
            if (total <= cap && dir.usableSpace >= reserve) return dir
            val victim = clips.filter { !it.locked && it.name !in active }.minByOrNull { it.modified }
                ?: return if (dir.usableSpace >= reserve) dir else null
            delete(victim)
        }
    }

    /** Loop recording on the USB drive, based on the storage limit setting. */
    private fun pruneSaf(dir: DocumentFile, active: Collection<String>): Boolean {
        val cap = s.capGb * 1_000_000_000L
        while (true) {
            val files = dir.listFiles().filter { it.isFile && (it.name ?: "").endsWith(".mp4") }
            if (files.sumOf { it.length() } <= cap) return true
            // names look like back_20260101_120000.mp4, so the time part sorts oldest first
            val victim = files
                .filter { val n = it.name ?: ""; !isLocked(n) && n !in active }
                .minByOrNull { it.name?.substringAfter('_') ?: "" }
                ?: return true   // only locked or active clips left; keep recording
            val n = victim.name ?: ""
            if (!victim.delete()) return false
            unlock(n)
        }
    }

    /** Called when a drive reports it is full: frees about [bytes] by deleting the oldest unlocked clips. */
    fun makeRoom(bytes: Long) {
        var freed = 0L
        for (c in clips().filter { !it.locked }.sortedBy { it.modified }) {
            if (freed >= bytes) break
            freed += c.size
            delete(c)
        }
    }

    // ---- listing ----
    private fun fileClips(dir: File, place: String): List<Clip> =
        (dir.listFiles { f -> f.extension == "mp4" } ?: emptyArray()).map {
            Clip(it.name, it.lastModified(), it.length(), isLocked(it.name), place, it, null)
        }

    fun clips(): List<Clip> {
        val result = ArrayList<Clip>()
        for (root in ctx.getExternalFilesDirs(null).filterNotNull()) {
            val sd = try { Environment.isExternalStorageRemovable(root) } catch (e: Exception) { false }
            result += fileClips(File(root, "DashCam"), if (sd) "SD card" else "Internal")
        }
        result += fileClips(File(ctx.filesDir, "DashCam"), "Internal")
        try {
            usbDashDir()?.listFiles()?.filter { it.isFile && it.name?.endsWith(".mp4") == true }?.forEach {
                val n = it.name ?: return@forEach
                result += Clip(n, it.lastModified(), it.length(), isLocked(n), "USB drive", null, it)
            }
        } catch (e: Exception) { /* drive unplugged */ }
        return result.sortedByDescending { it.modified }
    }

    fun delete(c: Clip) {
        c.file?.delete()
        c.doc?.delete()
        unlock(c.name)
    }

    /** Folder shown to the user so they know where clips are saved. */
    fun folderHint(): String = File(internalRoot(), "DashCam").absolutePath
}
