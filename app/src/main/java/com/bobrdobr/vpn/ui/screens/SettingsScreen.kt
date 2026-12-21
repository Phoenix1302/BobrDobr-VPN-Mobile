package com.bobrdobr.vpn.ui.screens

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.bobrdobr.vpn.BuildConfig
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bobrdobr.vpn.network.BypassMode
import com.bobrdobr.vpn.network.NetworkEnvState
import com.bobrdobr.vpn.split.SplitTunnelManager
import com.bobrdobr.vpn.ui.components.UpdateDialog
import com.bobrdobr.vpn.ui.theme.BackgroundCard
import com.bobrdobr.vpn.ui.theme.BackgroundCardActive
import com.bobrdobr.vpn.ui.theme.BackgroundMain
import com.bobrdobr.vpn.ui.theme.CardBorder
import com.bobrdobr.vpn.ui.theme.NeonAmber
import com.bobrdobr.vpn.ui.theme.NeonCyan
import com.bobrdobr.vpn.ui.theme.NeonEmerald
import com.bobrdobr.vpn.ui.theme.NeonPurple
import com.bobrdobr.vpn.ui.theme.NeonRed
import com.bobrdobr.vpn.ui.theme.TextMuted
import com.bobrdobr.vpn.ui.theme.TextPrimary
import com.bobrdobr.vpn.ui.theme.TextSecondary
import com.bobrdobr.vpn.ui.viewmodel.MainViewModel
import com.bobrdobr.vpn.update.AppUpdateManager
import com.bobrdobr.vpn.update.UpdateState

/**
 * SettingsScreen: Configuration parameters of the BobrDobr Dam.
 * Includes Kill Switch, Per-App Split Tunneling entry, Bypass LAN, and Auto-Connect.
 */
