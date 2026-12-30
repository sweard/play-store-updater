package dev.zole.playstoreupdater

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal const val DEFAULT_STATUS = "可以检查 APKMirror 上的最新版本。"

internal data class UpdaterScreenState(
    val installed: Boolean = false,
    val installedVersion: String = "正在读取…",
    val device: String = "",
    val candidateVersion: String? = null,
    val status: String = DEFAULT_STATUS,
    val busy: Boolean = false,
    val canInstall: Boolean = false,
    val toolMessage: String? = null,
    val toolRelease: String? = null,
    val toolBusy: Boolean = false,
    val toolCached: Boolean = false,
)

private val updaterColors = lightColorScheme(
    primary = Color(0xff006c58),
    onPrimary = Color.White,
    background = Color(0xfff4f7f5),
    onBackground = Color(0xff142620),
    surface = Color.White,
    onSurface = Color(0xff142620),
    surfaceVariant = Color(0xffebf1ee),
    onSurfaceVariant = Color(0xff455e54),
    secondaryContainer = Color(0xffe5f2eb),
    onSecondaryContainer = Color(0xff142620),
)

private val keepLineHeight = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)

private val updaterTypography = Typography(
    headlineLarge = TextStyle(fontSize = 30.sp, lineHeight = 39.sp, fontWeight = FontWeight.Medium),
    titleLarge = TextStyle(
        fontSize = 20.sp, lineHeight = 29.sp, fontWeight = FontWeight.Medium, lineHeightStyle = keepLineHeight,
    ),
    titleMedium = TextStyle(
        fontSize = 19.sp, lineHeight = 28.sp, fontWeight = FontWeight.Medium, lineHeightStyle = keepLineHeight,
    ),
    labelMedium = TextStyle(fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium),
    bodyMedium = TextStyle(fontSize = 15.sp, lineHeight = 21.sp),
    bodySmall = TextStyle(fontSize = 14.sp, lineHeight = 19.sp, lineHeightStyle = keepLineHeight),
    labelLarge = TextStyle(fontSize = 15.sp, lineHeight = 21.sp),
)

@Composable
internal fun UpdaterScreen(
    state: UpdaterScreenState,
    onCheck: () -> Unit,
    onInstall: () -> Unit,
    onImport: () -> Unit,
    onOpenSource: () -> Unit,
    onCheckTool: () -> Unit,
    onDownloadTool: () -> Unit,
    onDismissTool: () -> Unit,
) {
    MaterialTheme(colorScheme = updaterColors, typography = updaterTypography) {
        val colors = MaterialTheme.colorScheme
        val text = MaterialTheme.typography
        state.toolMessage?.let { message ->
            AlertDialog(
                modifier = Modifier.fillMaxWidth(),
                onDismissRequest = { if (!state.toolBusy) onDismissTool() },
                title = { Text("检查工具更新") },
                text = {
                    Column {
                        Text("当前工具版本 v${BuildConfig.VERSION_NAME}", style = text.bodySmall)
                        Spacer(Modifier.height(8.dp))
                        Column(Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(message)
                            if (state.toolBusy) {
                                Spacer(Modifier.height(8.dp))
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                        }
                    }
                },
                confirmButton = {
                    if (!state.toolBusy && state.toolRelease != null) {
                        TextButton(onClick = onDownloadTool) {
                            Text(if (state.toolCached) "重新安装" else "下载并安装")
                        }
                    } else {
                        TextButton(onClick = onDismissTool, enabled = !state.toolBusy) { Text("关闭") }
                    }
                },
                dismissButton = {
                    if (state.toolRelease != null && !state.toolBusy) {
                        TextButton(onClick = onDismissTool) { Text("稍后再说") }
                    }
                },
            )
        }
        Surface(modifier = Modifier.fillMaxSize(), color = colors.background) {
            Column(
                modifier = Modifier
                    .safeDrawingPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 22.dp, top = 24.dp, end = 22.dp, bottom = 20.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Play 商店更新", Modifier.weight(1f).semantics { heading() }, style = text.headlineLarge)
                    TextButton(onClick = onCheckTool, enabled = !state.busy && !state.toolBusy) {
                        Text("检查工具更新", style = text.labelMedium)
                    }
                }
                Spacer(Modifier.height(24.dp))

                VersionCard("本机版本", colors.surface) {
                    Spacer(Modifier.height(8.dp))
                    Text(state.installedVersion, style = text.titleLarge)
                    Spacer(Modifier.height(6.dp))
                    Text(state.device, color = colors.onSurfaceVariant, style = text.bodySmall)
                }
                Spacer(Modifier.height(12.dp))

                VersionCard("更新状态", colors.secondaryContainer) {
                    state.candidateVersion?.let { version ->
                        Spacer(Modifier.height(8.dp))
                        Text(version, style = text.titleMedium)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = state.status,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = colors.onSurfaceVariant,
                        style = text.bodyMedium,
                    )
                    if (state.busy) {
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
                Spacer(Modifier.height(20.dp))

                UpdaterButton(
                    label = if (state.installed) "检查并下载更新" else "检查并下载安装包",
                    onClick = onCheck,
                    enabled = !state.busy,
                    style = if (state.canInstall) ButtonStyle.Outlined else ButtonStyle.Primary,
                )
                if (state.canInstall) {
                    Spacer(Modifier.height(8.dp))
                    UpdaterButton(
                        label = if (state.installed) "安装更新" else "安装 Google Play",
                        onClick = onInstall,
                        enabled = !state.busy,
                        style = ButtonStyle.Primary,
                    )
                }
                Spacer(Modifier.height(12.dp))
                UpdaterButton("导入 APKM 文件", onImport, enabled = !state.busy)
                Spacer(Modifier.height(4.dp))
                UpdaterButton("在浏览器中打开 APKMirror", onOpenSource)
            }
        }
    }
}

@Composable
private fun VersionCard(title: String, color: Color, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = color,
    ) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 16.dp)) {
            Text(
                text = title,
                modifier = Modifier.semantics { heading() },
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.labelMedium,
            )
            content()
        }
    }
}

private enum class ButtonStyle { Primary, Outlined, Secondary }

@Composable
private fun UpdaterButton(
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    style: ButtonStyle = ButtonStyle.Secondary,
) {
    val colors = MaterialTheme.colorScheme
    val primary = style == ButtonStyle.Primary
    val container = when (style) {
        ButtonStyle.Primary -> colors.primary
        ButtonStyle.Outlined -> colors.secondaryContainer
        ButtonStyle.Secondary -> colors.surfaceVariant
    }
    val muted = Color(0xff79958a)
    Button(
        modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        border = if (style == ButtonStyle.Outlined) BorderStroke(1.dp, if (enabled) colors.primary else muted) else null,
        colors = ButtonDefaults.buttonColors(
            containerColor = container,
            contentColor = if (primary) colors.onPrimary else colors.primary,
            disabledContainerColor = container,
            disabledContentColor = if (primary) Color(0xffcedbd6) else muted,
        ),
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}

@Preview(showBackground = true, widthDp = 392)
@Composable
private fun UpdaterScreenPreview() {
    UpdaterScreen(
        state = UpdaterScreenState(
            installed = true,
            installedVersion = "54.3.07-29 [0] [PR] 1022292552\n版本代码 85430720",
            device = "Android API 37 · arm64-v8a",
        ),
        onCheck = {},
        onInstall = {},
        onImport = {},
        onOpenSource = {},
        onCheckTool = {},
        onDownloadTool = {},
        onDismissTool = {},
    )
}
