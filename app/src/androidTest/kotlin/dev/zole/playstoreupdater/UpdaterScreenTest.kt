package dev.zole.playstoreupdater

import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
