package com.openmausbot.companion.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.openmausbot.companion.BuildConfig
import com.openmausbot.companion.R
import com.openmausbot.companion.core.ActivityDetail
import com.openmausbot.companion.core.Connection
import com.openmausbot.companion.core.Session
import com.openmausbot.companion.core.SseDiagnostics
import com.openmausbot.companion.core.localizeCoreMessage
import com.openmausbot.companion.storage.AppLanguage
import com.openmausbot.companion.storage.AppSkin
import com.openmausbot.companion.storage.AppThemeMode
import com.openmausbot.companion.storage.ChatFontSize
import com.openmausbot.companion.storage.ConnectorToolKind
import com.openmausbot.companion.storage.DeviceConnectorPreferences
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What little the phone gets to configure — the port of
 * `ios/App/SettingsView.swift`.
 *
 * Almost nothing, on purpose: Phone settings, API keys and pairing all live
 * on the computer, because losing the phone must not mean losing the ability to
 * lock it out (§13). This is a status page with an unpair button.
 *
 * It is also the screen the unpaired home reaches, which is why both actions are
 * optional. `SettingsView(onConnect:)` in `ios/App/SettingsView.swift` does the
 * same thing: someone who answered "Not now" can still get to notifications
 * without first entering the connection flow they just declined, and the parts
 * that need a pairing — routines, unpairing, the address — are simply not there
 * to be pressed.
 */
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onOpenRoutines: (() -> Unit)? = null,
    onOpenConnectedApps: (() -> Unit)? = null,
    /** Offered instead of the computer's details when there is no pairing. */
    onConnect: (() -> Unit)? = null,
    /** False in the right pane of a wide layout, where the roster is the way back. */
    showBackButton: Boolean = true,
) {
    val environment = LocalCompanion.current
    val session = environment.session
    val connection by session.connection.collectAsState()
    val connections by session.connections.collectAsState()
    val status by session.status.collectAsState()
    val notifications by environment.notifications.access.collectAsState()
    val activityDetail by environment.chatPreferences.activityDetail.collectAsState()
    val language by environment.chatPreferences.language.collectAsState()
    val sendOnlyWithShiftEnter by environment.chatPreferences.sendOnlyWithShiftEnter.collectAsState()
    val strings = remember(language) { AppStrings.forLanguage(language) }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val haptics = rememberHaptics()
    val context = LocalContext.current
    LaunchedEffect(context) { UiPreferences.init(context) }
    val allowCustomServerTransport by UiPreferences.allowCustomServerTransport.collectAsState()

    var searchQuery by remember { mutableStateOf("") }
    fun matches(vararg keywords: String): Boolean {
        val q = searchQuery.trim()
        if (q.isEmpty()) return true
        return keywords.any { it.contains(q, ignoreCase = true) }
    }

    var editingAddress by remember { mutableStateOf(false) }
    var addressText by remember { mutableStateOf("") }
    var editAllowCustomUrl by remember { mutableStateOf(false) }
    var addressError by remember { mutableStateOf<String?>(null) }
    var showingFullAddress by remember { mutableStateOf(false) }
    var addressCopied by remember { mutableStateOf(false) }
    var reconnecting by remember { mutableStateOf(false) }
    var confirmingUnpair by remember { mutableStateOf(false) }
    var pendingComputerRemoval by remember { mutableStateOf<Connection?>(null) }
    var choosingActivity by remember { mutableStateOf(false) }
    var editingQuickReplies by remember { mutableStateOf(false) }
    var streamDiagnostics by remember { mutableStateOf(SseDiagnostics.snapshot()) }
    // The diagnostics object is process-wide and has no flow of its own; while
    // this screen is started its count has to stay live, and the loop stops
    // when the app goes to the background, exactly like the roster's ticks.
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                streamDiagnostics = SseDiagnostics.snapshot()
                delay(STREAM_DIAGNOSTICS_REFRESH_MILLIS)
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showBackButton) HeaderBackButton(onBack)
            Text(strings.settings, style = MaterialTheme.typography.titleMedium)
        }
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text(strings.searchSettings) },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 6.dp),
        )
        HorizontalDivider()

        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (connection != null && matches(strings.atAGlance, strings.devices, strings.notifications, strings.language, "language", "日本語", "english")) {
                SettingsSection(strings.atAGlance) {
                    SettingsRow(strings.devices, strings.pairedCount(connections.size))
                    SettingsRow(strings.notifications, localizedNotificationStatus(notifications, language))
                    LanguageSelectorRow(
                        label = strings.language,
                        selected = language,
                        onSelect = { environment.chatPreferences.setLanguage(it) },
                    )
                }
            }

            if (matches(strings.thisComputer, strings.name, strings.connection, strings.address, "computer", "pair")) {
            SettingsSection(strings.thisComputer) {
                val bound = connection
                if (bound != null) {
                    val address = SettingsPolicy.addressText(bound)
                    SettingsRow(strings.name, bound.name)
                    AddressRow(
                        label = strings.address,
                        address = address,
                        expanded = showingFullAddress,
                        copied = addressCopied,
                        isJa = language == AppLanguage.JA,
                        onToggle = { showingFullAddress = !showingFullAddress },
                        onCopy = {
                            scope.launch {
                                clipboard.setClipEntry(
                                    ClipEntry(ClipData.newPlainText(ADDRESS_CLIP_LABEL, address)),
                                )
                                addressCopied = true
                                delay(COPIED_LABEL_MILLIS)
                                addressCopied = false
                            }
                        },
                    )
                    // The stored address can simply go stale. Editing it here
                    // keeps the pairing and its token (§7).
                    SettingsButton(strings.editAddress) {
                        addressText = address
                        editAllowCustomUrl = bound.allowCustomServerTransport || allowCustomServerTransport
                        addressError = null
                        editingAddress = true
                    }
                } else if (onConnect != null) {
                    SettingsButton(strings.connectComputer, onClick = onConnect)
                }
                SettingsRow(strings.connection, localizedConnectionStatus(status, language))
                if (streamDiagnostics.totalFailures > 0) {
                    val lastFailure = streamDiagnostics.recent.lastOrNull()
                    val detail = lastFailure?.let {
                        if (language == AppLanguage.JA) {
                            "${it.kind ?: "不明"} / ${it.errorType}"
                        } else {
                            "${it.kind ?: "unknown"} / ${it.errorType}"
                        }
                    }
                    SettingsRow(
                        if (language == AppLanguage.JA) "ストリーム診断" else "Stream diagnostics",
                        if (language == AppLanguage.JA) {
                            "${streamDiagnostics.totalFailures} 件" + (detail?.let { "（$it）" } ?: "")
                        } else {
                            "${streamDiagnostics.totalFailures} failed" + (detail?.let { " ($it)" } ?: "")
                        },
                    )
                }
                if (bound != null) {
                    SettingsButton(strings.connectAnotherComputer) {
                        haptics.play(TactileAction.CONNECT_ANOTHER_COMPUTER)
                        session.beginPairing()
                    }
                }
            }
            }

            val otherComputers = connections.filter { it.id != connection?.id }
            if (otherComputers.isNotEmpty() && matches(strings.otherComputers, "switch", "remove")) {
                SettingsSection(strings.otherComputers) {
                    otherComputers.forEach { computer ->
                        SettingsButton(if (language == AppLanguage.JA) "${computer.name} に切り替え" else "Use ${computer.name}") {
                            haptics.play(TactileAction.SWITCH_COMPUTER)
                            session.switchComputer(computer.id)
                        }
                        SettingsButton(
                            if (language == AppLanguage.JA) "${computer.name} を削除" else "Remove ${computer.name}",
                            destructive = true,
                        ) {
                            pendingComputerRemoval = computer
                        }
                    }
                }
            }

            if (connection != null && matches(strings.troubleshooting, strings.tryReconnecting, "reconnect")) {
                SettingsSection(strings.troubleshooting) {
                    Footnote(troubleshootingText(status, language))
                    SettingsButton(
                        text = strings.tryReconnecting,
                        enabled = !reconnecting,
                        trailing = {
                            if (reconnecting) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                            }
                        },
                    ) {
                        scope.launch {
                            reconnecting = true
                            // Waits until the stream leaves connecting (or 10s),
                            // so the spinner means what it appears to mean.
                            session.refresh()
                            reconnecting = false
                        }
                    }
                }
            }

            if (matches(strings.notifications, "notification")) {
                SettingsSection(strings.notifications) {
                    SettingsRow(
                        if (language == AppLanguage.JA) "状態" else "Status",
                        localizedNotificationStatus(notifications, language),
                    )
                    if (NotificationPermissionController.buttonEnabled(notifications)) {
                        SettingsButton(
                            text = localizedNotificationButton(notifications, language),
                            onClick = environment.notifications::act,
                        )
                    }
                }
            }

            if (matches(strings.backgroundConnection, strings.alwaysOn, "background")) {
                SettingsSection(strings.backgroundConnection) {
                    val alwaysOnEnabled by environment.alwaysOnEnabled.collectAsState()
                    SettingsRow(
                        if (language == AppLanguage.JA) "状態" else "Status",
                        if (alwaysOnEnabled) strings.alwaysOn else strings.onlyWhileOpen,
                    )
                    SettingsButton(
                        text = if (alwaysOnEnabled) strings.turnOff else strings.turnOn,
                        onClick = environment.onToggleAlwaysOn,
                    )
                }
            }

            if (matches("custom", "url", "ip", "http", "qr", "security", "transport", "netbird", "wireguard", "server", "allow", "vpn", "remote", "unencrypted", "接続", "任意", "カスタム", "許可", "手動", "サーバー", "暗号化")) {
                val isJa = language == AppLanguage.JA
                SettingsSection(if (isJa) "カスタム接続" else "Custom connections") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = MIN_TOUCH_TARGET)
                            .clip(RoundedCornerShape(10.dp))
                            .toggleable(
                                value = allowCustomServerTransport,
                                role = Role.Switch,
                                onValueChange = { enabled ->
                                    UiPreferences.setAllowCustomServerTransport(context, enabled)
                                },
                            )
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                if (isJa) {
                                    "任意の URL / IP を許可（QR・手動入力）"
                                } else {
                                    "Allow custom server URLs & IPs"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                if (isJa) {
                                    "HTTPS 以外の URL・IP（NetBird / WireGuard 等）や QR コードでの接続を許可します。接続先とネットワークの安全性はユーザー自身の責任で確認してください。"
                                } else {
                                    "Allows non-HTTPS remote URLs, IPs, and QR codes (e.g. NetBird/WireGuard). You are responsible for ensuring the address and network are trusted."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = secondaryTint,
                            )
                        }
                        Switch(
                            checked = allowCustomServerTransport,
                            onCheckedChange = null,
                        )
                    }
                    if (allowCustomServerTransport) {
                        CustomTransportWarningBanner(isJa = isJa)
                    }
                }
            }

            if (matches(strings.chatAndDisplay, strings.activityDetail, strings.quickReplies, strings.showProviderIcons, strings.sendOnlyWithShiftEnter, "chat", "provider", "shift", "enter", "theme", "skin", "bubble", "accent", "送信", "テーマ", "スキン", "吹き出し")) {
                val showProviderIcons by UiPreferences.showProviderIcons.collectAsState()
                val themeMode by environment.chatPreferences.themeMode.collectAsState()
                val skin by environment.chatPreferences.skin.collectAsState()
                val bubbleAccent by environment.chatPreferences.bubbleAccent.collectAsState()
                val chatFontSize by environment.chatPreferences.chatFontSize.collectAsState()
                val isJa = language == AppLanguage.JA
                SettingsSection(strings.chatAndDisplay) {
                    SegmentedSelectorRow(
                        label = if (isJa) "テーマ" else "Theme",
                        options = AppThemeMode.entries,
                        selected = themeMode,
                        labelOf = { mode ->
                            when (mode) {
                                AppThemeMode.SYSTEM -> if (isJa) "システム" else "System"
                                AppThemeMode.LIGHT -> if (isJa) "ライト" else "Light"
                                AppThemeMode.DARK -> if (isJa) "ダーク" else "Dark"
                            }
                        },
                        onSelect = { environment.chatPreferences.setThemeMode(it) },
                    )
                    if (skin != AppSkin.DEFAULT) {
                        Text(
                            text = if (isJa) {
                                "スキンを選ぶとテーマより優先されます。"
                            } else {
                                "A chosen skin overrides the theme."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = secondaryTint,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    SkinSelectorRow(
                        skin = skin,
                        isJa = isJa,
                        onSelect = { environment.chatPreferences.setSkin(it) },
                    )
                    BubbleAccentSelectorRow(
                        selected = bubbleAccent,
                        skin = skin,
                        isJa = isJa,
                        onSelect = { environment.chatPreferences.setBubbleAccent(it) },
                    )
                    SegmentedSelectorRow(
                        label = if (isJa) "文字サイズ" else "Text size",
                        options = ChatFontSize.entries,
                        selected = chatFontSize,
                        labelOf = { size ->
                            when (size) {
                                ChatFontSize.SMALL -> if (isJa) "小" else "S"
                                ChatFontSize.MEDIUM -> if (isJa) "中" else "M"
                                ChatFontSize.LARGE -> if (isJa) "大" else "L"
                            }
                        },
                        onSelect = { environment.chatPreferences.setChatFontSize(it) },
                    )
                    SettingsRow(strings.activityDetail, localizedActivityLabel(activityDetail, language))
                    SettingsButton(strings.changeActivityDetail) { choosingActivity = true }
                    SettingsButton(strings.quickReplies) { editingQuickReplies = true }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = strings.showProviderIcons,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = showProviderIcons,
                            onCheckedChange = { UiPreferences.setShowProviderIcons(context, it) },
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = strings.sendOnlyWithShiftEnter,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = strings.sendOnlyWithShiftEnterCaption,
                                style = MaterialTheme.typography.bodySmall,
                                color = secondaryTint,
                            )
                        }
                        Switch(
                            checked = sendOnlyWithShiftEnter,
                            onCheckedChange = { environment.chatPreferences.setSendOnlyWithShiftEnter(it) },
                        )
                    }
                }
            }

            // Routine schedules live on the computer this phone is bound to.
            // With no binding there is nothing to schedule against, so the row
            // is absent rather than present and dead.
            if ((onOpenRoutines != null || onOpenConnectedApps != null) &&
                matches(strings.workspace, strings.threadsAndRoutines, strings.connectedApps, "apps", "routines")
            ) {
                SettingsSection(strings.workspace) {
                    onOpenRoutines?.let { openRoutines ->
                        SettingsButton(
                            text = strings.threadsAndRoutines,
                            icon = R.drawable.ic_schedule,
                            onClick = openRoutines,
                        )
                    }
                    onOpenConnectedApps?.let { openConnectedApps ->
                        SettingsButton(
                            text = strings.connectedApps,
                            onClick = openConnectedApps,
                        )
                    }
                }
            }

            if (matches(
                    "Android",
                    "connector",
                    "コネクタ",
                    "calendar",
                    "カレンダー",
                    "contacts",
                    "連絡先",
                    "notifications",
                    "通知",
                    "phone",
                    "電話",
                    "dial",
                    "発信",
                    "sms",
                    "mms",
                    "messages",
                    "メッセージ",
                )
            ) {
                val context = LocalContext.current
                val connectorPrefs = remember(context, environment.deviceConnectorPreferences) {
                    environment.deviceConnectorPreferences ?: DeviceConnectorPreferences(context)
                }
                AndroidConnectorSection(
                    isJa = language == AppLanguage.JA,
                    preferences = connectorPrefs,
                    permissions = environment.permissions,
                    onOpenAppSettings = environment.openAppSettings,
                )
            }

            if (connection != null && matches(strings.unpairPhone, strings.removeComputer, "unpair")) {
                SettingsSection(null) {
                    SettingsButton(
                        text = if (connections.size > 1) strings.removeComputer else strings.unpairPhone,
                        destructive = true,
                    ) { confirmingUnpair = true }
                }
            }

            if (matches(strings.aboutApp, strings.language, "version", "update", "アップデート", "not here", "language", "日本語", "english")) {
                val context = LocalContext.current
                val versionName = remember(context) {
                    runCatching {
                        context.packageManager.getPackageInfo(context.packageName, 0).versionName
                    }.getOrNull() ?: "0.7.0"
                }
                SettingsSection(strings.aboutApp) {
                    if (connection == null) {
                        LanguageSelectorRow(
                            label = strings.language,
                            selected = language,
                            onSelect = { environment.chatPreferences.setLanguage(it) },
                        )
                    }
                    SettingsRow("OpenMausBot Android", "$versionName (${context.packageName})")
                    // Checks GitHub Releases for a newer build and installs it in-app (issue #57).
                    AppUpdateSection(versionName = versionName, isJa = language == AppLanguage.JA)
                    if (ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
                        val isJa = language == AppLanguage.JA
                        val bots by environment.session.state.collectAsState()
                        val chiefName = bots.bots.firstOrNull { it.chiefOfStaff == true }?.name
                        SettingsButton(
                            text = if (isJa) {
                                "ホーム画面に秘書への通話ショートカットを追加"
                            } else {
                                "Add Chief of Staff call shortcut"
                            },
                        ) {
                            pinChiefCallShortcut(context, chiefName, isJa)
                        }
                    }
                    Footnote(
                        if (language == AppLanguage.JA) {
                            "モデルや API キー、音声・通話設定、端末のペアリング解除（無効化）はコンピューター側の OpenMausBot で管理します。"
                        } else {
                            SettingsPolicy.NOT_HERE
                        },
                    )
                }
            }
        }
    }

    if (editingAddress) {
        val isJa = language == AppLanguage.JA
        val isServerConnection = connection?.pairedWithServer == true
        AlertDialog(
            onDismissRequest = { editingAddress = false },
            title = { Text(strings.editAddress) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        if (isJa) "ペアリング済みのコンピューターの新しいアドレスを入力してください。" else SettingsPolicy.EDIT_ADDRESS_MESSAGE,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedTextField(
                        value = addressText,
                        onValueChange = {
                            addressText = it
                            addressError = null
                        },
                        placeholder = {
                            Text(
                                if (isJa) {
                                    "https://mac.example または 192.168.1.42:8810"
                                } else {
                                    "https://mac.example or 192.168.1.42:8810"
                                },
                            )
                        },
                        singleLine = true,
                        isError = addressError != null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (isServerConnection) {
                        CustomTransportOptInRow(
                            isJa = isJa,
                            checked = editAllowCustomUrl,
                            onCheckedChange = {
                                editAllowCustomUrl = it
                                addressError = null
                            },
                        )
                    }
                    addressError?.let {
                        Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        when (
                            session.updateAddressResult(
                                addressText,
                                allowCustomServerTransport = isServerConnection && editAllowCustomUrl,
                            )
                        ) {
                            Session.AddressUpdateResult.UPDATED -> editingAddress = false
                            Session.AddressUpdateResult.REMOTE_HTTP_BLOCKED -> {
                                addressError = if (isJa) {
                                    "リモートアドレスでの HTTP はデフォルトでブロックされています。https:// を使うか、上の「任意の URL / IP を許可する」にチェックを入れてください。"
                                } else {
                                    "HTTP is blocked for remote addresses by default. Use https://, or check \"Allow any custom URL or IP\" above if you trust this network."
                                }
                            }
                            Session.AddressUpdateResult.INVALID_ADDRESS,
                            Session.AddressUpdateResult.NO_ACTIVE_CONNECTION,
                            -> {
                                addressError = if (isJa) "有効なアドレスを入力してください。" else AddressEdit.INVALID
                            }
                        }
                    },
                ) { Text(strings.save) }
            },
            dismissButton = {
                TextButton(onClick = { editingAddress = false }) { Text(strings.cancel) }
            },
        )
    }

    if (confirmingUnpair) {
        val isJa = language == AppLanguage.JA
        AlertDialog(
            onDismissRequest = { confirmingUnpair = false },
            title = {
                Text(
                    if (connections.size > 1) {
                        if (isJa) "「${connection?.name}」を削除しますか？" else "Remove ${connection?.name}?"
                    } else {
                        if (isJa) "この端末のペアリングを解除しますか？" else SettingsPolicy.UNPAIR_CONFIRM_TITLE
                    },
                )
            },
            text = {
                Text(
                    if (connections.size > 1) {
                        if (isJa) {
                            "この端末に保存されている接続情報のみを削除します。他の保存済みコンピューターは引き続き利用できます。"
                        } else {
                            "This removes the saved connection from this phone only. Another saved computer will stay available."
                        }
                    } else {
                        if (isJa) {
                            "この端末から接続情報とトークンを削除します。再度利用するにはペアリングが必要です。"
                        } else {
                            SettingsPolicy.UNPAIR_CONFIRM_MESSAGE
                        }
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmingUnpair = false
                        session.signOut()
                    },
                ) {
                    Text(
                        text = if (connections.size > 1) {
                            if (isJa) "削除" else "Remove"
                        } else {
                            if (isJa) "解除" else "Unpair"
                        },
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingUnpair = false }) { Text(strings.cancel) }
            },
        )
    }

    pendingComputerRemoval?.let { computer ->
        val isJa = language == AppLanguage.JA
        AlertDialog(
            onDismissRequest = { pendingComputerRemoval = null },
            title = { Text(if (isJa) "「${computer.name}」を削除しますか？" else "Remove ${computer.name}?") },
            text = {
                Text(
                    if (isJa) "この端末に保存されている接続情報のみを削除します。"
                    else "This removes the saved connection from this phone only.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingComputerRemoval = null
                        session.forgetConnection(computer.id)
                    },
                ) { Text(if (isJa) "削除" else "Remove", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingComputerRemoval = null }) { Text(strings.cancel) }
            },
        )
    }

    if (choosingActivity) {
        AlertDialog(
            onDismissRequest = { choosingActivity = false },
            title = { Text(strings.activityDetail) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ActivityDetail.entries.forEach { detail ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = MIN_TOUCH_TARGET)
                                .selectable(
                                    selected = detail == activityDetail,
                                    role = Role.RadioButton,
                                    onClick = {
                                        environment.chatPreferences.setActivityDetail(detail)
                                        choosingActivity = false
                                    },
                                )
                                .padding(vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = detail == activityDetail, onClick = null)
                            Column(modifier = Modifier.weight(1f)) {
                                Text(localizedActivityLabel(detail, language), textAlign = TextAlign.Start)
                                Text(localizedActivityCaption(detail, language), style = MaterialTheme.typography.bodySmall, color = secondaryTint)
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { choosingActivity = false }) { Text(strings.cancel) } },
        )
    }

    if (editingQuickReplies) {
        QuickRepliesEditor(
            preferences = environment.chatPreferences,
            onDismiss = { editingQuickReplies = false },
        )
    }
}

