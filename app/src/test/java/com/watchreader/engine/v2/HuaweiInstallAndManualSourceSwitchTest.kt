package com.watchreader.engine.v2

import android.content.pm.PackageInstaller
import android.os.Build
import com.watchreader.data.repo.SourceRepository
import com.watchreader.engine.update.ApkInstallerHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HuaweiInstallAndManualSourceSwitchTest {

    @Test
    fun huaweiAndroid9PlusPrioritizesPackageInstallerSessionWhileLegacyUsesIntentFirst() {
        assertTrue(ApkInstallerHelper.isHuaweiOrHonorDevice("HUAWEI", "HUAWEI"))
        assertTrue(ApkInstallerHelper.isHuaweiOrHonorDevice("HONOR", "HONOR"))
        assertFalse(ApkInstallerHelper.isHuaweiOrHonorDevice("OPPO", "OPPO"))

        // Huawei Watch 3 / 4 / Kids on API 28+ -> SESSION first (bypasses FileProvider URI error)
        assertEquals(
            listOf("SESSION", "ACTION_VIEW", "ACTION_INSTALL_PACKAGE"),
            ApkInstallerHelper.selectTierOrder(
                isHuaweiOrHonor = true,
                sdkInt = Build.VERSION_CODES.Q,
                strategy = ApkInstallerHelper.InstallStrategy.AUTO
            )
        )

        // Huawei Watch 2 (Android 8.0 API 26) -> ACTION_VIEW / ACTION_INSTALL_PACKAGE first
        assertEquals(
            listOf("ACTION_VIEW", "ACTION_INSTALL_PACKAGE", "SESSION"),
            ApkInstallerHelper.selectTierOrder(
                isHuaweiOrHonor = true,
                sdkInt = Build.VERSION_CODES.O,
                strategy = ApkInstallerHelper.InstallStrategy.AUTO
            )
        )

        // Explicit manual strategy overrides always respected
        assertEquals(
            listOf("ACTION_VIEW", "ACTION_INSTALL_PACKAGE", "SESSION"),
            ApkInstallerHelper.selectTierOrder(
                isHuaweiOrHonor = true,
                sdkInt = Build.VERSION_CODES.R,
                strategy = ApkInstallerHelper.InstallStrategy.PREFER_INTENT
            )
        )
        assertEquals(
            listOf("SESSION", "ACTION_VIEW", "ACTION_INSTALL_PACKAGE"),
            ApkInstallerHelper.selectTierOrder(
                isHuaweiOrHonor = false,
                sdkInt = Build.VERSION_CODES.R,
                strategy = ApkInstallerHelper.InstallStrategy.PREFER_SESSION
            )
        )
    }

    @Test
    fun packageInstallerFailureReasonsMapToActionableChineseDiagnostics() {
        val conflictWebView = ApkInstallerHelper.formatSessionFailureReason(
            status = PackageInstaller.STATUS_FAILURE_CONFLICT,
            rawMessage = "INSTALL_FAILED_UPDATE_INCOMPATIBLE",
            isWebViewApk = true
        )
        assertTrue(conflictWebView.contains("签名冲突"))
        assertTrue(conflictWebView.contains("WebView"))

        val blockedWebView = ApkInstallerHelper.formatSessionFailureReason(
            status = PackageInstaller.STATUS_FAILURE_BLOCKED,
            rawMessage = "INSTALL_FAILED_USER_RESTRICTED",
            isWebViewApk = true
        )
        assertTrue(blockedWebView.contains("华为"))
        assertTrue(blockedWebView.contains("导出 APK"))

        val storage = ApkInstallerHelper.formatSessionFailureReason(
            status = PackageInstaller.STATUS_FAILURE_STORAGE,
            rawMessage = "INSTALL_FAILED_INSUFFICIENT_STORAGE",
            isWebViewApk = true
        )
        assertTrue(storage.contains("存储空间不足"))

        val incompat = ApkInstallerHelper.formatSessionFailureReason(
            status = PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
            rawMessage = "INSTALL_FAILED_NO_MATCHING_ABIS",
            isWebViewApk = true
        )
        assertTrue(incompat.contains("不兼容"))
    }

    @Test
    fun manualSourceSwitchSkipsAlreadyTriedSourcesAndCyclesThroughRemainingBatches() {
        val enabled = listOf(10L, 20L, 30L, 40L, 50L)

        // 1. After trying source 10, next manual switch picks untried 20
        assertEquals(
            20L,
            SourceRepository.pickNextManualSwitchSourceId(
                enabledSourceIds = enabled,
                currentActiveId = 10L,
                triedSourceIds = setOf(10L)
            )
        )

        // 2. After trying 10 and 20, next manual switch picks untried 30
        assertEquals(
            30L,
            SourceRepository.pickNextManualSwitchSourceId(
                enabledSourceIds = enabled,
                currentActiveId = 20L,
                triedSourceIds = setOf(10L, 20L)
            )
        )

        // 3. When all sources were tried, wraps cleanly to next source after currentActiveId
        assertEquals(
            10L,
            SourceRepository.pickNextManualSwitchSourceId(
                enabledSourceIds = enabled,
                currentActiveId = 50L,
                triedSourceIds = enabled.toSet()
            )
        )

        // 4. Empty enabled list returns null safely
        assertNull(
            SourceRepository.pickNextManualSwitchSourceId(
                enabledSourceIds = emptyList(),
                currentActiveId = 0L,
                triedSourceIds = emptySet()
            )
        )

        // 5. Batch switch excludes already-searched sources and accurately reports remaining count
        val (batch2, rem2) = SourceRepository.selectUnsearchedBatchIds(
            orderedEnabledIds = enabled,
            excludeIds = setOf(10L, 20L),
            maxCount = 2
        )
        assertEquals(listOf(30L, 40L), batch2)
        assertEquals(1, rem2)

        val (batch3, rem3) = SourceRepository.selectUnsearchedBatchIds(
            orderedEnabledIds = enabled,
            excludeIds = setOf(10L, 20L, 30L, 40L),
            maxCount = 2
        )
        assertEquals(listOf(50L), batch3)
        assertEquals(0, rem3)

        val (batchDone, remDone) = SourceRepository.selectUnsearchedBatchIds(
            orderedEnabledIds = enabled,
            excludeIds = enabled.toSet(),
            maxCount = 2
        )
        assertTrue(batchDone.isEmpty())
        assertEquals(0, remDone)
    }
}
