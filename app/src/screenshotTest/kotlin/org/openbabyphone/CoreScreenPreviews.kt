package org.openbabyphone

import android.content.res.Configuration
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import org.openbabyphone.navigation.ConnectionHelpMode
import org.openbabyphone.service.ListenSessionError
import org.openbabyphone.service.ListenSessionState
import org.openbabyphone.service.MonitorSessionState
import org.openbabyphone.ui.theme.QuietEngineTheme
import org.openbabyphone.viewmodel.ConnectionHelpUiState
import org.openbabyphone.viewmodel.DiscoverUiState
import org.openbabyphone.viewmodel.KnownChildRow
import org.openbabyphone.viewmodel.KnownChildStatus
import org.openbabyphone.viewmodel.ListenRequest
import org.openbabyphone.viewmodel.ListenUiState
import org.openbabyphone.viewmodel.MonitorUiState
import org.openbabyphone.viewmodel.PairingFlowState
import org.openbabyphone.viewmodel.listenPresentation

@Preview(name = "compact portrait", widthDp = 360, heightDp = 720)
@Preview(name = "short landscape", widthDp = 720, heightDp = 360)
@Preview(name = "wide", widthDp = 840, heightDp = 900)
private annotation class CoreLayouts

@PreviewTest
@CoreLayouts
@Composable
fun roleChooserLayouts() {
    PreviewSurface {
        StartScreen({}, {}, onNavigateToSettings = {})
    }
}