@Composable
private fun SettingsSection(title: String?, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        title?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .border(Dp.Hairline, AppColors.hairline, RoundedCornerShape(16.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            content()
        }
    }
}

@Composable
private fun <T> SegmentedSelectorRow(
    label: String,
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = secondaryTint)
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            options.forEach { option ->
                val isSelected = option == selected
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.surfaceContainerHighest,
                        )
                        .clickable { onSelect(option) }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = labelOf(option),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LanguageSelectorRow(
    label: String,
    selected: AppLanguage,
    onSelect: (AppLanguage) -> Unit,
) {
    // Twenty languages wrap as pills under the label instead of overflowing a
    // fixed Row; the settings list scrolls vertically.
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = secondaryTint)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            AppLanguage.entries.forEach { lang ->
                val isSelected = lang == selected
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.surfaceContainerHighest,
                        )
                        .clickable { onSelect(lang) }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = lang.displayName,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = secondaryTint)
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.End,
            modifier = Modifier
                .weight(1f)
                .padding(start = 12.dp),
        )
    }
}

/**
 * The address, short enough to read at a glance and long enough to copy — the
 * port of the connection details in `ios/App/SettingsView.swift:346-371`.
 */
@Composable
private fun AddressRow(
    label: String,
    address: String,
    expanded: Boolean,
    copied: Boolean,
    isJa: Boolean,
    onToggle: () -> Unit,
    onCopy: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = secondaryTint)
        if (expanded) {
            // Selectable, because the reason to show it in full is to take it away.
            SelectionContainer {
                Text(
                    text = address,
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    color = secondaryTint,
                )
            }
        } else {
            Text(
                text = shortenedAddress(address),
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
                color = secondaryTint,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = onToggle) {
                Text(
                    if (isJa) {
                        if (expanded) "アドレスを折りたたむ" else "全アドレスを表示"
                    } else {
                        if (expanded) "Hide full address" else "Show full address"
                    },
                )
            }
            TextButton(onClick = onCopy) {
                Text(
                    if (isJa) {
                        if (copied) "コピー済み" else "コピー"
                    } else {
                        if (copied) "Copied" else "Copy"
                    },
                )
            }
        }
    }
}

