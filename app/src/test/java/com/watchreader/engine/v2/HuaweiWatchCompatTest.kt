package com.watchreader.engine.v2

import com.watchreader.engine.device.WatchBrandPreset
import com.watchreader.engine.device.WatchDeviceDetector
import com.watchreader.engine.update.ManifestCheckDecision
import com.watchreader.engine.update.ReleaseUpdateManifest
import com.watchreader.engine.update.WatchUpdateManager
import com.watchreader.engine.web.WebViewHealthManager
import com.watchreader.engine.web.WebViewHealthStatus
import com.watchreader.server.LanAddressResolver
import com.watchreader.server.LanNetworkKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Automated verification for Huawei Android smartwatch adaptation (Watch 2 Wear OS API 26,
 * Watch 3/4/4 Pro Android-APK runtime API 29-31, Watch Kids Android 8.1-11).
 * Excludes native HarmonyOS / LiteOS.
 */
class HuaweiWatchCompatTest {

    @Test
    fun detectHuaweiWatch2WearOs_roundEvenWhenFlagMissing() {
        val detected = WatchDeviceDetector.detectRaw(
            manufacturer = "HUAWEI",
            brand = "HUAWEI",
            model = "LEO-BX9",
            device = "sawfish",
            systemIsRound = false,
            widthDp = 195,
            heightDp = 195,
            densityDpi = 320
        )
        assertTrue(detected.detectedIsRound)
        assertEquals(WatchBrandPreset.HUAWEI_ANDROID, detected.matchedPreset)
    }

    @Test
    fun detectHuaweiWatch3And4AndroidApkMode_forcesRoundSafeArea() {
        val watch3 = WatchDeviceDetector.detectRaw(
            manufacturer = "HUAWEI",
            brand = "HUAWEI",
            model = "GLL-AL00",
            device = "GLL",
            systemIsRound = false,
            widthDp = 233,
            heightDp = 233,
            densityDpi = 320
        )
        assertTrue(watch3.detectedIsRound)
        assertEquals(WatchBrandPreset.HUAWEI_ANDROID, watch3.matchedPreset)

        val watch4Pro = WatchDeviceDetector.detectRaw(
            manufacturer = "HUAWEI",
            brand = "HUAWEI",
            model = "MDS-AL00",
            device = "MDS",
            systemIsRound = false,
            widthDp = 233,
            heightDp = 233,
            densityDpi = 320
        )
        assertTrue(watch4Pro.detectedIsRound)
        assertEquals(WatchBrandPreset.HUAWEI_ANDROID, watch4Pro.matchedPreset)
    }

    @Test
    fun detectHuaweiKidsSquareWatch_usesSquarePreset() {
        val kids = WatchDeviceDetector.detectRaw(
            manufacturer = "HUAWEI",
            brand = "HUAWEI",
            model = "ASN-AL10",
            device = "HUAWEI Watch Kids 4 Pro",
            systemIsRound = false,
            widthDp = 180,
            heightDp = 200,
            densityDpi = 320
        )
        assertFalse(kids.detectedIsRound)
        assertEquals(WatchBrandPreset.HUAWEI_SQUARE, kids.matchedPreset)
    }

    @Test
    fun lanResolverRejectsHuaweiBluetoothPanAndTunnels() {
        val btPan = LanAddressResolver.classifyInterfaceName("bt-pan")
        assertEquals(LanNetworkKind.BLUETOOTH_ONLY, btPan.kind)
        assertFalse(btPan.usable)

        val bnep = LanAddressResolver.classifyInterfaceName("bnep0")
        assertEquals(LanNetworkKind.BLUETOOTH_ONLY, bnep.kind)
        assertFalse(bnep.usable)

        val tun = LanAddressResolver.classifyInterfaceName("tun0")
        assertFalse(tun.usable)

        val v4Rmnet = LanAddressResolver.classifyInterfaceName("v4-rmnet0")
        assertEquals(LanNetworkKind.CELLULAR_ONLY, v4Rmnet.kind)
        assertFalse(v4Rmnet.usable)

        val wlan = LanAddressResolver.classifyInterfaceName("wlan0")
        assertEquals(LanNetworkKind.WIFI_LAN, wlan.kind)
        assertTrue(wlan.usable)

        val swlan = LanAddressResolver.classifyInterfaceName("swlan0")
        assertEquals(LanNetworkKind.HOTSPOT_OR_ETH, swlan.kind)
        assertTrue(swlan.usable)
    }

    @Test
    fun huaweiWebViewPackageIsRecognizedAsAvailable() {
        val status = WebViewHealthManager.evaluatePackage(
            packageName = "com.huawei.webview",
            versionName = "114.0.5735.196"
        )
        assertTrue(status is WebViewHealthStatus.Available)
        assertTrue(status.isReady)
    }

    @Test
    fun otaUpdateAcceptsMinSdk26OnHuaweiWatch2Api26() {
        val manifest = ReleaseUpdateManifest(
            packageName = "com.watchreader",
            versionCode = 25,
            versionName = "2.2.0",
            minSdk = 26,
            apkUrl = "https://example.com/WatchReader-v2.2.0.apk",
            sizeBytes = 1850000L,
            sha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            signerSha256 = "ef5829bfe0525f94d570fc917f9372079df029fb6a9771ba5f0b98040e83fdd1"
        )
        val decision = WatchUpdateManager.evaluateManifest(
            manifest = manifest,
            currentPackageName = "com.watchreader",
            currentVersionCode = 24,
            currentVersionName = "2.1.3",
            deviceSdkInt = 26,
            installedSignerSha256 = "ef5829bfe0525f94d570fc917f9372079df029fb6a9771ba5f0b98040e83fdd1"
        )
        assertTrue(decision is ManifestCheckDecision.UpdateAvailable)
    }
}
