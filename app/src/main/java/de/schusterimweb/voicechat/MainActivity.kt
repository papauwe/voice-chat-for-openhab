package de.schusterimweb.voicechat

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import de.schusterimweb.voicechat.ui.chat.ChatScreen
import de.schusterimweb.voicechat.ui.settings.SettingsScreen
import de.schusterimweb.voicechat.ui.theme.OpenHabVoiceTheme

class MainActivity : ComponentActivity() {

    private val viewModel: ChatViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Widget extra: consume exactly ONCE. On configuration changes (rotation)
        // the SAME intent instance is re-delivered to the recreated activity -
        // without removing the extra, every rotation would restart the speech
        // recognition (unexpected microphone activation).
        val autoStartListening = intent.getBooleanExtra(EXTRA_AUTO_START_LISTENING, false)
        intent.removeExtra(EXTRA_AUTO_START_LISTENING)
        setContent {
            // Live theme: the accent from the settings flow applies immediately
            // after saving (no app restart needed).
            val settings by viewModel.settings.collectAsState()
            OpenHabVoiceTheme(accent = settings.appTheme) {
                var showSettings by remember { mutableStateOf(false) }

                // Widget invocation: start listening immediately on open
                if (autoStartListening) {
                    AutoStartListeningEffect(viewModel)
                }

                if (showSettings) {
                    SettingsScreen(
                        current = viewModel.settings.value,
                        onSave = { viewModel.saveSettings(it) },
                        onBack = { showSettings = false }
                    )
                } else {
                    ChatScreen(
                        viewModel = viewModel,
                        onOpenSettings = { showSettings = true }
                    )
                }
            }
        }
    }

    companion object {
        /** Extra flag from the home screen widget: start speech recognition immediately. */
        const val EXTRA_AUTO_START_LISTENING = "de.schusterimweb.voicechat.AUTO_START_LISTENING"
    }
}

/**
 * Checks the microphone permission and starts speech recognition right away.
 * Triggered by the widget extra [MainActivity.EXTRA_AUTO_START_LISTENING].
 */
@Composable
private fun AutoStartListeningEffect(viewModel: ChatViewModel) {
    val context = LocalContext.current
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) viewModel.onMicClick()
    }
    LaunchedEffect(Unit) {
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) viewModel.onMicClick()
        else permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }
}
