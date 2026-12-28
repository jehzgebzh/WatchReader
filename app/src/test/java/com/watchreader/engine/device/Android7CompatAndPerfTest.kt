package com.watchreader.engine.device

import com.watchreader.engine.update.ApkInstallerHelper
import com.watchreader.engine.update.ApkInstallerHelper.InstallStrategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Android7CompatAndPerfTest {

    @Test
    fun resolveProfile_android7Nougat_activatesLowSpecSmoothMode() {
        val api24 = WatchPerfProfile.resolveProfile(sdkInt = 24, isLowRamDevice = false, totalMemMb = 2048L)
        val api25 = WatchPerfProfile.resolveProfile(sdkInt = 25, isLowRamDevice = false, totalMemMb = 2048L)

        for (spec in listOf(api24, api25)) {
            assertTrue(spec.isLowSpecSmoothMode)
            assertTrue(spec.simplifyCardGradients)
            assertTrue(spec.disablePageTurnAnimation)
            assertEquals(4, spec.chapterMemoryLruSize)
            assertEquals(2, spec.searchConcurrentThreads)
            assertEquals(12, spec.searchFanOutLimit)
            assertEquals(350L, spec.coldStartDeferMs)
            assertTrue(spec.tierLabel.contains("Android 7"))
        }
    }

    @Test
    fun resolveProfile_modernWatchDistinguishesLowRamVsStandard() {
        val lowRamApi30 = WatchPerfProfile.resolveProfile(sdkInt = 30, isLowRamDevice = true, totalMemMb = 768L)
        assertTrue(lowRamApi30.isLowSpecSmoothMode)
        assertTrue(lowRamApi30.simplifyCardGradients)
        assertEquals(4, lowRamApi30.chapterMemoryLruSize)
        assertEquals(12, lowRamApi30.searchFanOutLimit)

        val standardApi30 = WatchPerfProfile.resolveProfile(sdkInt = 30, isLowRamDevice = false, totalMemMb = 2048L)
        assertFalse(standardApi30.isLowSpecSmoothMode)
        assertFalse(standardApi30.simplifyCardGradients)
        assertFalse(standardApi30.disablePageTurnAnimation)
        assertEquals(8, standardApi30.chapterMemoryLruSize)
        assertEquals(4, standardApi30.searchConcurrentThreads)
        assertEquals(24, standardApi30.searchFanOutLimit)
        assertEquals(0L, standardApi30.coldStartDeferMs)
    }

    @Test
    fun apkInstaller_android7SelectsIntentFirstChainSafely() {
        val genericApi24 = ApkInstallerHelper.selectTierOrder(
            isHuaweiOrHonor = false,
            sdkInt = 24,
            strategy = InstallStrategy.AUTO
        )
        val huaweiApi25 = ApkInstallerHelper.selectTierOrder(
            isHuaweiOrHonor = true,
            sdkInt = 25,
            strategy = InstallStrategy.AUTO
        )
        assertEquals(listOf("ACTION_VIEW", "ACTION_INSTALL_PACKAGE", "SESSION"), genericApi24)
        assertEquals(listOf("ACTION_VIEW", "ACTION_INSTALL_PACKAGE", "SESSION"), huaweiApi25)
    }
}
