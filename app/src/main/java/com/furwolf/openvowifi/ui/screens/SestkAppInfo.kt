package com.furwolf.openvowifi.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.furwolf.openvowifi.ui.theme.GlassDialog
import com.furwolf.openvowifi.ui.theme.LiquidGlassTheme
import kotlinx.coroutines.delay
import java.security.MessageDigest
import java.util.Locale

internal data class InstalledAppInfo(
    val packageName: String,
    val versionName: String?,
    val versionCode: Long?,
    val signingFingerprints: List<String>
) {
    val versionLabel: String
        get() = versionCode?.let { "版本 ${versionName ?: "未命名"} · 构建 $it" } ?: "版本信息未读取到"
}

@Composable
internal fun rememberInstalledAppInfo(): InstalledAppInfo {
    val context = LocalContext.current
    return remember(context) { readInstalledAppInfo(context) }
}

@Suppress("DEPRECATION")
private fun readInstalledAppInfo(context: Context): InstalledAppInfo {
    val packageName = context.packageName
    val flags = PackageManager.GET_SIGNING_CERTIFICATES
    val info = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            context.packageManager.getPackageInfo(packageName, flags)
        }
    } catch (_: PackageManager.NameNotFoundException) {
        null
    } catch (_: SecurityException) {
        null
    }
    // ARA-M SHA-1 needs the public certificate of this APK, not its signing history.
    val fingerprints = info?.signingInfo?.apkContentsSigners.orEmpty().map { signature ->
        MessageDigest.getInstance("SHA-1").digest(signature.toByteArray()).joinToString("") {
            "%02X".format(Locale.ROOT, it.toInt() and 0xFF)
        }
    }.distinct()
    return InstalledAppInfo(packageName, info?.versionName, info?.longVersionCode, fingerprints)
}

@Composable
internal fun CardSetupDialog(signingFingerprints: List<String>, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val view = LocalView.current
    val glass = LiquidGlassTheme.colors
    var copyTick by remember { mutableIntStateOf(0) }
    var copiedFlash by remember { mutableStateOf(false) }
    LaunchedEffect(copyTick) {
        if (copyTick > 0) {
            copiedFlash = true
            delay(1200L)
            copiedFlash = false
        }
    }

    GlassDialog(onDismissRequest = onDismiss) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(glass.accentSoft)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Key,
                    contentDescription = null,
                    tint = glass.accent,
                    modifier = Modifier.size(17.dp)
                )
            }
            Text(
                text = "卡侧开通与签名指纹",
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = glass.fg
            )
        }

        Spacer(Modifier.height(12.dp))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "先确认运营商已开通 Wi‑Fi Calling。使用支持自定义 ARA-M 的 eSTK.me 卡时：",
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                color = glass.muted
            )
            Text(
                text = "SIM 工具箱 → eSTK.ME → Settings → ARA-M SHA-1",
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = glass.fg
            )
            Text(
                text = "把下方指纹填入空槽，保留已有条目。写入后切换一次飞行模式或重启，再回来读卡。重新签名安装后需核对新指纹。",
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = glass.muted
            )
            if (signingFingerprints.isEmpty()) {
                Text("系统未返回当前安装包的签名证书。", fontSize = 12.sp, color = glass.muted)
            }
            signingFingerprints.forEachIndexed { index, fingerprint ->
                Text(
                    text = if (signingFingerprints.size == 1) "本机 APK 证书 SHA-1" else "本机 APK 证书 SHA-1 · ${index + 1}",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = glass.fg
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(glass.glassInput)
                        .border(BorderStroke(1.dp, glass.rimSubtle), RoundedCornerShape(14.dp))
                        .padding(12.dp)
                ) {
                    Text(
                        text = fingerprint,
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = glass.fg
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            signingFingerprints.firstOrNull()?.let { fp ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(if (copiedFlash) glass.onlineBg else glass.accentSoft)
                        .clickable {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            copySigningFingerprint(context, fp)
                            copyTick++
                        }
                        .padding(horizontal = 14.dp, vertical = 9.dp)
                ) {
                    Icon(
                        imageVector = if (copiedFlash) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        tint = if (copiedFlash) glass.onlineFg else glass.accentOnSoft,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = if (copiedFlash) "已复制" else "复制 SHA-1",
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (copiedFlash) glass.onlineFg else glass.accentOnSoft
                    )
                }
                Spacer(Modifier.width(8.dp))
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(glass.accentFill)
                    .clickable(onClick = onDismiss)
                    .padding(horizontal = 18.dp, vertical = 9.dp)
            ) {
                Text(
                    text = "关闭",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = glass.onAccent
                )
            }
        }
    }
}

private fun copySigningFingerprint(context: Context, fingerprint: String) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText("APK SHA-1", fingerprint))
}
