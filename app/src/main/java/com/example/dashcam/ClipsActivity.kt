package com.example.dashcam

import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.text.format.Formatter
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.text.DateFormat
import java.util.Date

class ClipsActivity : AppCompatActivity() {
    private lateinit var storage: StorageManager
    private lateinit var list: ListView
    private var clips = listOf<StorageManager.Clip>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Clips"
        storage = StorageManager(this, Settings(this))
        list = ListView(this)
        val header = TextView(this).apply {
            text = "Phone folder:\n${storage.folderHint()}\n\n" +
                "Clips in the app folder don't show in Gallery. " +
                "Tap a clip and choose \"Save copy to Gallery\" to find it under Movies/DashCam."
            setPadding(32, 24, 32, 24)
            textSize = 12f
        }
        list.addHeaderView(header, null, false)
        setContentView(list)
        list.setOnItemClickListener { _, _, pos, _ ->
            val i = pos - list.headerViewsCount
            if (i in clips.indices) showActions(clips[i])
        }
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() {
        clips = try { storage.clips() } catch (e: Exception) { emptyList() }
        val labels = clips.map {
            val size = Formatter.formatShortFileSize(this, it.size)
            val whenText = DateFormat.getDateTimeInstance().format(Date(it.modified))
            "${if (it.locked) "🔒 " else ""}${it.name}\n$size · $whenText · ${it.place}"
        }
        list.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels.ifEmpty { listOf("No clips yet") })
    }

    private fun uriFor(c: StorageManager.Clip): Uri =
        c.doc?.uri ?: FileProvider.getUriForFile(this, "$packageName.fileprovider", c.file!!)

    private fun saveToGallery(c: StorageManager.Clip) {
        Thread {
            val ok = try {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, c.name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/DashCam")
                }
                val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("insert failed")
                contentResolver.openOutputStream(uri)!!.use { out ->
                    contentResolver.openInputStream(uriFor(c))!!.use { it.copyTo(out) }
                }
                true
            } catch (e: Exception) { false }
            runOnUiThread {
                Toast.makeText(this, if (ok) "Saved to Movies/DashCam" else "Could not save copy", Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private fun showActions(c: StorageManager.Clip) {
        val items = arrayOf("Play", if (c.locked) "Unlock" else "Lock (keep forever)", "Share", "Save copy to Gallery", "Delete")
        AlertDialog.Builder(this).setTitle(c.name).setItems(items) { _, i ->
            when (i) {
                0 -> startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uriFor(c), "video/mp4")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                1 -> { if (c.locked) storage.unlock(c.name) else storage.lock(c.name); refresh() }
                2 -> startActivity(Intent.createChooser(
                    Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, uriFor(c))
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share clip"))
                3 -> saveToGallery(c)
                4 -> AlertDialog.Builder(this).setMessage("Delete this clip?")
                    .setPositiveButton("Delete") { _, _ -> storage.delete(c); refresh() }
                    .setNegativeButton("Cancel", null).show()
            }
        }.show()
    }
}
