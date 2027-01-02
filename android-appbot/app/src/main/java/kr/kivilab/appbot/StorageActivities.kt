package kr.kivilab.appbot

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Transparent hop to the system folder picker. The label (documents, downloads, or any name) comes
 * in as an intent extra; the folder the owner picks is persisted by SafStore under that label.
 */
class SafGrantActivity : ComponentActivity() {
    private var label = "documents"

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            SafStore.saveGrant(applicationContext, label, uri)
            SafStore.clearGrantNotice(applicationContext)
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        label = intent.getStringExtra("label")?.lowercase()?.takeIf { it.isNotBlank() } ?: "documents"
        picker.launch(SafStore.pickerHint(label))
    }
}

/** One-tap runtime permission request for a short name from DevicePerms (notifications, media_images, ...). */
class PermRequestActivity : ComponentActivity() {
    private val request = registerForActivityResult(ActivityResultContracts.RequestPermission()) { finish() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val permission = DevicePerms.resolve(intent.getStringExtra("name").orEmpty())
        if (permission == null) finish() else request.launch(permission)
    }

    /** The dialog closed (granted, denied or dismissed): releases the in-progress guard. */
    override fun finish() {
        PermAutoRequest.finished()
        super.finish()
    }

    /** Backup release when the activity is destroyed without going through finish(). */
    override fun onDestroy() {
        PermAutoRequest.finished()
        super.onDestroy()
    }
}
