package com.apparence.camerawesome.cameraX

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForcedFpsStrategyTest {

    @Test
    fun detectsSamsungByManufacturerOrBrand() {
        assertTrue(ForcedFpsStrategy.isSamsungDevice(manufacturer = "samsung", brand = "samsung"))
        assertTrue(ForcedFpsStrategy.isSamsungDevice(manufacturer = "Samsung", brand = "other"))
        assertTrue(ForcedFpsStrategy.isSamsungDevice(manufacturer = "other", brand = "SAMSUNG"))
        assertFalse(ForcedFpsStrategy.isSamsungDevice(manufacturer = "OnePlus", brand = "OnePlus"))
        assertFalse(ForcedFpsStrategy.isSamsungDevice(manufacturer = "Google", brand = "google"))
    }

    @Test
    fun samsungApi29PlusUsesFourStepLadder() {
        val ladder = ForcedFpsStrategy.ladderForDevice(
            manufacturer = "samsung",
            brand = "samsung",
            sdkInt = Build.VERSION_CODES.Q,
        )
        assertEquals(
            listOf(
                ForcedFpsStrategy.SAMSUNG_MAX_FPS,
                ForcedFpsStrategy.SAMSUNG_SDK_CLIENT,
                ForcedFpsStrategy.PLAIN_RISE,
                ForcedFpsStrategy.SAMSUNG_VIDEO_MODE,
            ),
            ladder,
        )
    }

    @Test
    fun samsungBelowApi29UsesPlainOnly() {
        val ladder = ForcedFpsStrategy.ladderForDevice(
            manufacturer = "samsung",
            brand = "samsung",
            sdkInt = Build.VERSION_CODES.P,
        )
        assertEquals(listOf(ForcedFpsStrategy.PLAIN), ladder)
    }

    @Test
    fun nonSamsungUsesPlainOnly() {
        val ladder = ForcedFpsStrategy.ladderForDevice(
            manufacturer = "OnePlus",
            brand = "OnePlus",
            sdkInt = 33,
        )
        assertEquals(listOf(ForcedFpsStrategy.PLAIN), ladder)
    }

    @Test
    fun wireNamesAreUniqueAndStable() {
        val names = ForcedFpsStrategy.values().map { it.wireName }
        assertEquals(names.size, names.toSet().size)
        assertEquals("plain", ForcedFpsStrategy.PLAIN.wireName)
        assertEquals("samsung_max_fps", ForcedFpsStrategy.SAMSUNG_MAX_FPS.wireName)
        assertEquals("samsung_sdk_client", ForcedFpsStrategy.SAMSUNG_SDK_CLIENT.wireName)
        assertEquals("plain_rise", ForcedFpsStrategy.PLAIN_RISE.wireName)
        assertEquals("samsung_video_mode", ForcedFpsStrategy.SAMSUNG_VIDEO_MODE.wireName)
    }
}