@Composable
fun SettingsScreen(
    viewModel: MainViewModel,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val killSwitchEnabled by viewModel.killSwitchEnabled.collectAsStateWithLifecycle()
    val autoConnectEnabled by viewModel.autoConnectEnabled.collectAsStateWithLifecycle()
    val bypassEnabled by viewModel.bypassEnabled.collectAsStateWithLifecycle()
    val bypassSubnets by viewModel.bypassSubnets.collectAsStateWithLifecycle()
    val splitManager = remember { SplitTunnelManager.getInstance(context) }
    val splitEnabled by splitManager.isEnabled.collectAsStateWithLifecycle()
    val selectedApps by splitManager.selectedApps.collectAsStateWithLifecycle()

    val updateManager = remember { AppUpdateManager.getInstance(context) }
    val updateState by updateManager.updateState.collectAsStateWithLifecycle()
    val selectedDns by viewModel.selectedDns.collectAsStateWithLifecycle()
    var showUpdateDialog by remember { mutableStateOf(false) }
    var showBypassDialog by remember { mutableStateOf(false) }
    var showDnsDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        updateManager.manualCheckEvent.collect { result ->
            when (result) {
                is AppUpdateManager.ManualCheckResult.UpToDate -> {
                    Toast.makeText(context, "У вас установлена последняя версия (v${BuildConfig.VERSION_NAME})", Toast.LENGTH_SHORT).show()
                }
                is AppUpdateManager.ManualCheckResult.Available -> {
                    showUpdateDialog = true
                }
                is AppUpdateManager.ManualCheckResult.Failed -> {
                    Toast.makeText(context, "Не удалось проверить обновления: ${result.error}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(BackgroundMain)
            .padding(horizontal = 20.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Spacer(modifier = Modifier.height(16.dp))

        // Title
        Text(
            text = "Параметры гидроузла",
            style = MaterialTheme.typography.titleLarge.copy(
                fontWeight = FontWeight.Bold,
                color = TextPrimary
            )
        )
        Text(
            text = "Настройки безопасности, протоколов и маршрутизации",
            style = MaterialTheme.typography.bodySmall.copy(
                color = TextSecondary
            )
        )

        Spacer(modifier = Modifier.height(20.dp))

        // Section 1: Security
        SettingsSectionHeader(title = "БЕЗОПАСНОСТЬ И СЕТЬ")

        SettingsCard {
            SettingsToggleItem(
                icon = Icons.Default.Shield,
                title = "Kill Switch",
                description = "Блокировать незащищенный трафик при падении VPN-соединения",
                checked = killSwitchEnabled,
                onCheckedChange = { viewModel.toggleKillSwitch(it, context) },
                iconColor = NeonEmerald
            )

            if (killSwitchEnabled) {
                SettingsDivider()
                SettingsActionItem(
                    icon = Icons.Default.Security,
                    title = "Системная блокировка ОС (Always-On)",
                    description = "Открыть настройки Android для включения постоянной блокировки без VPN",
                    iconColor = NeonEmerald,
                    badge = "Android OS",
                    onClick = {
                        try {
                            val intent = Intent(android.provider.Settings.ACTION_VPN_SETTINGS).apply {
                                flags = Intent.FLAG_ACTIVITY_NEW_TASK
                            }
                            context.startActivity(intent)
                        } catch (e: Exception) {
                            Toast.makeText(context, "Не удалось открыть настройки VPN", Toast.LENGTH_SHORT).show()
                        }
                    }
                )
            }

            SettingsDivider()

            WsBypassModeSetting(viewModel)

            SettingsDivider()

            SettingsToggleItem(
                icon = Icons.Default.PowerSettingsNew,
                title = "Автоподключение при старте",
                description = "Автоматически подключать VPN при включении устройства",
                checked = autoConnectEnabled,
                onCheckedChange = { viewModel.toggleAutoConnect(it) },
                iconColor = NeonCyan
            )

            SettingsDivider()

            SettingsActionItem(
                icon = Icons.Default.Apps,
                title = "Раздельное туннелирование",
                description = "Выбрать приложения, работающие в обход VPN",
                iconColor = NeonAmber,
                badge = if (splitEnabled && selectedApps.isNotEmpty()) "АКТИВНО (${selectedApps.size})" else if (splitEnabled) "ВКЛ" else null,
                onClick = { viewModel.setNavigationTab(com.bobrdobr.vpn.ui.viewmodel.NavigationTab.SPLIT_TUNNEL) }
            )
        }

        Spacer(modifier = Modifier.height(20.dp))

        // Section 2: Network Routing
        SettingsSectionHeader(title = "СЕТЕВАЯ МАРШРУТИЗАЦИЯ")

        SettingsCard {
            val subnetsList = remember(bypassSubnets) {
                bypassSubnets.split(',', ';', '\n', ' ')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.startsWith("#") }
            }

            SettingsBypassItem(
                checked = bypassEnabled,
                onCheckedChange = { viewModel.toggleBypass(it, context) },
                subnetsCount = subnetsList.size,
                onClick = { showBypassDialog = true }
            )

            SettingsDivider()

            SettingsActionItem(
                icon = Icons.Default.Security,
                title = "DNS-серверы",
                description = selectedDns,
                iconColor = NeonCyan,
                badge = if (selectedDns.contains("по умолчанию")) "AUTO" else "CUSTOM",
                onClick = { showDnsDialog = true }
            )
        }

        Spacer(modifier = Modifier.height(20.dp))

        // Section 3: About App & Author
        SettingsSectionHeader(title = "О ПРИЛОЖЕНИИ И АВТОРЕ")

        SettingsCard {
            SettingsActionItem(
                icon = Icons.Default.Info,
                title = "БобрДобр VPN Mobile",
                description = "v${BuildConfig.VERSION_NAME} (Сборка ${BuildConfig.VERSION_CODE}) • Android ARM64 • x86_64",
                iconColor = NeonCyan,
                badge = "v${BuildConfig.VERSION_NAME.removeSuffix("-prerelease")}",
                onClick = {
                    viewModel.setNavigationTab(com.bobrdobr.vpn.ui.viewmodel.NavigationTab.DIAGNOSTICS)
                }
            )

            SettingsDivider()

            // Check Updates Item
            val isChecking = updateState is UpdateState.Checking
            val isAvailable = updateState is UpdateState.UpdateAvailable
            SettingsUpdateItem(
                isChecking = isChecking,
                isAvailable = isAvailable,
                onClick = {
                    if (isAvailable) {
                        showUpdateDialog = true
                    } else {
                        updateManager.check(isManual = true)
                    }
                }
            )

            SettingsDivider()

            // Author Card
            SettingsActionItem(
                icon = Icons.Default.Person,
                title = "Автор и разработчик",
                description = "Phoenix1302 (Egor)",
                iconColor = NeonPurple,
                badge = "GitHub",
                onClick = {
                    try {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(AppUpdateManager.AUTHOR_PROFILE_URL))
                        context.startActivity(intent)
                    } catch (_: Exception) {}
                }
            )

            SettingsDivider()

            // Open Source Repository
            SettingsActionItem(
                icon = Icons.Default.Code,
                title = "Исходный код (GitHub)",
                description = "Phoenix1302/BobrDobr-VPN-Mobile",
                iconColor = NeonCyan,
                badge = "Open Source",
                onClick = {
                    try {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(AppUpdateManager.GITHUB_REPO_URL))
                        context.startActivity(intent)
                    } catch (_: Exception) {}
                }
            )

            SettingsDivider()

            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Защищенный туннельный протокол нового поколения.\nНадежная защита данных и конфиденциальность сети.",
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = TextSecondary,
                        lineHeight = 16.sp
                    )
                )
            }
        }

        Spacer(modifier = Modifier.height(30.dp))
    }

    val availableRelease = (updateState as? UpdateState.UpdateAvailable)?.release
        ?: (updateState as? UpdateState.Downloading)?.release
        ?: (updateState as? UpdateState.ReadyToInstall)?.release

    if (showUpdateDialog && availableRelease != null) {
        UpdateDialog(
            release = availableRelease,
            updateState = updateState,
            onDismiss = { showUpdateDialog = false },
            onDownloadAndInstall = { rel ->
                updateManager.downloadAndInstall(rel)
            }
        )
    }

    if (showBypassDialog) {
        BypassSubnetsDialog(
            initialSubnets = bypassSubnets,
            onDismiss = { showBypassDialog = false },
            onSave = { newSubnets ->
                viewModel.setBypassSubnets(newSubnets, context)
                showBypassDialog = false
            }
        )
    }

    if (showDnsDialog) {
        DnsSelectionDialog(
            currentDns = selectedDns,
            onDismiss = { showDnsDialog = false },
            onSelect = { newDns ->
                viewModel.setDns(newDns, context)
                showDnsDialog = false
            }
        )
    }
}

