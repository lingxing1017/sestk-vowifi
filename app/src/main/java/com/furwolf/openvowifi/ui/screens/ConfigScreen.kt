package com.furwolf.openvowifi.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.VpnLock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.furwolf.openvowifi.data.VoWiFiConfig
import com.furwolf.openvowifi.ike.Socks5ProxyConfig
import com.furwolf.openvowifi.service.VoWiFiForegroundService
import com.furwolf.openvowifi.sim.DiscoveredSlotAids
import com.furwolf.openvowifi.sim.SimAidResolver
import com.furwolf.openvowifi.sim.UsimClientFactory
import me.sestk.vowifi.R

@Composable
fun ConfigScreen(
    state: OpenVoWiFiUiState,
    onUpdateConfig: (VoWiFiConfig, Boolean) -> Unit,
    onReadCard: () -> Unit,
    onRefreshUsbReader: () -> Unit,
    onRequestUsbPermission: () -> Unit,
    onDiscoverAidViaShizuku: () -> Unit,
    onApplyDiscoveredSlotAids: (DiscoveredSlotAids) -> Unit,
    onDismissDiscoveredSlotAids: () -> Unit,
    onTestEpdg: () -> Unit,
    onTestSocks5Proxy: () -> Unit,
    onRunSimProbe: () -> Unit,
    onTestEnvelope: (String) -> Unit,
    onRequestNotifPermission: () -> Unit
) {
    var config by remember(state.config) { mutableStateOf(state.config) }
    var envelopePlmn by rememberSaveable { mutableStateOf("51566") }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var showEnvelope by rememberSaveable { mutableStateOf(false) }
    var showSetup by rememberSaveable { mutableStateOf(false) }
    var showHelp by rememberSaveable { mutableStateOf(false) }
    var showProxyPassword by rememberSaveable { mutableStateOf(false) }
    val appInfo = rememberInstalledAppInfo()
    val canRunDiagnostics = state.connState == VoWiFiForegroundService.ConnState.OFFLINE
    val isUsbMode = UsimClientFactory.isUsbMode(config.readerMode)
    val socks5Config = config.toSocks5ProxyConfig()
    val socks5Error = socks5Config.validateError()
    val colors = MaterialTheme.colorScheme

    fun update(value: VoWiFiConfig) {
        config = value
        onUpdateConfig(value, false)
    }

    Box(
        modifier = Modifier.fillMaxSize().imePadding(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                color = colors.secondaryContainer,
                contentColor = colors.onSecondaryContainer
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = "连接工作台",
                        modifier = Modifier.semantics { heading() },
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text("从读卡授权到连接诊断。", style = MaterialTheme.typography.bodyMedium)
                }
            }

            if (!state.hasNotifPermission) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = colors.tertiaryContainer,
                    contentColor = colors.onTertiaryContainer
                ) {
                    Row(
                        modifier = Modifier.padding(start = 14.dp, top = 6.dp, end = 6.dp, bottom = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.NotificationsActive, contentDescription = null, modifier = Modifier.size(20.dp))
                        Text(
                            text = "开启通知权限，接收后台来电和短信提醒。",
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall
                        )
                        TextButton(onClick = onRequestNotifPermission) { Text("开启", color = colors.onTertiaryContainer) }
                    }
                }
            }

            SettingsSectionCard(Icons.Rounded.SimCard, "当前 SIM / eSIM") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ReaderModeChip(
                        icon = Icons.Rounded.SimCard,
                        label = "手机卡槽 (OMAPI)",
                        selected = !isUsbMode,
                        enabled = canRunDiagnostics,
                        onClick = { update(config.copy(readerMode = UsimClientFactory.READER_MODE_OMAPI)) },
                        modifier = Modifier.weight(1f)
                    )
                    ReaderModeChip(
                        icon = Icons.Rounded.Usb,
                        label = "USB OTG 读卡器",
                        selected = isUsbMode,
                        enabled = canRunDiagnostics,
                        onClick = { update(config.copy(readerMode = UsimClientFactory.READER_MODE_USB_CCID)) },
                        modifier = Modifier.weight(1f)
                    )
                }
                if (isUsbMode) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = if (state.usbReaderAuthorized) colors.primaryContainer.copy(alpha = 0.45f)
                        else colors.surfaceContainerHigh,
                        contentColor = colors.onSurface
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = state.usbReaderStatusText,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium
                            )
                            SettingHint("兼容任意标准 USB CCID 读卡器（如 ESTKme-RED），免 ARA-M 与 Shizuku；手机卡槽可继续使用国内双卡。")
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = onRefreshUsbReader,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Text("刷新读卡器")
                                }
                                if (state.usbReaderDetected && !state.usbReaderAuthorized) {
                                    Button(
                                        onClick = onRequestUsbPermission,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                    ) {
                                        Text("授权 USB 访问")
                                    }
                                }
                            }
                        }
                    }
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = colors.surfaceContainerLow,
                    contentColor = colors.onSurface
                ) {
                    Text(
                        text = state.cardInfoText,
                        modifier = Modifier.padding(12.dp),
                        fontFamily = if (state.cardInfoText.contains('\n')) FontFamily.Monospace else FontFamily.Default,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                FilledTonalButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onReadCard,
                    enabled = canRunDiagnostics
                ) {
                    Text(if (isUsbMode) "读取 USB 读卡器内的卡" else "读取当前卡")
                }
                if (!isUsbMode) {
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onDiscoverAidViaShizuku,
                        enabled = !state.shizukuQuerying
                    ) {
                        Text(if (state.shizukuQuerying) "正在通过 Shizuku 读取 AID…" else "通过 Shizuku 获取完整 AID")
                    }
                }
                if (!canRunDiagnostics) {
                    SettingHint("取消连接或断开后可切换读卡通道或单独读卡。")
                }
                if (!isUsbMode) {
                    TextButton(onClick = { showSetup = true }) {
                        Icon(Icons.Rounded.Key, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("卡侧开通与签名指纹")
                    }
                }
            }

            SettingsSectionCard(Icons.Rounded.Tune, "连接参数") {
                SettingHint("通常保留默认值即可，编辑会自动保存。")
                ParameterField(
                    value = config.epdgOverride,
                    onValueChange = { update(config.copy(epdgOverride = it)) },
                    label = "ePDG 域名 / IP",
                    hint = state.defaultEpdgHint.ifBlank { "留空时按当前卡推导" },
                    keyboardType = KeyboardType.Uri
                )
                ParameterField(
                    value = config.apn,
                    onValueChange = { update(config.copy(apn = it)) },
                    label = "APN (IDr)",
                    hint = "默认 ims"
                )
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = if (config.socks5Enabled) colors.primaryContainer.copy(alpha = 0.35f)
                    else colors.surfaceContainerLow,
                    contentColor = colors.onSurface
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.VpnLock,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                                tint = if (config.socks5Enabled) colors.primary else colors.onSurfaceVariant
                            )
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "SOCKS5 UDP 代理",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = when {
                                        !config.socks5Enabled -> "直连系统网络（需指定出口 IP 时开启）"
                                        socks5Error == null -> "已启用 · ${socks5Config.displayEndpoint()}"
                                        else -> "已启用 · 请补全有效主机与端口"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (config.socks5Enabled && socks5Error != null) colors.error else colors.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = config.socks5Enabled,
                                enabled = canRunDiagnostics,
                                onCheckedChange = { enabled -> update(config.copy(socks5Enabled = enabled)) }
                            )
                        }
                        if (config.socks5Enabled) {
                            SettingHint("需支持 UDP ASSOCIATE 的 SOCKS5 代理（HTTP 代理不可用）。可直接粘贴 socks5://user:pass@host:port 到主机框自动拆分。")
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = config.socks5Host,
                                    onValueChange = { raw ->
                                        val parsed = Socks5ProxyConfig.parseSocksUriOrNull(raw)
                                        if (parsed != null) {
                                            update(
                                                config.copy(
                                                    socks5Enabled = true,
                                                    socks5Host = parsed.cleanHost,
                                                    socks5Port = parsed.port.toString(),
                                                    socks5Username = parsed.username,
                                                    socks5Password = parsed.password
                                                )
                                            )
                                        } else {
                                            update(config.copy(socks5Host = raw))
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                    enabled = canRunDiagnostics,
                                    label = { Text("代理主机") },
                                    placeholder = { Text("127.0.0.1 或代理域名") },
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false)
                                )
                                OutlinedTextField(
                                    value = config.socks5Port,
                                    onValueChange = { raw ->
                                        update(config.copy(socks5Port = raw.filter { ch -> ch in '0'..'9' }.take(5)))
                                    },
                                    modifier = Modifier.width(108.dp),
                                    enabled = canRunDiagnostics,
                                    label = { Text("端口") },
                                    placeholder = { Text("1080") },
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, autoCorrectEnabled = false)
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = config.socks5Username,
                                    onValueChange = { update(config.copy(socks5Username = it)) },
                                    modifier = Modifier.weight(1f),
                                    enabled = canRunDiagnostics,
                                    label = { Text("用户名（可选）") },
                                    placeholder = { Text("无认证留空") },
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false)
                                )
                                OutlinedTextField(
                                    value = config.socks5Password,
                                    onValueChange = { update(config.copy(socks5Password = it)) },
                                    modifier = Modifier.weight(1f),
                                    enabled = canRunDiagnostics,
                                    label = { Text("密码（可选）") },
                                    placeholder = { Text("无认证留空") },
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp),
                                    visualTransformation = if (showProxyPassword) VisualTransformation.None else PasswordVisualTransformation(),
                                    trailingIcon = {
                                        IconButton(onClick = { showProxyPassword = !showProxyPassword }) {
                                            Icon(
                                                imageVector = if (showProxyPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                                contentDescription = if (showProxyPassword) "隐藏密码" else "显示密码"
                                            )
                                        }
                                    },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false)
                                )
                            }
                            if (socks5Error != null) {
                                Text(
                                    text = socks5Error,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.error
                                )
                            }
                            OutlinedButton(
                                onClick = onTestSocks5Proxy,
                                modifier = Modifier.fillMaxWidth(),
                                enabled = canRunDiagnostics && socks5Error == null
                            ) {
                                Text("测试 SOCKS5 代理连通性与 UDP")
                            }
                        }
                    }
                }
                SettingsDisclosure(
                    title = "高级参数 · NAI / SMSC / AID",
                    expanded = showAdvanced,
                    onToggle = { showAdvanced = !showAdvanced }
                )
                if (showAdvanced) {
                    ParameterField(
                        value = config.naiOverride,
                        onValueChange = { update(config.copy(naiOverride = it)) },
                        label = "NAI 覆盖",
                        hint = "留空时按 3GPP 标准生成"
                    )
                    ParameterField(
                        value = config.smscOverride,
                        onValueChange = { update(config.copy(smscOverride = it)) },
                        label = "SMSC 短信中心号码",
                        hint = state.learnedSmsc?.let { "当前自动获取：$it" } ?: "留空时从卡内读取或收信学习",
                        keyboardType = KeyboardType.Phone
                    )
                    ParameterField(
                        value = config.usimAidOverride,
                        onValueChange = { update(config.copy(usimAidOverride = it)) },
                        label = "USIM 完整 AID（可选）",
                        hint = "留空自动匹配常见完整 AID，例 A0000000871002FF47F00189000001FF"
                    )
                    if (!SimAidResolver.isValidOptionalAidInput(config.usimAidOverride)) {
                        Text(
                            text = "USIM AID 需为 10~32 位偶数长度十六进制字符（5~16 字节）",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.error
                        )
                    }
                    ParameterField(
                        value = config.isimAidOverride,
                        onValueChange = { update(config.copy(isimAidOverride = it)) },
                        label = "ISIM 完整 AID（可选）",
                        hint = "留空时自动推导或复用 USIM"
                    )
                    if (!SimAidResolver.isValidOptionalAidInput(config.isimAidOverride)) {
                        Text(
                            text = "ISIM AID 需为 10~32 位偶数长度十六进制字符（5~16 字节）",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.error
                        )
                    }
                    if (config.usimAidOverride.isNotBlank() || config.isimAidOverride.isNotBlank()) {
                        TextButton(
                            onClick = { update(config.copy(usimAidOverride = "", isimAidOverride = "")) }
                        ) {
                            Text("清空自定义 AID（恢复自动匹配）")
                        }
                    }
                }
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onUpdateConfig(config, true) }
                ) {
                    Text("保存配置")
                }
            }

            SettingsSectionCard(Icons.Rounded.BugReport, "连接诊断") {
                SettingHint(if (canRunDiagnostics) "测试结果显示在「日志」。" else "取消连接或断开后可运行诊断。")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DiagnosticButton(
                        icon = Icons.Rounded.NetworkCheck,
                        label = "测试 ePDG",
                        onClick = onTestEpdg,
                        enabled = canRunDiagnostics,
                        modifier = Modifier.weight(1f)
                    )
                    DiagnosticButton(
                        icon = Icons.Rounded.SimCard,
                        label = "SIM 诊断",
                        onClick = onRunSimProbe,
                        enabled = canRunDiagnostics,
                        modifier = Modifier.weight(1f)
                    )
                }
                SettingsDisclosure(
                    title = if (isUsbMode) "多 IMSI 卡 · USB USAT 切回归属地" else "多 IMSI 卡 · ENVELOPE",
                    expanded = showEnvelope,
                    onToggle = { showEnvelope = !showEnvelope }
                )
                if (showEnvelope) {
                    SettingHint(
                        if (isUsbMode) {
                            "USB CCID 直连 Channel 0：完整执行 5 步标准 USAT 切号（如将 DITO 20404 切回 51566），不触碰 ISD-R 或 STK 菜单。"
                        } else {
                            "仅多 IMSI 卡按需使用：OMAPI 受限于系统 Channel 0 拦截，如需可靠切回请切换到「USB OTG 读卡器」模式执行。"
                        }
                    )
                    ParameterField(
                        value = envelopePlmn,
                        onValueChange = { envelopePlmn = it.filter { ch -> ch in '0'..'9' }.take(6) },
                        label = "归属地 PLMN",
                        hint = "5 或 6 位数字（如 DITO 填 51566）",
                        keyboardType = KeyboardType.Number
                    )
                    OutlinedButton(
                        onClick = { onTestEnvelope(envelopePlmn) },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = canRunDiagnostics && envelopePlmn.length in 5..6
                    ) {
                        Text(if (isUsbMode) "通过 USB OTG 切回归属地" else "发送 ENVELOPE")
                    }
                }
            }

            SettingsSectionCard(Icons.Rounded.Info, "关于") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    SestkBrandMark(Modifier.size(46.dp))
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(stringResource(R.string.app_name), fontWeight = FontWeight.SemiBold)
                        SettingHint(appInfo.versionLabel)
                        SettingHint(appInfo.packageName)
                    }
                }
                TextButton(onClick = { showHelp = true }) { Text("网络与资费提示") }
            }
        }
    }

    if (showSetup) CardSetupDialog(appInfo.signingFingerprints, onDismiss = { showSetup = false })
    if (showHelp) ConnectionHelpDialog(onDismiss = { showHelp = false })
    if (state.discoveredSlotAids.isNotEmpty()) {
        DiscoveredSlotAidDialog(
            slots = state.discoveredSlotAids,
            onSelect = onApplyDiscoveredSlotAids,
            onDismiss = onDismissDiscoveredSlotAids
        )
    }
}

