package com.sonicpulse.music.benchmark

import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Macrobenchmark suite measuring SonicPulse cold startup latency and 60/120fps Home/Library scroll jank.
 * Run on a physical device with: ./gradlew :benchmark:connectedBenchmarkAndroidTest
 */
@RunWith(AndroidJUnit4::class)
class SonicPulseMacrobenchmark {

    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun startupColdBaselineProfile() = benchmarkRule.measureRepeated(
        packageName = PACKAGE_NAME,
        metrics = listOf(StartupTimingMetric()),
        iterations = 5,
        startupMode = StartupMode.COLD,
        compilationMode = CompilationMode.Partial()
    ) {
        pressHome()
        startActivityAndWait()
    }

    @Test
    fun scrollHomeAndSwitchTabsJank() = benchmarkRule.measureRepeated(
        packageName = PACKAGE_NAME,
        metrics = listOf(FrameTimingMetric()),
        iterations = 5,
        startupMode = StartupMode.WARM,
        compilationMode = CompilationMode.Partial()
    ) {
        startActivityAndWait()
        device.wait(Until.hasObject(By.res(PACKAGE_NAME, "rvHomeFeed")), 5_000)
        val homeList = device.findObject(By.res(PACKAGE_NAME, "rvHomeFeed"))
        if (homeList != null) {
            homeList.setGestureMargin(device.displayWidth / 5)
            homeList.fling(Direction.DOWN)
            device.waitForIdle()
            homeList.fling(Direction.UP)
            device.waitForIdle()
        }

        // Switch to Library and scroll
        device.findObject(By.res(PACKAGE_NAME, "nav_library"))?.click()
        device.wait(Until.hasObject(By.res(PACKAGE_NAME, "rvLibrary")), 3_000)
        val libList = device.findObject(By.res(PACKAGE_NAME, "rvLibrary"))
        if (libList != null) {
            libList.setGestureMargin(device.displayWidth / 5)
            libList.fling(Direction.DOWN)
            device.waitForIdle()
        }
    }

    companion object {
        private const val PACKAGE_NAME = "com.sonicpulse.music"
    }
}