@PreviewTest
@Preview(name = "dark", widthDp = 360, heightDp = 720, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun roleChooserDark() {
    PreviewSurface(darkTheme = true) {
        StartScreen({}, {}, onNavigateToSettings = {})
    }
}

@PreviewTest
@Preview(name = "font 1.5", widthDp = 360, heightDp = 720, fontScale = 1.5f)
@Composable
fun roleChooserLargeFont() {
    PreviewSurface {
        StartScreen({}, {}, onNavigateToSettings = {})
    }
}

@PreviewTest
@Preview(widthDp = 360, heightDp = 720)
@Composable
fun childSetup() {
    MonitorPreview(MonitorUiState(isMonitoring = false))
}

@PreviewTest
@Preview(widthDp = 360, heightDp = 720)
@Composable
fun childActive() {
    MonitorPreview(
        MonitorUiState(
            deviceName = "Nursery",
            status = "Streaming securely",
            connectedClients = 1,
            isMonitoring = true,
            sessionState = MonitorSessionState.Connected(1),
            batteryOptimizationIgnored = true
        )
    )
}

@PreviewTest
@Preview(widthDp = 360, heightDp = 720)
@Composable
fun childWaiting() {
    MonitorPreview(
        MonitorUiState(
            deviceName = "Child phone",
            status = "Waiting for parent",
            connectedClients = 0,
            isMonitoring = true,
            sessionState = MonitorSessionState.WaitingForParent,
            qrPayload = "OPENBABYPHONE:preview-waiting",
            batteryOptimizationIgnored = true
        )
    )
}

@PreviewTest
@Preview(widthDp = 360, heightDp = 720)
@Composable
fun childWarning() {
    MonitorPreview(
        MonitorUiState(
            deviceName = "Nursery",
            status = "Streaming securely",
            connectedClients = 1,
            isMonitoring = true,
            sessionState = MonitorSessionState.Connected(1),
            batteryOptimizationIgnored = true
        ),
        notificationWarning = true
    )
}

@PreviewTest
@Preview(widthDp = 360, heightDp = 720)
@Composable
fun childError() {
    MonitorPreview(
        MonitorUiState(
            terminalErrorReason = "Monitoring could not start",
            sessionState = MonitorSessionState.Error(
                org.openbabyphone.service.MonitorSessionError.Startup,
                "Monitoring could not start"
            )
        )
    )
}

@PreviewTest
@Preview(widthDp = 360, heightDp = 720)
@Composable
fun parentHomeEmpty() {
    ParentPreview(DiscoverUiState())
}

@PreviewTest
@Preview(widthDp = 360, heightDp = 720)
@Composable
fun parentHomeKnown() {
    val child = TrustedChild("child-id", "pair-id", "Nursery")
    ParentPreview(
        DiscoverUiState(
            trustedChildren = listOf(child),
            knownChildren = listOf(KnownChildRow(child, KnownChildStatus.Available, null))
        )
    )
}

@PreviewTest
@Preview(widthDp = 360, heightDp = 720)
@Composable
fun parentQrLooking() {
    ParentPreview(
        DiscoverUiState(
            pairingFlow = PairingFlowState.LookingForChild("Nursery", "child", "pair", "request")
        )
    )
}

@PreviewTest
@Preview(widthDp = 360, heightDp = 720)
@Composable
fun parentQrReady() {
    ParentPreview(
        DiscoverUiState(
            pairingFlow = PairingFlowState.Ready(
                "Nursery",
                ListenRequest("request", "child", "pair")
            )
        )
    )
}

@PreviewTest
@Preview(widthDp = 360, heightDp = 720)
@Composable
fun parentChildNotFound() {
    ParentPreview(
        DiscoverUiState(
            pairingFlow = PairingFlowState.ChildNotFound("Nursery", "child", "pair", "request")
        )
    )
}

@PreviewTest
@Preview(widthDp = 360, heightDp = 720)
@Composable
fun listenConnecting() = ListenPreview(ListenSessionState.Connecting)

@PreviewTest
@Preview(widthDp = 360, heightDp = 720)
@Composable
fun listenQuiet() = ListenPreview(ListenSessionState.Listening, quietAudioHistory())

@PreviewTest
@Preview(name = "dark", widthDp = 360, heightDp = 720, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun listenQuietDark() = ListenPreview(ListenSessionState.Listening, quietAudioHistory(), true)

@PreviewTest
@Preview(widthDp = 360, heightDp = 720)
@Composable
fun listenCueAt30Light() =
    ListenPreview(ListenSessionState.Listening, quietAudioHistory(), cueLevel = 0.3f)

@PreviewTest
@Preview(widthDp = 360, heightDp = 720)
@Composable
fun listenCueAt60Light() =
    ListenPreview(ListenSessionState.Listening, loudAudioHistory(), cueLevel = 0.6f)

@PreviewTest
@Preview(widthDp = 360, heightDp = 720)
@Composable
fun listenCueAt100Light() =
    ListenPreview(ListenSessionState.Listening, loudAudioHistory(), cueLevel = 1f)

@PreviewTest
@Preview(name = "dark", widthDp = 360, heightDp = 720, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun listenCueAt30Dark() =
    ListenPreview(ListenSessionState.Listening, quietAudioHistory(), true, cueLevel = 0.3f)

@PreviewTest
@Preview(name = "dark", widthDp = 360, heightDp = 720, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun listenCueAt60Dark() =
    ListenPreview(ListenSessionState.Listening, loudAudioHistory(), true, cueLevel = 0.6f)

@PreviewTest
@Preview(widthDp = 360, heightDp = 720, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun listenLoudDark() =
    ListenPreview(ListenSessionState.Listening, loudAudioHistory(), true, cueLevel = 1f)

@PreviewTest
@Preview(widthDp = 360, heightDp = 720)
@Composable
fun listenNoRecentAudioLight() =
    ListenPreview(ListenSessionState.Listening, quietAudioHistory(), stale = true)

@PreviewTest
@Preview(widthDp = 360, heightDp = 720, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun listenNoRecentAudioDark() =
    ListenPreview(ListenSessionState.Listening, quietAudioHistory(), true, stale = true)

@PreviewTest
@Preview(widthDp = 360, heightDp = 720)
@Composable
fun listenDisrupted() = ListenPreview(ListenSessionState.Disrupted)

@PreviewTest
@Preview(widthDp = 360, heightDp = 720)
@Composable
fun listenReconnecting() = ListenPreview(ListenSessionState.Reconnecting(2, 5))

@PreviewTest
@Preview(widthDp = 360, heightDp = 720)
@Composable
fun listenAuthenticationFailure() = ListenPreview(
    ListenSessionState.Error(ListenSessionError.Authentication, "Authentication failed")
)

@PreviewTest
@Preview(widthDp = 360, heightDp = 720, fontScale = 1.5f)
@Composable
fun listenLostLargeFont() = ListenPreview(ListenSessionState.Lost)

@PreviewTest
@Preview(widthDp = 720, heightDp = 360)
@Composable
fun connectionHelpShortLandscape() {
    PreviewSurface {
        ConnectionHelpContent(
            mode = ConnectionHelpMode.Parent,
            uiState = ConnectionHelpUiState(),
            credentialState = PendingCredentialState.None,
            childPermissionDenied = false,
            childPermissionPermanentlyDenied = false,
            onTryLastKnownConnection = {},
            onForget = {},
            onManualAddress = {},
            onWifiDirect = {},
            onPairAgain = {},
            onUseRegularWifi = {},
            onOpenAppSettings = {},
            onStartChildWifiDirect = {},
            onStopChildWifiDirect = {}
        )
    }
}

@PreviewTest
@Preview(widthDp = 840, heightDp = 900)
@Composable
fun settingsWide() {
    PreviewSurface {
        SettingsScreen(
            onNavigateBack = {},
            themeMode = ThemeMode.SYSTEM,
            onThemeModeChanged = {},
            initialKnownChildren = emptyList(),
            initialChildName = "Nursery",
            initialSensitivity = MicrophoneSensitivity.NORMAL
        )
    }
}

@PreviewTest
@Preview(name = "settings font 2.0", widthDp = 360, heightDp = 720, fontScale = 2f)
@Composable
fun settingsTwoHundredPercent() {
    PreviewSurface {
        SettingsScreen(
            onNavigateBack = {},
            themeMode = ThemeMode.SYSTEM,
            onThemeModeChanged = {},
            initialKnownChildren = emptyList(),
            initialChildName = "Nursery",
            initialSensitivity = MicrophoneSensitivity.NORMAL
        )
    }
}

@PreviewTest
@Preview(name = "QR ready font 2.0", widthDp = 360, heightDp = 720, fontScale = 2f)
@Composable
fun parentQrReadyTwoHundredPercent() {
    ParentPreview(
        DiscoverUiState(
            pairingFlow = PairingFlowState.Ready(
                "Nursery",
                ListenRequest("request", "child", "pair")
            )
        )
    )
}

@Composable
private fun MonitorPreview(
    state: MonitorUiState,
    notificationWarning: Boolean = false
) {
    PreviewSurface {
        MonitorContent(
            uiState = state,
            notificationWarning = notificationWarning,
            microphonePermissionDenied = false,
            onStartMonitoring = {},
            onStopMonitoring = {},
            onConnectionHelp = {},
            onOpenWifiSettings = {},
            onOpenAppSettings = {},
            onOpenBatteryOptimizationSettings = {}
        )
    }
}

@Composable
private fun ParentPreview(state: DiscoverUiState) {
    PreviewSurface {
        ParentHomeContent(
            uiState = state,
            onScanQr = {},
            onCannotScan = {},
            onKnownChildAction = { _, _ -> },
            onRetry = {},
            onStartListening = {},
            onConnectionHelp = {}
        )
    }
}

@Composable
private fun ListenPreview(
    sessionState: ListenSessionState,
    volume: FloatArray = floatArrayOf(),
    darkTheme: Boolean = false,
    cueLevel: Float = 0f,
    stale: Boolean = false
) {
    val resources = LocalContext.current.resources
    val now = 5_000L
    PreviewSurface(darkTheme) {
        ListenContent(
            uiState = ListenUiState(
                childDeviceName = "Nursery",
                sessionState = sessionState,
                presentation = listenPresentation(resources, sessionState),
                volumeHistory = volume,
                lastAudioUpdateAtMillis = when {
                    volume.isEmpty() || stale -> 1_000L
                    else -> 4_000L
                },
                liveCueLevel = cueLevel
            ),
            childName = "Nursery",
            nowMillis = now,
            readinessNotice = null,
            onPrimaryAction = {},
            onOpenNotificationSettings = {},
            onDisconnect = {}
        )
    }
}

private fun quietAudioHistory(): FloatArray = FloatArray(600) { index ->
    when {
        index in 390..410 -> 0.05f
        index % 43 == 0 -> 0.02f
        else -> 0.004f
    }
}

private fun loudAudioHistory(): FloatArray = FloatArray(1_500) { index ->
    when {
        index in 840..930 -> 0.82f
        index in 1_140..1_260 -> 0.62f + (index % 5) * 0.06f
        index in 1_380..1_499 -> 0.68f + (index % 4) * 0.07f
        index % 17 == 0 -> 0.28f
        else -> 0.08f
    }
}

@Composable
private fun PreviewSurface(
    darkTheme: Boolean = false,
    content: @Composable () -> Unit
) {
    QuietEngineTheme(darkTheme = darkTheme) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
            content = content
        )
    }
}
