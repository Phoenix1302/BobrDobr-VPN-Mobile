package com.bobrdobr.vpn.ui.screens

import android.os.Build
import android.widget.Toast
import com.bobrdobr.vpn.BuildConfig
import androidx.compose.animation.animateContentSize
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.bobrdobr.vpn.core.logger.DebugLogger
import org.bobrdobr.vpn.core.logger.DiagnosticDumpManager
import org.bobrdobr.vpn.core.logger.LogEntry
import org.bobrdobr.vpn.core.logger.LogLevel
import com.bobrdobr.vpn.network.BypassMode
import com.bobrdobr.vpn.network.NetworkEnvState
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
import com.bobrdobr.vpn.ui.theme.neonGlow
import com.bobrdobr.vpn.update.AppUpdateManager
import com.bobrdobr.vpn.update.UpdateState
import com.bobrdobr.vpn.ui.viewmodel.MainViewModel

/**
 * DiagnosticsScreen: Cyberpunk developer and diagnostics screen.
 * Displays component specifications, debug mode toggles, diagnostic dumping,
 * and a real-time syntax-highlighted terminal log viewer.
 */
@Composable
fun DiagnosticsScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val isDebugMode by DebugLogger.isDebugModeEnabled.collectAsStateWithLifecycle()
    val logs by DebugLogger.logsFlow.collectAsStateWithLifecycle()
    val wsBypassEnabled by viewModel.wsBypassEnabled.collectAsStateWithLifecycle()
    val isWsBypassAvailable by viewModel.isWsBypassAvailable.collectAsStateWithLifecycle()
    val wsBypassConfigError by viewModel.wsBypassConfigError.collectAsStateWithLifecycle()
    val bypassMode by viewModel.bypassMode.collectAsStateWithLifecycle()
    val networkEnvState by viewModel.networkEnvState.collectAsStateWithLifecycle()
    val vpnState by viewModel.vpnState.collectAsStateWithLifecycle()
    val isTunnelActive = vpnState is org.bobrdobr.vpn.core.model.VpnState.Connected ||
        vpnState is org.bobrdobr.vpn.core.model.VpnState.Connecting ||
        vpnState is org.bobrdobr.vpn.core.model.VpnState.Reconnecting

    val updateManager = remember { AppUpdateManager.getInstance(context) }
    val includePrereleases by updateManager.includePrereleases.collectAsStateWithLifecycle()
    val updateState by updateManager.updateState.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        updateManager.manualCheckEvent.collect { result ->
            when (result) {
                is AppUpdateManager.ManualCheckResult.UpToDate -> {
                    Toast.makeText(context, "У вас установлена последняя версия (${AppUpdateManager.CURRENT_VERSION_NAME})", Toast.LENGTH_SHORT).show()
                }
                is AppUpdateManager.ManualCheckResult.Available -> {
                    Toast.makeText(context, "Доступно обновление: ${result.release.version}!", Toast.LENGTH_SHORT).show()
                }
                is AppUpdateManager.ManualCheckResult.Failed -> {
                    Toast.makeText(context, "Сбой проверки обновлений: ${result.error}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    var isTerminalExpanded by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(BackgroundMain)
            .padding(horizontal = 20.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Spacer(modifier = Modifier.height(16.dp))

        // Top App Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(BackgroundCard)
                    .border(1.dp, CardBorder, CircleShape)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Назад",
                    tint = NeonCyan
                )
            }

            Spacer(modifier = Modifier.width(14.dp))

            Column {
                Text(
                    text = "ОТЛАДКА И ДИАГНОСТИКА",
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.Black,
                        color = TextPrimary,
                        letterSpacing = 1.sp
                    )
                )
                Text(
                    text = "Инженерная консоль и телеметрия ядра",
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = NeonCyan,
                        fontSize = 11.sp
                    )
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // Section 1: Specifications & Component Assembly
        DiagnosticsSectionHeader(title = "СПЕЦИФИКАЦИЯ И СБОРКА КОМПОНЕНТОВ")

        DiagnosticsCard {
            Column(modifier = Modifier.padding(16.dp)) {
                ComponentSpecRow("Клиент", "BobrDobr VPN Mobile v${BuildConfig.VERSION_NAME} (Сборка ${BuildConfig.VERSION_CODE})", NeonCyan)
                SpecDivider()
                ComponentSpecRow("Базовая платформа", "Android Target SDK 35 (Android 15 Ready) / Min SDK 26", TextPrimary)
                SpecDivider()
                ComponentSpecRow("UI & Runtime", "Jetpack Compose BOM 2024.12.01 / Kotlin 2.1.0 / Material 3", TextPrimary)
                SpecDivider()
                ComponentSpecRow("NDK & Toolchain", "Android NDK r27c (LLVM Clang 18) / C++20", TextPrimary)
                SpecDivider()
                ComponentSpecRow("16 KB Page-Size", "Выравнивание ELF LOAD 0x4000 (Проверено)", NeonEmerald)
                SpecDivider()
                ComponentSpecRow("Ядро AmneziaWG", "Rust Edition 2021 + amnezia-wireguard-core + BoringSSL/ring", NeonAmber)
                SpecDivider()
                ComponentSpecRow("Ядро OpenConnect", "Go 1.23.4 / AnyConnect CSTP/DTLS + uTLS Chrome Fingerprint", NeonCyan)
                SpecDivider()
                ComponentSpecRow("Архитектуры ABI", Build.SUPPORTED_ABIS.joinToString(", "), TextSecondary)
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // Section 2: Debug Mode Toggle
        DiagnosticsSectionHeader(title = "РЕЖИМ ОТЛАДКИ (DEBUG MODE)")

        DiagnosticsCard {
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
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(if (isDebugMode) NeonAmber.copy(alpha = 0.15f) else BackgroundCardActive),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.BugReport,
                            contentDescription = null,
                            tint = if (isDebugMode) NeonAmber else TextMuted,
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    Spacer(modifier = Modifier.width(12.dp))

                    Column {
                        Text(
                            text = "Режим расширенной отладки",
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontWeight = FontWeight.Bold,
                                color = if (isDebugMode) TextPrimary else TextSecondary,
                                fontSize = 14.sp
                            )
                        )
                        Text(
                            text = if (isDebugMode) "Детальное JNI/сетевое логирование активно" else "Отключен для экономии батареи и снижения нагрузки на CPU",
                            style = MaterialTheme.typography.bodySmall.copy(
                                color = if (isDebugMode) NeonAmber else TextMuted,
                                fontSize = 11.5.sp
                            )
                        )
                    }
                }

                Spacer(modifier = Modifier.width(10.dp))

                Switch(
                    checked = isDebugMode,
                    onCheckedChange = { DebugLogger.setDebugMode(it) },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = BackgroundMain,
                        checkedTrackColor = NeonAmber,
                        uncheckedThumbColor = TextMuted,
                        uncheckedTrackColor = BackgroundCardActive
                    )
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // Section 3: Update Channel (PRE-RELEASE vs STABLE)
        DiagnosticsSectionHeader(title = "КАНАЛ ОБНОВЛЕНИЙ (UPDATE CHANNEL)")

        DiagnosticsCard {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background((if (includePrereleases) NeonPurple else NeonEmerald).copy(alpha = 0.15f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.CloudSync,
                                contentDescription = null,
                                tint = if (includePrereleases) NeonPurple else NeonEmerald,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        Spacer(modifier = Modifier.width(12.dp))

                        Column {
                            Text(
                                text = "Получать предварительные сборки",
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontWeight = FontWeight.Bold,
                                    color = TextPrimary,
                                    fontSize = 14.sp
                                )
                            )
                            Text(
                                text = "Позволяет скачивать pre-release версии. По умолчанию активно для тестовых сборок и выключено для стабильных.",
                                style = MaterialTheme.typography.bodySmall.copy(
                                    color = TextSecondary,
                                    fontSize = 11.5.sp
                                )
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(10.dp))

                    Switch(
                        checked = includePrereleases,
                        onCheckedChange = { updateManager.setIncludePrereleases(it) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = BackgroundMain,
                            checkedTrackColor = NeonPurple,
                            uncheckedThumbColor = TextMuted,
                            uncheckedTrackColor = BackgroundCardActive
                        )
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))
                SpecDivider()
                Spacer(modifier = Modifier.height(10.dp))

                // Informational Status Plate
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            (if (includePrereleases) NeonPurple else NeonEmerald).copy(alpha = 0.08f)
                        )
                        .border(
                            1.dp,
                            (if (includePrereleases) NeonPurple else NeonEmerald).copy(alpha = 0.35f),
                            RoundedCornerShape(10.dp)
                        )
                        .padding(10.dp)
                ) {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(
                                        (if (includePrereleases) NeonPurple else NeonEmerald).copy(alpha = 0.2f)
                                    )
                                    .border(
                                        1.dp,
                                        if (includePrereleases) NeonPurple else NeonEmerald,
                                        RoundedCornerShape(6.dp)
                                    )
                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = if (includePrereleases) "КАНАЛ: PRE-RELEASE & BETA" else "КАНАЛ: ТОЛЬКО СТАБИЛЬНЫЕ (STABLE)",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        color = if (includePrereleases) NeonPurple else NeonEmerald,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 10.sp
                                    )
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        Text(
                            text = if (includePrereleases) {
                                "Приложение отслеживает как стабильные, так и пререлизные сборки на GitHub."
                            } else {
                                "Приложение игнорирует пререлизы и обновляется только на проверенные стабильные релизы."
                            },
                            style = MaterialTheme.typography.bodySmall.copy(
                                color = TextSecondary,
                                fontSize = 11.5.sp
                            )
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Button: Check updates right now
                val isCheckingUpdate = updateState is UpdateState.Checking
                Button(
                    onClick = { updateManager.check(isManual = true) },
                    enabled = !isCheckingUpdate,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (includePrereleases) NeonPurple else NeonCyan,
                        contentColor = BackgroundMain
                    )
                ) {
                    if (isCheckingUpdate) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            color = BackgroundMain,
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Проверка обновлений...",
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Проверить обновления прямо сейчас",
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // Section 4: Diagnostic Dump (Share Full Dump)
        DiagnosticsSectionHeader(title = "ДИАГНОСТИЧЕСКИЙ ДАМП")

        DiagnosticsCard {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Сбор полного отчета системы",
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary,
                        fontSize = 14.sp
                    )
                )
                Text(
                    text = "Формирует текстовый дамп со спецификациями устройства, состоянием туннелей, маршрутами и логами для отправки в поддержку или разработчику.",
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = TextSecondary,
                        fontSize = 11.5.sp
                    )
                )

                Spacer(modifier = Modifier.height(14.dp))

                Button(
                    onClick = {
                        DiagnosticDumpManager.shareDump(context)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .neonGlow(color = NeonCyan, radius = 6.dp, alpha = 0.25f),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = NeonCyan,
                        contentColor = BackgroundMain
                    )
                ) {
                    Icon(
                        imageVector = Icons.Default.Share,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Сформировать и отправить дамп",
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // Section 5: Real-time Terminal Log Viewer
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            DiagnosticsSectionHeader(title = "ТЕРМИНАЛ ЛОГОВ РЕАЛЬНОГО ВРЕМЕНИ")

            Row(verticalAlignment = Alignment.CenterVertically) {
                // Expand / Collapse
                IconButton(
                    onClick = { isTerminalExpanded = !isTerminalExpanded },
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        imageVector = if (isTerminalExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = if (isTerminalExpanded) "Свернуть" else "Раскрыть",
                        tint = if (isDebugMode) NeonCyan else TextMuted.copy(alpha = 0.5f)
                    )
                }
                Spacer(modifier = Modifier.width(4.dp))
                // Copy Logs
                IconButton(
                    onClick = {
                        val text = DebugLogger.getAllLogsText()
                        clipboardManager.setText(AnnotatedString(text))
                        Toast.makeText(context, "Логи скопированы в буфер обмена", Toast.LENGTH_SHORT).show()
                    },
                    enabled = isDebugMode && logs.isNotEmpty(),
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.ContentCopy,
                        contentDescription = "Копировать",
                        tint = if (isDebugMode && logs.isNotEmpty()) NeonCyan else TextMuted.copy(alpha = 0.35f)
                    )
                }
                Spacer(modifier = Modifier.width(4.dp))
                // Clear Logs
                IconButton(
                    onClick = {
                        DebugLogger.clearLogs()
                        Toast.makeText(context, "Логи очищены", Toast.LENGTH_SHORT).show()
                    },
                    enabled = isDebugMode && logs.isNotEmpty(),
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.DeleteOutline,
                        contentDescription = "Очистить",
                        tint = if (isDebugMode && logs.isNotEmpty()) NeonRed else TextMuted.copy(alpha = 0.35f)
                    )
                }
            }
        }

        // Cyberpunk Terminal Box (Darkened / Inactive when debug mode is disabled)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .animateContentSize()
                .height(if (isTerminalExpanded) 390.dp else 190.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(if (isDebugMode) Color(0xFF050811) else Color(0xFF020408))
                .border(1.dp, if (isDebugMode) CardBorder else CardBorder.copy(alpha = 0.25f), RoundedCornerShape(14.dp))
                .padding(10.dp)
        ) {
            val listState = rememberLazyListState()

            // Auto-scroll to bottom on new log arrival only if user is already near bottom
            LaunchedEffect(logs.size) {
                if (logs.isNotEmpty()) {
                    val isAtBottom = !listState.canScrollForward
                    if (isAtBottom || logs.size <= 5) {
                        listState.scrollToItem(logs.size - 1)
                    }
                }
            }

            if (!isDebugMode) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Terminal,
                            contentDescription = null,
                            tint = TextMuted.copy(alpha = 0.35f),
                            modifier = Modifier.size(26.dp)
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "ТЕРМИНАЛ НЕАКТИВЕН",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.5.sp,
                            color = TextMuted.copy(alpha = 0.6f)
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Режим отладки отключен для снижения нагрузки на CPU",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.5.sp,
                            color = TextMuted.copy(alpha = 0.4f)
                        )
                    }
                }
            } else if (logs.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "Терминал пуст. Ожидание сетевых событий...",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = TextMuted
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    items(logs, key = { it.id }) { log ->
                        TerminalLogLine(log = log)
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // Section 6: Experimental Features (Preview)
        DiagnosticsSectionHeader(title = "ЭКСПЕРИМЕНТАЛЬНЫЕ ФУНКЦИИ")

        DiagnosticsCard {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(NeonPurple.copy(alpha = 0.15f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Science,
                                contentDescription = null,
                                tint = NeonPurple,
                                modifier = Modifier.size(18.dp)
                            )
                        }

                        Spacer(modifier = Modifier.width(10.dp))

                        Text(
                            text = "Лаборатория инноваций",
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontWeight = FontWeight.Bold,
                                color = TextPrimary,
                                fontSize = 14.sp
                            )
                        )
                    }

                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(NeonPurple.copy(alpha = 0.18f))
                            .border(1.dp, NeonPurple, RoundedCornerShape(6.dp))
                            .padding(horizontal = 7.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "PREVIEW",
                            style = MaterialTheme.typography.labelSmall.copy(
                                color = NeonPurple,
                                fontWeight = FontWeight.Bold,
                                fontSize = 9.5.sp
                            )
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                Text(
                    text = "Тестирование дополнительных режимов подключения перед выпуском в стабильную ветку.",
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                )

                Spacer(modifier = Modifier.height(14.dp))
                HorizontalDivider(color = CardBorder.copy(alpha = 0.6f), thickness = 1.dp)
                Spacer(modifier = Modifier.height(14.dp))

                Column(modifier = Modifier.fillMaxWidth()) {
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
                                    .clickable(enabled = isWsBypassAvailable || mode != BypassMode.ON) { viewModel.setBypassMode(mode, context) }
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

        Spacer(modifier = Modifier.height(30.dp))
    }
}

@Composable
private fun DiagnosticsSectionHeader(title: String) {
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
private fun DiagnosticsCard(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(BackgroundCard)
            .border(1.dp, CardBorder, RoundedCornerShape(16.dp))
    ) {
        content()
    }
}

@Composable
private fun ComponentSpecRow(
    label: String,
    value: String,
    valueColor: Color
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall.copy(
                color = TextSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium
            )
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(
                color = valueColor,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                lineHeight = 16.sp
            )
        )
    }
}

@Composable
private fun SpecDivider() {
    HorizontalDivider(
        color = CardBorder.copy(alpha = 0.35f),
        thickness = 1.dp,
        modifier = Modifier.padding(vertical = 3.dp)
    )
}

@Composable
private fun TerminalLogLine(log: LogEntry) {
    val levelColor = when (log.level) {
        LogLevel.INFO -> NeonEmerald
        LogLevel.DEBUG, LogLevel.VERBOSE -> NeonCyan
        LogLevel.WARN -> NeonAmber
        LogLevel.ERROR -> NeonRed
    }

    Text(
        text = buildAnnotatedString {
            withStyle(SpanStyle(color = TextMuted, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)) {
                append("${log.formattedTime} ")
            }
            withStyle(SpanStyle(color = levelColor, fontWeight = FontWeight.Bold, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)) {
                append("${log.level.tag} ")
            }
            withStyle(SpanStyle(color = NeonPurple, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)) {
                append("[${log.tag}] ")
            }
            withStyle(SpanStyle(color = TextPrimary, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)) {
                append(log.message)
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 1.dp)
    )
}
