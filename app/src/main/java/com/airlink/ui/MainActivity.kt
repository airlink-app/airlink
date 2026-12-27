package com.airlink.ui

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.airlink.AirLinkApp
import com.airlink.R
import com.airlink.tile.AirLinkTile

/** Settings only. Sending and receiving happen in [PanelActivity]. */
class MainActivity : ComponentActivity() {
    private val controller get() = (application as AirLinkApp).controller

    private val photo = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null && !controller.people.setAvatar(uri)) toast("Couldn't use that picture.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bars = SystemBarStyle.light(0, 0)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        setContent {
            SettingsScreen(
                controller = controller,
                versionName = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty(),
                onSendApp = {
                    startActivity(Intent(this, PanelActivity::class.java).setAction(PanelActivity.SEND_APP))
                },
                onCheckUpdate = {
                    val page = Uri.parse("https://github.com/airlink-app/airlink/actions")
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, page)) }
                        .onFailure { toast("No browser found.") }
                },
                onPhoto = { photo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                onAddTile = ::addTile,
            )
        }
    }

    private fun addTile() {
        if (Build.VERSION.SDK_INT < 33) {
            return toast("Pull down quick settings, tap edit, then drag AirLink to the top.")
        }
        getSystemService(StatusBarManager::class.java).requestAddTileService(
            ComponentName(this, AirLinkTile::class.java), "AirLink",
            Icon.createWithResource(this, R.drawable.ic_airlink), mainExecutor,
        ) { result ->
            if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) toast("Already added.")
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
}