@Composable
private fun ParameterField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    hint: String,
    keyboardType: KeyboardType = KeyboardType.Ascii
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        placeholder = { Text(hint) },
        singleLine = true,
        shape = RoundedCornerShape(12.dp),
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType, autoCorrectEnabled = false)
    )
}

@Composable
private fun ReaderModeChip(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = if (selected) colors.primaryContainer else colors.surfaceContainerLow,
        contentColor = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) colors.primary else colors.outlineVariant
        )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun DiagnosticButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(label)
    }
}

@Composable
private fun SettingHint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun SettingsDisclosure(title: String, expanded: Boolean, onToggle: () -> Unit) {
    TextButton(
        onClick = onToggle,
        modifier = Modifier.semantics { stateDescription = if (expanded) "已展开" else "已收起" }
    ) {
        Icon(
            imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
            contentDescription = null,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(title)
    }
}

@Composable
private fun SettingsSectionCard(icon: ImageVector, title: String, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, colors.outlineVariant),
        colors = CardDefaults.outlinedCardColors(containerColor = colors.surface)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    modifier = Modifier.size(34.dp),
                    shape = RoundedCornerShape(10.dp),
                    color = colors.primaryContainer,
                    contentColor = colors.onPrimaryContainer
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(icon, contentDescription = null, modifier = Modifier.size(19.dp))
                    }
                }
                Text(
                    text = title,
                    modifier = Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }
            content()
        }
    }
}

