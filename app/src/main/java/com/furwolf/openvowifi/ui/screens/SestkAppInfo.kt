package com.furwolf.openvowifi.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Key, contentDescription = null) },
        title = { Text("卡侧开通与签名") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("先确认运营商已开通 Wi‑Fi Calling。使用支持自定义 ARA-M 的 eSTK.me 卡时：")
                Text("SIM 工具箱 → Settings → ARA-M SHA-1", fontWeight = FontWeight.SemiBold)
                Text("把下方指纹填入空槽，保留已有条目。写入后切换一次飞行模式或重启，再回来读卡。重新签名安装后需核对新指纹。")
                if (signingFingerprints.isEmpty()) {
                    Text("系统未返回当前安装包的签名证书。")
                }
                signingFingerprints.forEachIndexed { index, fingerprint ->
                    Text(
                        text = if (signingFingerprints.size == 1) "本机 APK 证书 SHA-1" else "本机 APK 证书 SHA-1 · ${index + 1}",
                        style = MaterialTheme.typography.labelLarge
                    )
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        Text(
                            text = fingerprint,
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    TextButton(onClick = { copySigningFingerprint(context, fingerprint) }) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("复制 SHA-1")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } }
    )
}

private fun copySigningFingerprint(context: Context, fingerprint: String) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText("APK SHA-1", fingerprint))
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(context, "已复制签名证书 SHA-1", Toast.LENGTH_SHORT).show()
    }
}
