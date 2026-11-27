package com.musicvault.app

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.musicvault.app.ui.MusicVaultTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Stato osservabile mostrato nella scheda "Stato".
 */
private data class MusicVaultUiState(
    val pythonVersion: String = "-",
    val ytDlpVersion: String = "-",
    val format: String = VaultPrefs.FORMAT_AUDIO,
    val storageGranted: Boolean = false,
    val engineError: String? = null
)

/**
 * UI di stato e configurazione di MusicVault, realizzata in Jetpack Compose.
 *
 * L'app e' un plugin autonomo: esiste per
 *  1. esporre il VaultService del protocollo MusicVault;
 *  2. richiedere il permesso "Tutti i file" necessario alla scrittura
 *     diretta (modalita' direct) nella cartella indicata dall'app host;
 *  3. conservare la configurazione locale (formato Audio/Video);
 *  4. mostrare lo stato del runtime Python/yt-dlp e un log degli eventi.
 *
 * Lo stato osservato da Compose e' [uiState] + [eventLog]; gli eventi locali
 * del VaultService arrivano via broadcast e vengono solo accodati al log.
 */
class MainActivity : ComponentActivity() {

    private var uiState by mutableStateOf(MusicVaultUiState())
    private val eventLog = mutableStateListOf<String>()

    private val localEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val text = intent?.getStringExtra(VaultProtocol.EXTRA_LOCAL_EVENT_TEXT) ?: return
            appendLog(text)
        }
    }

    // Permessi moderni via ActivityResultContracts (niente onActivityResult deprecato)
    private val allFilesSettingsLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            refreshStatus(startEngine = false)
        }

    private val legacyStorageLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refreshStatus(startEngine = false)
        }

    private val notificationsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            // Nessun aggiornamento necessario: il canale esiste gia'.
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            MusicVaultTheme {
                MusicVaultScreen(
                    state = uiState,
                    events = eventLog,
                    onCheckRuntime = { refreshStatus(startEngine = true) },
                    onFormatChange = { value -> setFormat(value) },
                    onRequestStorage = { requestStorageAccess() }
                )
            }
        }

        refreshStatus(startEngine = true)
        requestNotificationsIfNeeded()

        appendLog(getString(R.string.local_event_started, VaultProtocol.PROTOCOL_VERSION))
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(VaultProtocol.ACTION_LOCAL_EVENT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(localEventReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(localEventReceiver, filter)
        }
        refreshStatus(startEngine = false)
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(localEventReceiver)
    }

    // ---------------------------------------------------------------------
    // Logica di stato (identica alla versione precedente, solo osservabile)
    // ---------------------------------------------------------------------

    private fun refreshStatus(startEngine: Boolean) {
        var python = "-"
        var ytdlp = "-"
        var engineError: String? = null
        if (startEngine || PythonEngine.pythonVersion().isNotBlank()) {
            engineError = PythonEngine.safeStart(this)
            if (engineError == null) {
                python = PythonEngine.pythonVersion().ifBlank { "?" }
                ytdlp = PythonEngine.ytDlpVersion().ifBlank { getString(R.string.status_not_installed) }
            }
        }

        uiState = MusicVaultUiState(
            pythonVersion = python,
            ytDlpVersion = ytdlp,
            format = VaultPrefs.format(this),
            storageGranted = hasAllFilesAccess(),
            engineError = engineError
        )
    }

    private fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
            Environment.isExternalStorageManager()

    private fun setFormat(value: String) {
        VaultPrefs.setFormat(this, value)
        appendLog(getString(R.string.local_event_format, value))
        refreshStatus(startEngine = false)
    }

    private fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                allFilesSettingsLauncher.launch(intent)
            } catch (e: Exception) {
                try {
                    allFilesSettingsLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                } catch (e2: Exception) {
                    Toast.makeText(this, getString(R.string.toast_no_permissions_screen), Toast.LENGTH_LONG).show()
                }
            }
        } else {
            legacyStorageLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
            )
        }
    }

    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificationsLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun appendLog(text: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        eventLog.add(0, "[$stamp] $text")
        if (eventLog.size > MAX_LOG_LINES) eventLog.removeAt(eventLog.size - 1)
    }

    companion object {
        private const val MAX_LOG_LINES = 50
    }
}

// -------------------------------------------------------------------------
// UI Compose
// -------------------------------------------------------------------------

@Composable
private fun MusicVaultScreen(
    state: MusicVaultUiState,
    events: List<String>,
    onCheckRuntime: () -> Unit,
    onFormatChange: (String) -> Unit,
    onRequestStorage: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxSize().systemBarsPadding(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Titolo
            Text(
                text = stringResource(R.string.main_title),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
//            Text(
//                text = stringResource(R.string.main_subtitle),
//                style = MaterialTheme.typography.bodyMedium,
//                color = MaterialTheme.colorScheme.onSurfaceVariant
//            )

            StatusCard(state)

            FormatCard(state.format, onFormatChange)

            // Azioni
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onCheckRuntime) {
                    Text(stringResource(R.string.button_check))
                }
                OutlinedButton(
                    onClick = onRequestStorage,
                    enabled = !state.storageGranted
                ) {
                    Text(stringResource(R.string.button_storage))
                }
            }

            LogCard(events)

            //ProtocolCard()

            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun StatusCard(state: MusicVaultUiState) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            SectionTitle(stringResource(R.string.status_header))
            StatusLine(stringResource(R.string.status_python, state.pythonVersion))
            StatusLine(stringResource(R.string.status_ytdlp, state.ytDlpVersion))
            StatusLine(stringResource(R.string.status_format, formatLabel(state.format)))
            StatusLine(
                stringResource(
                    R.string.status_abis,
                    PythonEngine.SUPPORTED_ABIS.joinToString()
                )
            )
            StatusLine(
                stringResource(
                    R.string.status_all_files,
                    stringResource(
                        if (state.storageGranted) R.string.status_granted else R.string.status_missing
                    )
                )
            )
            state.engineError?.let {
                StatusLine(
                    stringResource(R.string.status_engine, it),
                    color = MaterialTheme.colorScheme.error
                )
            }
            if (!state.storageGranted) {
                Text(
                    text = stringResource(R.string.status_handoff_hint_1) + " " +
                        stringResource(R.string.status_handoff_hint_2),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun FormatCard(selected: String, onFormatChange: (String) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            SectionTitle(stringResource(R.string.format_header))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilterChip(
                    selected = selected == VaultPrefs.FORMAT_AUDIO,
                    onClick = { onFormatChange(VaultPrefs.FORMAT_AUDIO) },
                    label = { Text(stringResource(R.string.format_audio)) }
                )
                FilterChip(
                    selected = selected == VaultPrefs.FORMAT_VIDEO,
                    onClick = { onFormatChange(VaultPrefs.FORMAT_VIDEO) },
                    label = { Text(stringResource(R.string.format_video)) }
                )
            }
        }
    }
}

@Composable
private fun LogCard(events: List<String>) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            SectionTitle(stringResource(R.string.log_header))
            if (events.isEmpty()) {
                Text(
                    text = stringResource(R.string.log_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                SelectionContainer {
                    Text(
                        text = events.joinToString("\n"),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun ProtocolCard() {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            SectionTitle(stringResource(R.string.protocol_header))
            Text(
                text = stringResource(R.string.protocol_text),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold
    )
}

@Composable
private fun StatusLine(text: String, color: Color = Color.Unspecified) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = color
    )
}

@Composable
private fun formatLabel(format: String): String = stringResource(
    if (format == VaultPrefs.FORMAT_VIDEO) R.string.format_video else R.string.format_audio
)