@Composable
internal fun SettingsButton(
    text: String,
    enabled: Boolean = true,
    destructive: Boolean = false,
    icon: Int? = null,
    /** Drawn at the end of the row — a progress indicator while one is running. */
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    val tint = if (destructive) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.primary
    }
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = MIN_TOUCH_TARGET),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            icon?.let {
                Icon(
                    painter = painterResource(it),
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(20.dp),
                )
            }
            Text(
                text = text,
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.Start,
                color = tint,
            )
            trailing?.invoke()
        }
    }
}

@Composable
private fun Footnote(text: String) {
    Text(text = text, style = MaterialTheme.typography.bodyMedium, color = secondaryTint)
}

private const val ADDRESS_CLIP_LABEL = "OpenMausMobile computer address"

/** Long enough for "Copied" to be read, short enough not to linger (iOS `:363-367`). */
private const val COPIED_LABEL_MILLIS = 2_000L

/** How often an open Settings screen re-reads the process-wide stream diagnostics. */
private const val STREAM_DIAGNOSTICS_REFRESH_MILLIS = 1_000L
/**
 * What the Troubleshooting section says before offering to reconnect — the port
 * of `ConnectionSecurityView.troubleshootingText` (`ios/App/SettingsView.swift:445-458`).
 */
internal fun troubleshootingText(
    status: Session.Status,
    language: AppLanguage = AppLanguage.EN,
): String = when (language) {
    AppLanguage.JA -> when (status) {
        Session.Status.Live -> "このコンピューターは正常に接続されています。"
        Session.Status.Connecting -> "保存済みの接続先へ自動的に再接続しています。"
        Session.Status.Unauthorized -> "この端末はコンピューター側から解除されました。再度ペアリングしてください。"
        Session.Status.Unpaired -> "この端末はコンピューターとペアリングされていません。"
        is Session.Status.Offline -> localizeCoreMessage(status.message, isJa = true)
    }
    // Every non-Japanese language uses the English troubleshooting copy for now
    // (inline isJa strings stay JA/EN; issue #56/#50 follow-up moves them out).
    else -> when (status) {
        Session.Status.Live -> "This computer is connected and responding normally."
        Session.Status.Connecting -> "OpenMausBot is trying the saved connection automatically."
        Session.Status.Unauthorized -> "This phone was removed from the computer. Pair it again to reconnect."
        Session.Status.Unpaired -> "This phone is not paired with a computer."
        is Session.Status.Offline -> status.message
    }
}