@Composable
private fun SettingsSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelSmall.copy(
            color = TextMuted,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp
        ),
        modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
    )
}

@Composable
private fun SettingsCard(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(BackgroundCard)
            .border(1.dp, CardBorder, RoundedCornerShape(16.dp))
    ) {
        Column {
            content()
        }
    }
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(
        color = CardBorder.copy(alpha = 0.6f),
        thickness = 1.dp,
        modifier = Modifier.padding(horizontal = 16.dp)
    )
}

@Composable
private fun SettingsToggleItem(
    icon: ImageVector,
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    iconColor: androidx.compose.ui.graphics.Color
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f)
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(iconColor.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconColor,
                    modifier = Modifier.size(20.dp)
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary,
                        fontSize = 14.sp
                    )
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                )
            }
        }

        Spacer(modifier = Modifier.width(12.dp))

        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = BackgroundMain,
                checkedTrackColor = NeonEmerald,
                uncheckedThumbColor = TextMuted,
                uncheckedTrackColor = BackgroundCardActive
            )
        )
    }
}

@Composable
private fun SettingsActionItem(
    icon: ImageVector,
    title: String,
    description: String,
    iconColor: androidx.compose.ui.graphics.Color,
    badge: String? = null,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f)
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(iconColor.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconColor,
                    modifier = Modifier.size(20.dp)
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary,
                        fontSize = 14.sp
                    )
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                )
            }
        }

        Spacer(modifier = Modifier.width(8.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            if (badge != null) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(iconColor.copy(alpha = 0.15f))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = badge,
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = iconColor,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp
                        )
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
            }

            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = TextSecondary,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun SettingsUpdateItem(
    isChecking: Boolean,
    isAvailable: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = !isChecking) { onClick() }
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f)
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background((if (isAvailable) NeonEmerald else NeonCyan).copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center
            ) {
                if (isChecking) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = NeonCyan,
                        strokeWidth = 2.dp
                    )
                } else {
                    Icon(
                        imageVector = if (isAvailable) Icons.Default.SystemUpdate else Icons.Default.Refresh,
                        contentDescription = null,
                        tint = if (isAvailable) NeonEmerald else NeonCyan,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column {
                Text(
                    text = if (isAvailable) "Доступно обновление!" else "Проверить обновления",
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.Bold,
                        color = if (isAvailable) NeonEmerald else TextPrimary,
                        fontSize = 14.sp
                    )
                )
                Text(
                    text = if (isChecking) "Проверка GitHub Releases..."
                    else if (isAvailable) "Нажмите для загрузки новой версии"
                    else "Поиск новых версий на GitHub",
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                )
            }
        }

        Spacer(modifier = Modifier.width(8.dp))

        if (isAvailable) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(NeonEmerald.copy(alpha = 0.15f))
                    .border(1.dp, NeonEmerald.copy(alpha = 0.5f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 3.dp)
            ) {
                Text(
                    text = "NEW",
                    style = MaterialTheme.typography.labelSmall.copy(
                        color = NeonEmerald,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp
                    )
                )
            }
        } else {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = TextSecondary,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun SettingsBypassItem(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    subnetsCount: Int,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f)
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(NeonCyan.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Security,
                    contentDescription = null,
                    tint = NeonCyan,
                    modifier = Modifier.size(20.dp)
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column {
                Text(
                    text = "Режим Bypass",
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary,
                        fontSize = 14.sp
                    )
                )
                Text(
                    text = if (checked) {
                        "Исключено подсетей: $subnetsCount (нажмите для настройки)"
                    } else {
                        "Трафик к указанным подсетям идет в обход VPN (выключено)"
                    },
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                )
            }
        }

        Spacer(modifier = Modifier.width(8.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = BackgroundMain,
                    checkedTrackColor = NeonEmerald,
                    uncheckedThumbColor = TextMuted,
                    uncheckedTrackColor = BackgroundCardActive
                )
            )
        }
    }
}

