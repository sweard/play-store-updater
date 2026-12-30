package dev.zole.playstoreupdater

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class UpdaterScreenTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun firstInstallUsesInstallLabelsAndInvokesActions() {
        var toolChecked = false
        var checked = false
        var installRequested = false
        compose.setContent {
            UpdaterScreen(
                state = UpdaterScreenState(
                    installedVersion = "未安装 Google Play 商店",
                    canInstall = true,
                ),
                onCheck = { checked = true },
                onInstall = { installRequested = true },
                onImport = {},
                onOpenSource = {},
                onCheckTool = { toolChecked = true },
                onDownloadTool = {},
                onDismissTool = {},
            )
        }
        compose.onNodeWithText("未安装 Google Play 商店").assertIsDisplayed()
        compose.onNodeWithText("检查工具更新").assertIsDisplayed().performClick()
        compose.onNodeWithText("检查并下载安装包").performClick()
        compose.onNodeWithText("安装 Google Play").performClick()
        compose.runOnIdle {
            assertTrue(toolChecked)
            assertTrue(checked)
            assertTrue(installRequested)
        }
    }

    @Test
    fun toolDialogKeepsSizeWhenCheckCompletes() {
        val state = mutableStateOf(UpdaterScreenState(toolBusy = true, toolMessage = "正在检查 GitHub 正式版…"))
        compose.setContent {
            UpdaterScreen(
                state = state.value,
                onCheck = {},
                onInstall = {},
                onImport = {},
                onOpenSource = {},
                onCheckTool = {},
                onDownloadTool = {},
                onDismissTool = {},
            )
        }
        val dialog = compose.onNode(isDialog())
        val checkingSize = dialog.fetchSemanticsNode().size
        compose.onNodeWithText("关闭").assertIsNotEnabled()
        compose.runOnIdle {
            state.value = state.value.copy(toolBusy = false, toolMessage = "当前工具已是最新版本。")
        }
        compose.onNodeWithText("当前工具已是最新版本。").assertIsDisplayed()
        assertEquals(checkingSize, dialog.fetchSemanticsNode().size)
        compose.runOnIdle {
            state.value = state.value.copy(toolRelease = "v1.0.7", toolMessage = "发现工具新版本 v1.0.7，是否下载并安装？")
        }
        compose.onNodeWithText("下载并安装").assertIsDisplayed()
        assertEquals(checkingSize, dialog.fetchSemanticsNode().size)
        compose.runOnIdle {
            state.value = state.value.copy(toolCached = true, toolMessage = "工具 v1.0.7 的安装包已保留，是否重新安装？")
        }
        compose.onNodeWithText("重新安装").assertIsDisplayed()
        assertEquals(checkingSize, dialog.fetchSemanticsNode().size)
    }

    @Test
    fun busyUpdateDisablesActionsAndShowsProgress() {
        compose.setContent {
            UpdaterScreen(
                state = UpdaterScreenState(
                    installed = true,
                    canInstall = true,
                    busy = true,
                    status = "正在检查 APKMirror 的最新发布版本…",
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
        compose.onNodeWithText("检查工具更新").assertIsNotEnabled()
        compose.onNodeWithText("检查并下载更新").assertIsNotEnabled()
        compose.onNodeWithText("安装更新").assertIsNotEnabled()
        compose.onNodeWithText("导入 APKM 文件").assertIsNotEnabled()
        compose.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate),
        ).assertIsDisplayed()
    }
}