private fun localizedConnectionStatus(status: Session.Status, language: AppLanguage): String {
    if (language != AppLanguage.JA) return SettingsPolicy.statusText(status)
    return when (status) {
        Session.Status.Live -> "接続済み"
        Session.Status.Connecting -> "接続中…"
        Session.Status.Unauthorized -> "ペアリング解除済み"
        Session.Status.Unpaired -> "未接続"
        is Session.Status.Offline -> "オフライン"
    }
}

private fun localizedNotificationStatus(access: NotificationAccess, language: AppLanguage): String {
    if (language != AppLanguage.JA) return NotificationPermissionController.statusText(access)
    return when (access) {
        NotificationAccess.GRANTED -> "許可済み"
        NotificationAccess.ASKABLE -> "未許可"
        NotificationAccess.BLOCKED -> "システム設定でオフ"
    }
}

private fun localizedNotificationButton(access: NotificationAccess, language: AppLanguage): String {
    if (language != AppLanguage.JA) return NotificationPermissionController.buttonText(access)
    return when (access) {
        NotificationAccess.GRANTED -> "許可済み"
        NotificationAccess.ASKABLE -> "通知を許可"
        NotificationAccess.BLOCKED -> "システム設定を開く"
    }
}

private fun localizedActivityLabel(detail: ActivityDetail, language: AppLanguage): String =
    detail.localizedLabel(isJa = language == AppLanguage.JA)