@Composable
private fun BypassSubnetsDialog(
    initialSubnets: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var subnetsText by remember { mutableStateOf(initialSubnets) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Security,
                        contentDescription = null,
                        tint = NeonCyan,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Настройка подсетей Bypass",
                        color = TextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.sp
                    )
                }
                IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                    Icon(imageVector = Icons.Default.Close, contentDescription = "Закрыть", tint = TextSecondary)
                }
            }
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Укажите IP-адреса и подсети в формате CIDR (по одной на строку или через запятую), к которым трафик должен направляться напрямую в обход VPN-туннеля:",
                    style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary, fontSize = 12.sp)
                )

                Spacer(modifier = Modifier.height(10.dp))

                OutlinedTextField(
                    value = subnetsText,
                    onValueChange = { subnetsText = it },
                    placeholder = {
                        Text(
                            "Например:\n192.168.1.0/24\n10.8.0.0/16\n172.16.0.0/12",
                            color = TextMuted,
                            fontSize = 13.sp
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp),
                    shape = RoundedCornerShape(10.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = BackgroundCardActive,
                        unfocusedContainerColor = BackgroundCardActive,
                        focusedBorderColor = NeonCyan,
                        unfocusedBorderColor = CardBorder,
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary
                    )
                )

                Spacer(modifier = Modifier.height(10.dp))

                // Action Row: Clear button
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    OutlinedButton(
                        onClick = { subnetsText = "" },
                        enabled = subnetsText.isNotBlank(),
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = NeonRed,
                            disabledContentColor = TextMuted
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Очистить", fontSize = 11.sp, maxLines = 1)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(subnetsText) },
                colors = ButtonDefaults.buttonColors(containerColor = NeonCyan, contentColor = BackgroundMain),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("Сохранить", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Отмена", color = TextSecondary)
            }
        },
        containerColor = BackgroundCard,
        shape = RoundedCornerShape(18.dp)
    )
}