@Composable
private fun ConnectionHelpDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("网络与资费提示") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                HelpNote("ePDG 超时 / 地区 IP 限制", "若日志解析到 198.18.0.0/15，可能是本机代理 TUN 的 fake-ip，可将 3gppnetwork.org 排除 fake-ip。若运营商限制来源地区 IP，可在「连接参数」开启内置 SOCKS5 UDP 代理（需代理与上游节点支持 UDP ASSOCIATE）。")
                HelpNote("VOXI 费用", "VoWiFi 上线不代表免费。请在 VOXI 账户核对套餐、余额及实际用量或扣费明细。")
                HelpNote("锁屏后离线", "检查系统电池管理是否限制本应用后台运行，并开启通知以接收来电和短信提醒。")
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("知道了") } }
    )
}

@Composable
private fun HelpNote(title: String, text: String) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Text(text)
    }
}

@Composable
private fun DiscoveredSlotAidDialog(
    slots: List<DiscoveredSlotAids>,
    onSelect: (DiscoveredSlotAids) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择要填入的卡槽 AID") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("通过 Shizuku 读取到多个在位卡槽，点选即可自动填入并重新读卡：", style = MaterialTheme.typography.bodySmall)
                for (slot in slots) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(slot) },
                        shape = RoundedCornerShape(12.dp),
                        color = colors.surfaceContainerHigh,
                        border = BorderStroke(1.dp, colors.outlineVariant)
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(slot.displayLabel, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            if (slot.usimAid.isNotBlank()) {
                                Text(
                                    text = "USIM: ${slot.usimAid}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                            if (slot.isimAid.isNotBlank()) {
                                Text(
                                    text = "ISIM: ${slot.isimAid}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