private fun localizedActivityCaption(detail: ActivityDetail, language: AppLanguage): String =
    detail.localizedCaption(isJa = language == AppLanguage.JA)

/**
 * The address with its middle taken out, so a long tailnet name still shows the
 * host and the port it ends in — `shortened` in `ios/App/SettingsView.swift:460-464`.
 */
internal fun shortenedAddress(address: String): String {
    if (address.length <= 14) return address
    val leading = minOf(20, maxOf(8, address.length - 8))
    return address.take(leading) + "…" + address.takeLast(6)
}

@Composable
private fun AndroidConnectorSection(
    isJa: Boolean,
    preferences: DeviceConnectorPreferences,
    permissions: com.openmausbot.companion.permissions.CompanionPermissions,
    onOpenAppSettings: () -> Unit,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val config by preferences.config.collectAsState()

    var calendarGranted by remember { mutableStateOf(permissions.calendarGranted()) }
    var contactsGranted by remember { mutableStateOf(permissions.contactsGranted()) }
    var notificationAccess by remember { mutableStateOf(permissions.notificationAccessEnabled(context)) }
    var smsReadGranted by remember { mutableStateOf(permissions.smsReadGranted()) }
    var smsSendGranted by remember { mutableStateOf(permissions.smsSendGranted()) }
    var smsReadAsked by remember { mutableStateOf(preferences.hasAskedSmsRead()) }
    var smsSendAsked by remember { mutableStateOf(preferences.hasAskedSmsSend()) }
    var permissionCheckTick by remember { mutableIntStateOf(0) }
    var confirmingDirectSms by remember { mutableStateOf(false) }

    fun refreshPermissions() {
        calendarGranted = permissions.calendarGranted()
        contactsGranted = permissions.contactsGranted()
        notificationAccess = permissions.notificationAccessEnabled(context)
        smsReadGranted = permissions.smsReadGranted()
        smsSendGranted = permissions.smsSendGranted()
        permissionCheckTick += 1
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        refreshPermissions()
    }

    val calendarLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        calendarGranted = granted || permissions.calendarGranted()
        (context.applicationContext as? com.openmausbot.companion.OpenMausApp)
            ?.phoneJobCoordinator?.refreshPermissions()
    }
    val contactsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        contactsGranted = granted || permissions.contactsGranted()
        (context.applicationContext as? com.openmausbot.companion.OpenMausApp)
            ?.phoneJobCoordinator?.refreshPermissions()
    }
    val smsReadLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        preferences.markSmsReadAsked()
        smsReadAsked = true
        smsReadGranted = granted || permissions.smsReadGranted()
        permissionCheckTick += 1
        (context.applicationContext as? com.openmausbot.companion.OpenMausApp)
            ?.phoneJobCoordinator?.refreshPermissions()
    }
    val smsSendLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        preferences.markSmsSendAsked()
        smsSendAsked = true
        smsSendGranted = granted || permissions.smsSendGranted()
        permissionCheckTick += 1
        (context.applicationContext as? com.openmausbot.companion.OpenMausApp)
            ?.phoneJobCoordinator?.refreshPermissions()
    }

    val smsReadNeedsAppSettings = remember(smsReadGranted, smsReadAsked, permissionCheckTick, activity) {
        !smsReadGranted && smsReadAsked && (
            activity?.let {
                !ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.READ_SMS)
            } ?: true
        )
    }
    val smsSendNeedsAppSettings = remember(smsSendGranted, smsSendAsked, permissionCheckTick, activity) {
        !smsSendGranted && smsSendAsked && (
            activity?.let {
                !ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.SEND_SMS)
            } ?: true
        )
    }

    if (confirmingDirectSms) {
        AlertDialog(
            onDismissRequest = { confirmingDirectSms = false },
            title = {
                Text(
                    if (isJa) "SMS の直接送信を有効にしますか？" else "Enable direct SMS sending?",
                )
            },
            text = {
                Text(
                    if (isJa) {
                        "ボットがこの端末の電話番号からバックグラウンドを含めて直接 SMS を送信できるようになります。通信事業者の SMS 送信料が発生する場合があります。ボットは送信前に OpenMausBot の「代理送信」ポリシーに従います。"
                    } else {
                        "This lets bots send real SMS messages directly from your phone number, including in the background. Standard carrier SMS charges may apply. Bots follow OpenMausBot's \"Send on your behalf\" policy before sending."
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        preferences.markSmsSendConfirmed()
                        preferences.setEnabled(ConnectorToolKind.SMS_SEND, true)
                        confirmingDirectSms = false
                    },
                ) {
                    Text(if (isJa) "有効にする" else "Enable")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingDirectSms = false }) {
                    Text(if (isJa) "キャンセル" else "Cancel")
                }
            },
        )
    }

    SettingsSection(if (isJa) "Android コネクタ（試作）" else "Android Connector (Preview)") {
        ConnectorToolRow(
            title = if (isJa) "カレンダー読み取り" else "Calendar read",
            subtitle = if (isJa) {
                "権限: ${if (calendarGranted) "許可済み" else "未許可"}"
            } else {
                "Permission: ${if (calendarGranted) "Granted" else "Not granted"}"
            },
            checked = config.calendarEnabled,
            onCheckedChange = { preferences.setEnabled(ConnectorToolKind.CALENDAR, it) },
            actionLabel = if (!calendarGranted) {
                if (isJa) "権限を許可" else "Grant permission"
            } else {
                null
            },
            onActionClick = { calendarLauncher.launch(Manifest.permission.READ_CALENDAR) },
        )

        ConnectorToolRow(
            title = if (isJa) "連絡先検索" else "Contacts search",
            subtitle = if (isJa) {
                "権限: ${if (contactsGranted) "許可済み" else "未許可"}"
            } else {
                "Permission: ${if (contactsGranted) "Granted" else "Not granted"}"
            },
            checked = config.contactsEnabled,
            onCheckedChange = { preferences.setEnabled(ConnectorToolKind.CONTACTS, it) },
            actionLabel = if (!contactsGranted) {
                if (isJa) "権限を許可" else "Grant permission"
            } else {
                null
            },
            onActionClick = { contactsLauncher.launch(Manifest.permission.READ_CONTACTS) },
        )

        ConnectorToolRow(
            title = if (isJa) "直近の通知一覧" else "Recent notifications",
            subtitle = if (isJa) {
                "通知アクセス: ${if (notificationAccess) "有効" else "無効"}（通知アクセス権限が必要です）"
            } else {
                "Notification access: ${if (notificationAccess) "Enabled" else "Disabled"} (notification access permission required)"
            },
            checked = config.notificationsEnabled,
            onCheckedChange = { preferences.setEnabled(ConnectorToolKind.NOTIFICATIONS, it) },
            actionLabel = if (isJa) "設定を開く" else "Open settings",
            onActionClick = {
                val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runCatching { context.startActivity(intent) }
            },
        )

        ConnectorToolRow(
            title = if (isJa) "電話の発信画面" else "Phone dialer",
            subtitle = if (isJa) {
                "発信画面を開くだけです（自動発信はしません）。アプリが開いているときのみ動作します。"
            } else {
                "Only opens the dialer screen (never auto-calls). Works only while the app is open."
            },
            checked = config.phoneDialEnabled,
            onCheckedChange = { preferences.setEnabled(ConnectorToolKind.PHONE_DIAL, it) },
        )

        ConnectorToolRow(
            title = if (isJa) "SMS の下書き作成" else "Draft SMS",
            subtitle = if (isJa) {
                "本文入力済みの SMS アプリを開きます（送信はご自身でタップします）。アプリが開いているときのみ動作します。"
            } else {
                "Opens your SMS app pre-filled — you tap Send. Works only while the app is open."
            },
            checked = config.smsDraftEnabled,
            onCheckedChange = { preferences.setEnabled(ConnectorToolKind.SMS_DRAFT, it) },
        )

        if (BuildConfig.SMS_DIRECT_SUPPORTED) {
            ConnectorToolRow(
                title = if (isJa) "SMS・MMS 読み取り" else "Read SMS & MMS",
                subtitle = if (smsReadNeedsAppSettings) {
                    if (isJa) {
                        "権限: 未許可。Android 13 以降でブロックされる場合は、アプリ設定から「制限付き設定を許可」を有効にしてください。"
                    } else {
                        "Permission: Not granted. On Android 13+, open App settings and allow restricted settings if SMS access is blocked."
                    }
                } else {
                    if (isJa) {
                        "権限: ${if (smsReadGranted) "許可済み" else "未許可"}"
                    } else {
                        "Permission: ${if (smsReadGranted) "Granted" else "Not granted"}"
                    }
                },
                checked = config.smsReadEnabled,
                onCheckedChange = { preferences.setEnabled(ConnectorToolKind.SMS_READ, it) },
                actionLabel = when {
                    smsReadGranted -> null
                    smsReadNeedsAppSettings -> if (isJa) "アプリ設定を開く" else "Open app settings"
                    else -> if (isJa) "権限を許可" else "Grant permission"
                },
                onActionClick = {
                    if (smsReadNeedsAppSettings) {
                        onOpenAppSettings()
                    } else {
                        smsReadLauncher.launch(Manifest.permission.READ_SMS)
                    }
                },
            )

            ConnectorToolRow(
                title = if (isJa) "SMS の直接送信" else "Send SMS directly",
                subtitle = if (smsSendNeedsAppSettings) {
                    if (isJa) {
                        "権限: 未許可。Android 13 以降でブロックされる場合は、アプリ設定から「制限付き設定を許可」を有効にしてください。"
                    } else {
                        "Permission: Not granted. On Android 13+, open App settings and allow restricted settings if SMS access is blocked."
                    }
                } else {
                    if (isJa) {
                        "権限: ${if (smsSendGranted) "許可済み" else "未許可"}。SMS アプリを開かずにバックグラウンドでも送信します。"
                    } else {
                        "Permission: ${if (smsSendGranted) "Granted" else "Not granted"}. Sends SMS directly, including in the background."
                    }
                },
                checked = config.smsSendEnabled,
                onCheckedChange = { enabled ->
                    if (!enabled) {
                        preferences.setEnabled(ConnectorToolKind.SMS_SEND, false)
                    } else if (preferences.isSmsSendConfirmed()) {
                        preferences.setEnabled(ConnectorToolKind.SMS_SEND, true)
                    } else {
                        confirmingDirectSms = true
                    }
                },
                actionLabel = when {
                    smsSendGranted -> null
                    smsSendNeedsAppSettings -> if (isJa) "アプリ設定を開く" else "Open app settings"
                    else -> if (isJa) "権限を許可" else "Grant permission"
                },
                onActionClick = {
                    if (smsSendNeedsAppSettings) {
                        onOpenAppSettings()
                    } else {
                        smsSendLauncher.launch(Manifest.permission.SEND_SMS)
                    }
                },
            )
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
private fun ConnectorToolRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    actionLabel: String? = null,
    onActionClick: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
            )
        }
        if (actionLabel != null && onActionClick != null) {
            TextButton(onClick = onActionClick) {
                Text(actionLabel)
            }
        }
    }
}