@Composable
private fun DnsSelectionDialog(
    currentDns: String,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit
) {
    val dnsOptions = listOf(
        "DNS из конфигурации туннеля (по умолчанию)",
        "Cloudflare (1.1.1.1, 1.0.0.1)",
        "Google (8.8.8.8, 8.8.4.4)",
        "AdGuard (блокировка рекламы)",
        "Quad9 (защищенный)"
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Выбор DNS-серверов",
                style = MaterialTheme.typography.titleMedium.copy(
                    color = TextPrimary,
                    fontWeight = FontWeight.Bold
                )
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                dnsOptions.forEach { option ->
                    val isSelected = currentDns == option || (option.startsWith("Cloudflare") && currentDns.contains("Cloudflare"))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(option) }
                            .padding(vertical = 8.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = isSelected,
                            onClick = { onSelect(option) },
                            colors = RadioButtonDefaults.colors(selectedColor = NeonCyan)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = option,
                            style = MaterialTheme.typography.bodyMedium.copy(color = TextPrimary)
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Закрыть", color = NeonCyan)
            }
        },
        containerColor = BackgroundCard,
        shape = RoundedCornerShape(18.dp)
    )
}

@Composable
private fun WsBypassModeSetting(viewModel: MainViewModel) {
    val context = LocalContext.current
    val wsBypassEnabled by viewModel.wsBypassEnabled.collectAsStateWithLifecycle()
    val isWsBypassAvailable by viewModel.isWsBypassAvailable.collectAsStateWithLifecycle()
    val wsBypassConfigError by viewModel.wsBypassConfigError.collectAsStateWithLifecycle()
    val bypassMode by viewModel.bypassMode.collectAsStateWithLifecycle()
    val networkEnvState by viewModel.networkEnvState.collectAsStateWithLifecycle()
    val vpnState by viewModel.vpnState.collectAsStateWithLifecycle()
    val isTunnelActive = vpnState is org.bobrdobr.vpn.core.model.VpnState.Connected ||
        vpnState is org.bobrdobr.vpn.core.model.VpnState.Connecting ||
        vpnState is org.bobrdobr.vpn.core.model.VpnState.Reconnecting

    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        Text(
            text = "Режим обхода ограничений",
            style = MaterialTheme.typography.titleSmall.copy(
                fontWeight = FontWeight.Bold,
                color = if (bypassMode != BypassMode.OFF) TextPrimary else TextSecondary,
                fontSize = 13.5.sp
            )
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = when {
                !isWsBypassAvailable && !wsBypassConfigError.isNullOrBlank() ->
                    "Недоступен: $wsBypassConfigError"
                !isWsBypassAvailable && bypassMode == BypassMode.ON ->
                    "Обязательный резервный канал недоступен. Измените режим для прямого подключения."
                !isWsBypassAvailable ->
                    "Недоступен для текущей подписки. Подключения выполняются напрямую."
                bypassMode == BypassMode.AUTO ->
                    "Автоматически определяет ограничения сети и предлагает резервный канал при недоступности прямого подключения."
                bypassMode == BypassMode.ON ->
                    "Всегда используется резервный канал. Доступен только OpenConnect."
                else ->
                    "Отключён. Все подключения выполняются напрямую."
            },
            style = MaterialTheme.typography.bodySmall.copy(
                color = when {
                    !isWsBypassAvailable && !wsBypassConfigError.isNullOrBlank() -> NeonAmber
                    !isWsBypassAvailable -> TextMuted
                    bypassMode != BypassMode.OFF -> NeonPurple
                    else -> TextMuted
                },
                fontSize = 11.5.sp,
                lineHeight = 15.sp
            )
        )

        Spacer(modifier = Modifier.height(12.dp))

        // Three-state segmented selector: Авто / Вкл / Выкл
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(if (isWsBypassAvailable) BackgroundCardActive else BackgroundCardActive.copy(alpha = 0.45f))
                .border(1.dp, CardBorder.copy(alpha = if (isWsBypassAvailable) 0.8f else 0.4f), RoundedCornerShape(10.dp))
                .selectableGroup()
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            BypassMode.entries.forEach { mode ->
                val selected = bypassMode == mode
                val accent = when (mode) {
                    BypassMode.AUTO -> NeonCyan
                    BypassMode.ON -> NeonPurple
                    BypassMode.OFF -> TextSecondary
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (selected) accent.copy(alpha = 0.22f) else Color.Transparent)
                        .border(
                            width = if (selected) 1.dp else 0.dp,
                            color = if (selected) accent.copy(alpha = 0.7f) else Color.Transparent,
                            shape = RoundedCornerShape(8.dp)
                        )
                        .selectable(
                            selected = selected,
                            enabled = isWsBypassAvailable || mode != BypassMode.ON,
                            role = Role.RadioButton,
                            onClick = { if (!selected) viewModel.setBypassMode(mode, context) }
                        )
                        .padding(vertical = 9.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = mode.label,
                        style = MaterialTheme.typography.labelMedium.copy(
                            color = if (selected) accent else TextMuted.copy(alpha = if (isWsBypassAvailable) 1f else 0.5f),
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            fontSize = 12.5.sp
                        )
                    )
                }
            }
        }

        if (isWsBypassAvailable && bypassMode == BypassMode.AUTO) {
            Spacer(modifier = Modifier.height(10.dp))
            val (envText, envColor) = when (networkEnvState) {
                NetworkEnvState.CHECKING -> "Сеть: выполняется проверка..." to NeonCyan
                NetworkEnvState.NORMAL -> "Сеть: прямое подключение доступно" to NeonEmerald
                NetworkEnvState.RESTRICTED -> "Сеть: обнаружены ограничения" to NeonAmber
                NetworkEnvState.OFFLINE -> "Сеть: нет связи" to NeonRed
                NetworkEnvState.UNKNOWN -> "Сеть: не проверялась" to TextMuted
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(envColor.copy(alpha = 0.1f))
                    .border(0.5.dp, envColor.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = envText,
                    style = MaterialTheme.typography.labelSmall.copy(
                        color = envColor,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium
                    ),
                    modifier = Modifier.weight(1f)
                )
                if (!isTunnelActive && networkEnvState != NetworkEnvState.CHECKING) {
                    Text(
                        text = "Проверить",
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = NeonCyan,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold
                        ),
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { viewModel.recheckNetworkEnvironment(context) }
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        } else if (wsBypassEnabled) {
            Spacer(modifier = Modifier.height(10.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(NeonPurple.copy(alpha = 0.1f))
                    .border(0.5.dp, NeonPurple.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 7.dp)
            ) {
                Text(
                    text = "Резервный канал активен • Доступен только OpenConnect",
                    style = MaterialTheme.typography.labelSmall.copy(
                        color = NeonPurple,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium
                    )
                )
            }
        }
    }
}
