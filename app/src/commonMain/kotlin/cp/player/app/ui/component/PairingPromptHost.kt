package cp.player.app.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BluetoothConnected
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cp.player.app.AppModel
import cp.player.app.i18n.CpStrings
import cp.player.app.i18n.cpStrings
import cp.player.app.ui.util.UiEvents
import cp.player.core.integration.IntegrationScopes
import cp.player.core.integration.PendingPairingRequest
import cp.player.core.util.currentTimeMillis
import kotlinx.coroutines.delay

/** 全局蓝牙式快速配对授权弹窗宿主（挂在 `App.kt` 根层）。 */
@Composable
fun PairingPromptHost() {
    val pending by AppModel.pendingPairingRequestsFlow.collectAsState()
    PairingRequestDialog(pending.firstOrNull() ?: return)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PairingRequestDialog(request: PendingPairingRequest) {
    val s = cpStrings()
    var selected by remember(request.requestId) { mutableStateOf(request.requestedScopes.toSet()) }
    var remaining by remember(request.requestId) {
        mutableIntStateOf(((request.expiresAt - currentTimeMillis()) / 1000L).toInt().coerceAtLeast(0))
    }
    LaunchedEffect(request.requestId, request.expiresAt) {
        while (remaining > 0) {
            delay(1000L)
            remaining = ((request.expiresAt - currentTimeMillis()) / 1000L).toInt().coerceAtLeast(0)
        }
    }
    val source = if (request.isLoopback) s.externalAccess.pairSourceLocal else s.externalAccess.pairSourceLan(request.remoteAddress)

    AlertDialog(
        onDismissRequest = { AppModel.denyPairingRequest(request.requestId) },
        icon = { Icon(pairingClientIcon(request.clientType), null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp)) },
        title = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                CpText(s.externalAccess.pairDialogTitle, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                CpText("${pairingTypeLabel(s, request.clientType)} · $source", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
        },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                CpText(s.externalAccess.pairDialogSubtitle(request.clientName), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f)) {
                    Column(Modifier.fillMaxWidth().padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        CpText(s.externalAccess.pairDialogCodeLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
                        CpText(request.formattedPairCode, style = MaterialTheme.typography.headlineMedium.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, letterSpacing = 4.sp), color = MaterialTheme.colorScheme.onSecondaryContainer)
                        CpText("${s.externalAccess.pairDialogCodeHint} · ${s.externalAccess.pairDialogExpiresIn(remaining)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.75f))
                    }
                }
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    request.requestedScopes.forEach { scope ->
                        val checked = scope in selected
                        FilterChip(selected = checked, onClick = { selected = if (checked) selected - scope else selected + scope }, label = { CpText(pairingScopeLabel(s, scope), maxLines = 1) })
                    }
                }
                if (IntegrationScopes.STREAM in selected) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
                        Icon(Icons.Rounded.GraphicEq, null, Modifier.size(16.dp).padding(top = 2.dp), tint = MaterialTheme.colorScheme.tertiary)
                        CpText(s.externalAccess.pairDialogAudioWarning, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { AppModel.denyPairingRequest(request.requestId) }) { CpText(s.externalAccess.pairDialogDeny) }
                OutlinedButton(enabled = selected.isNotEmpty(), onClick = { AppModel.approvePairingRequest(request.requestId, selected, persistent = false); UiEvents.notify("✓ ${request.clientName}") }) { CpText(s.externalAccess.pairDialogAllowOnce) }
            }
        },
        confirmButton = {
            Button(enabled = selected.isNotEmpty(), onClick = { AppModel.approvePairingRequest(request.requestId, selected, persistent = true); UiEvents.notify("✓ ${request.clientName}") }) {
                Icon(Icons.Rounded.Shield, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                CpText(s.externalAccess.pairDialogAllowTrust)
            }
        },
    )
}

internal fun pairingClientIcon(clientType: String): ImageVector = when (clientType.lowercase()) {
    "game" -> Icons.Rounded.SportsEsports
    "overlay" -> Icons.Rounded.Layers
    "ai", "mcp" -> Icons.Rounded.SmartToy
    "desktop" -> Icons.Rounded.Computer
    "mobile" -> Icons.Rounded.PhoneAndroid
    "web" -> Icons.Rounded.Public
    else -> Icons.Rounded.BluetoothConnected
}

internal fun pairingTypeLabel(s: CpStrings, clientType: String): String = when (clientType.lowercase()) {
    "game" -> s.externalAccess.pairTypeGame
    "overlay" -> s.externalAccess.pairTypeOverlay
    "ai", "mcp" -> s.externalAccess.pairTypeAi
    "desktop" -> s.externalAccess.pairTypeDesktop
    "mobile" -> s.externalAccess.pairTypeMobile
    "web" -> s.externalAccess.pairTypeWeb
    else -> s.externalAccess.pairTypeApp
}

internal fun pairingScopeLabel(s: CpStrings, scope: String): String = when (scope) {
    IntegrationScopes.CATALOG -> s.externalAccess.pairScopeCatalog
    IntegrationScopes.LIBRARY -> s.externalAccess.pairScopeLibrary
    IntegrationScopes.PLAYBACK -> s.externalAccess.pairScopePlayback
    IntegrationScopes.CONTROL -> s.externalAccess.pairScopeControl
    IntegrationScopes.STREAM -> s.externalAccess.pairScopeStream
    IntegrationScopes.MCP -> s.externalAccess.pairScopeMcp
    else -> scope
}
