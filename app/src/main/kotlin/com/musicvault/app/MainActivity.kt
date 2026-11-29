package com.musicvault.app

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.musicvault.app.ui.MusicVaultTheme

/**
 * Stato osservabile mostrato nella scheda "Stato".
 */
private data class MusicVaultUiState(
    val pythonVersion: String = "-",
    val ytDlpVersion: String = "-",
    val format: String = VaultPrefs.FORMAT_AUDIO,
    val engineError: String? = null
)

/**
 * UI di stato e configurazione di MusicVault, realizzata in Jetpack Compose.
 *
 * L'app e' un plugin autonomo: esiste per
 *  1. esporre il VaultService del protocollo MusicVault;
 *  2. conservare la configurazione locale (formato Audio/Video);
 *  3. mostrare lo stato del runtime Python/yt-dlp e un log degli eventi.
 *
 * Consegna dei file: gli host attuali richiedono SEMPRE la modalita'
 * handoff, quindi l'app non richiede piu' il permesso "Tutti i file". La
 * scrittura diretta (direct) resta solo come compatibilita' legacy: se il
 * target non e' scrivibile il plugin degrada automaticamente a handoff.
 *
 * Lo stato osservato da Compose e' [uiState] + [VaultEventLog]: gli eventi del
 * VaultService vengono persistiti e mostrati nella home, anche se l'app viene
 * aperta quando il salvataggio e' gia' in corso.
 */
class MainActivity : ComponentActivity() {

    private var uiState by mutableStateOf(MusicVaultUiState())

    // Permesso notifiche (Android 13+): serve per la notifica del foreground service
    private val notificationsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            // Nessun aggiornamento necessario: il canale esiste gia'.
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        VaultEventLog.ensureLoaded(this)

        setContent {
            // Log persistente: include anche gli eventi avvenuti mentre la home
            // non era aperta (es. "Salvataggio in corso...").
            val events by VaultEventLog.entries.collectAsState()
            MusicVaultTheme {
                MusicVaultScreen(
                    state = uiState,
                    events = events,
                    onCheckRuntime = { refreshStatus(startEngine = true) },
                    onFormatChange = { value -> setFormat(value) },
                    onClearLog = { VaultEventLog.clear(this) }
                )
            }
        }

        refreshStatus(startEngine = true)
        requestNotificationsIfNeeded()

        // Evita la riga duplicata alla ricreazione dell'Activity (rotazione).
        if (savedInstanceState == null) {
            VaultEventLog.append(this, getString(R.string.local_event_started, VaultProtocol.PROTOCOL_VERSION))
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus(startEngine = false)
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
            engineError = engineError
        )
    }

    private fun setFormat(value: String) {
        VaultPrefs.setFormat(this, value)
        VaultEventLog.append(this, getString(R.string.local_event_format, value))
        refreshStatus(startEngine = false)
    }

    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificationsLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

// -------------------------------------------------------------------------
// UI Compose
// -------------------------------------------------------------------------

@Composable
private fun MusicVaultScreen(
    state: MusicVaultUiState,
    events: List<VaultLogEntry>,
    onCheckRuntime: () -> Unit,
    onFormatChange: (String) -> Unit,
    onClearLog: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(modifier = Modifier.fillMaxSize()) {

            HeroHeader()

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                RuntimeCard(state = state, onCheckRuntime = onCheckRuntime)
                FormatCard(selected = state.format, onFormatChange = onFormatChange)
                HowItWorksCard()
                LogCard(events = events, onClearLog = onClearLog)
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun HeroHeader() {
    val gradient = Brush.linearGradient(
        listOf(
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.secondaryContainer
        )
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(bottomStart = 28.dp, bottomEnd = 28.dp))
            .background(gradient)
            .statusBarsPadding()
            .padding(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 22.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 2.dp,
                shadowElevation = 3.dp
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_launcher_foreground),
                    contentDescription = null,
                    modifier = Modifier.padding(10.dp).size(40.dp)
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.main_title),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
                Text(
                    text = stringResource(R.string.main_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(10.dp))
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.65f)
            ) {
                Text(
                    text = "Proto v${VaultProtocol.PROTOCOL_VERSION}",
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }
    }
}

@Composable
private fun RuntimeCard(state: MusicVaultUiState, onCheckRuntime: () -> Unit) {
    val ready = state.engineError == null && state.pythonVersion != "-"
    val statusColor = when {
        state.engineError != null -> MaterialTheme.colorScheme.error
        ready -> Color(0xFF2E7D32)
        else -> MaterialTheme.colorScheme.outline
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .background(statusColor, CircleShape)
                )
                Spacer(Modifier.width(10.dp))
                SectionTitle(stringResource(R.string.status_header), modifier = Modifier.weight(1f))
                TextButton(onClick = onCheckRuntime) {
                    Text(stringResource(R.string.button_check))
                }
            }

            StatusLine(stringResource(R.string.status_python, state.pythonVersion))
            StatusLine(stringResource(R.string.status_ytdlp, state.ytDlpVersion))
            StatusLine(
                stringResource(
                    R.string.status_abis,
                    PythonEngine.SUPPORTED_ABIS.joinToString()
                )
            )

            state.engineError?.let { error ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.errorContainer
                ) {
                    Text(
                        text = stringResource(R.string.status_engine, error),
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }
        }
    }
}

@Composable
private fun FormatCard(selected: String, onFormatChange: (String) -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SectionTitle(stringResource(R.string.format_header))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FormatOption(
                    title = stringResource(R.string.format_audio),
                    description = stringResource(R.string.format_audio_hint),
                    selected = selected == VaultPrefs.FORMAT_AUDIO,
                    onClick = { onFormatChange(VaultPrefs.FORMAT_AUDIO) },
                    modifier = Modifier.weight(1f)
                )
                FormatOption(
                    title = stringResource(R.string.format_video),
                    description = stringResource(R.string.format_video_hint),
                    selected = selected == VaultPrefs.FORMAT_VIDEO,
                    onClick = { onFormatChange(VaultPrefs.FORMAT_VIDEO) },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun FormatOption(
    title: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(18.dp)
    Surface(
        modifier = modifier.clip(shape).clickable(onClick = onClick),
        shape = shape,
        color = if (selected) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        border = BorderStroke(
            width = if (selected) 2.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.outlineVariant
        )
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                else MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun HowItWorksCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
        )
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SectionTitle(stringResource(R.string.how_it_works_header))
            StepRow(1, stringResource(R.string.how_it_works_step1))
            StepRow(2, stringResource(R.string.how_it_works_step2))
            StepRow(3, stringResource(R.string.how_it_works_step3))
        }
    }
}

@Composable
private fun StepRow(number: Int, text: String) {
    Row(verticalAlignment = Alignment.Top) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .background(MaterialTheme.colorScheme.primary, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = number.toString(),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimary
            )
        }
        Spacer(Modifier.width(12.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun LogCard(events: List<VaultLogEntry>, onClearLog: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionTitle(stringResource(R.string.log_header), modifier = Modifier.weight(1f))
                if (events.isNotEmpty()) {
                    TextButton(onClick = onClearLog) {
                        Text(stringResource(R.string.log_clear))
                    }
                }
            }

            if (events.isEmpty()) {
                Text(
                    text = stringResource(R.string.log_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        events.take(MAX_LOG_ROWS).forEach { entry ->
                            LogRow(entry)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LogRow(entry: VaultLogEntry) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Text(
            text = entry.time,
            modifier = Modifier.width(64.dp),
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = entry.message,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

private const val MAX_LOG_ROWS = 30

@Composable
private fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier,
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
