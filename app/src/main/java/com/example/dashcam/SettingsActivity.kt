package com.example.dashcam

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat

class SettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Settings"
        supportFragmentManager.beginTransaction()
            .replace(android.R.id.content, SettingsFragment())
            .commit()
    }

    class SettingsFragment : PreferenceFragmentCompat() {
        private val picker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                requireContext().contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                StorageManager(requireContext(), Settings(requireContext())).setUsbTree(uri)
                refreshUsbSummary()
            }
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.preferences, rootKey)
            findPreference<Preference>("usb_folder")?.setOnPreferenceClickListener { picker.launch(null); true }
            refreshUsbSummary()
        }

        private fun refreshUsbSummary() {
            val u = StorageManager(requireContext(), Settings(requireContext())).usbTree()
            findPreference<Preference>("usb_folder")?.summary =
                if (u == null) "Not set. Plug in the drive, tap here, open the drive and press \"Use this folder\"."
                else "Selected: ${Uri.decode(u.toString())}"
        }
    }
}
