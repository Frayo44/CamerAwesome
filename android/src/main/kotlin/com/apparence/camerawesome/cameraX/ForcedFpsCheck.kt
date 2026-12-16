package com.apparence.camerawesome.cameraX

import android.annotation.SuppressLint
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Range
import androidx.annotation.RequiresApi
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraState
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * How an unlisted frame rate (missing from CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
 * is requested from the camera HAL.
 *
 * Non-Samsung devices use [PLAIN] only. Samsung devices try a ladder because
 * Exynos and Snapdragon HALs differ across One UI generations:
 * 1. [SAMSUNG_MAX_FPS]: `recordingMaxFps` + `[fps, fps]` (sizes Exynos 990 / S20
 *    ISP buffers for 60 fps without setting `recordingMinFps`, which crashes some
 *    Snapdragon models like S23 Ultra).
 * 2. [SAMSUNG_SDK_CLIENT]: adds `cameraClient = 2` (Samsung SDK client), which
 *    lifts Exynos `m_adjustPreviewFpsRange`'s 30 fps gate on Exynos devices
 *    (e.g. Z Flip 7 FE Exynos 2400, Exynos S20/S21).
 * 3. [PLAIN_RISE]: no vendor tags; opens at the default 30 fps session and raises
 *    `CONTROL_AE_TARGET_FPS_RANGE` to `[fps, fps]` after frame 1 via
 *    Camera2CameraControl — safe fallback for Qualcomm models that dislike vendor
 *    keys or HALs that require a `<=30 -> 60` transition after `configure_streams`.
 * 4. [SAMSUNG_VIDEO_MODE]: last resort for newer One UI 7/8 models that expect
 *    `shootingMode = 3` (video) and `recordingMinFps` paired with `recordingMaxFps`
 *    and `cameraClient = 2`.
 */
enum class ForcedFpsStrategy(val wireName: String) {
    PLAIN("plain"),
    SAMSUNG_MAX_FPS("samsung_max_fps"),
    SAMSUNG_SDK_CLIENT("samsung_sdk_client"),
    PLAIN_RISE("plain_rise"),
    SAMSUNG_VIDEO_MODE("samsung_video_mode");

    companion object {
        private const val KEY_RECORDING_MAX_FPS = "samsung.android.control.recordingMaxFps"
        private const val KEY_RECORDING_MIN_FPS = "samsung.android.control.recordingMinFps"
        private const val KEY_CAMERA_CLIENT = "samsung.android.control.cameraClient"
        private const val KEY_SHOOTING_MODE = "samsung.android.control.shootingMode"

        /** Samsung HAL treats 2 as a Samsung Camera SDK client (fewest side effects). */
        private const val SAMSUNG_SDK_CLIENT_VALUE = 2

        /** Samsung stock SDR video shooting mode. */
        private const val SAMSUNG_SHOOTING_MODE_VIDEO = 3

        fun isSamsungDevice(
            manufacturer: String = Build.MANUFACTURER ?: "",
            brand: String = Build.BRAND ?: "",
        ): Boolean =
            manufacturer.equals("samsung", ignoreCase = true) ||
                brand.equals("samsung", ignoreCase = true)

        fun ladderForDevice(
            manufacturer: String = Build.MANUFACTURER ?: "",
            brand: String = Build.BRAND ?: "",
            sdkInt: Int = Build.VERSION.SDK_INT,
        ): List<ForcedFpsStrategy> =
            if (isSamsungDevice(manufacturer, brand) && sdkInt >= Build.VERSION_CODES.Q) {
                listOf(
                    SAMSUNG_MAX_FPS,
                    SAMSUNG_SDK_CLIENT,
                    PLAIN_RISE,
                    SAMSUNG_VIDEO_MODE,
                )
            } else {
                listOf(PLAIN)
            }

        @RequiresApi(Build.VERSION_CODES.Q)
        private fun intKey(name: String): CaptureRequest.Key<Int> =
            CaptureRequest.Key(name, Int::class.javaObjectType)
    }

    /**
     * Applies this strategy's session/request options to a CameraX use case
     * builder. Preview and VideoCapture must receive identical options so
     * SessionConfig merging never conflicts.
     */
    @SuppressLint("UnsafeOptInUsageError")
    fun <T> applyTo(extender: Camera2Interop.Extender<T>, fpsRange: Range<Int>) {
        // PLAIN_RISE leaves AE_TARGET_FPS_RANGE unset at bind time so the session
        // opens cleanly at <=30 fps and Camera2CameraControl can raise it without
        // conflicting with an ALWAYS_OVERRIDE UseCase option.
        if (this == PLAIN_RISE) return

        val fps = fpsRange.upper
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            when (this) {
                SAMSUNG_MAX_FPS -> {
                    extender.setCaptureRequestOption(intKey(KEY_RECORDING_MAX_FPS), fps)
                }
                SAMSUNG_SDK_CLIENT -> {
                    extender.setCaptureRequestOption(intKey(KEY_CAMERA_CLIENT), SAMSUNG_SDK_CLIENT_VALUE)
                    extender.setCaptureRequestOption(intKey(KEY_RECORDING_MAX_FPS), fps)
                }
                SAMSUNG_VIDEO_MODE -> {
                    extender.setCaptureRequestOption(intKey(KEY_CAMERA_CLIENT), SAMSUNG_SDK_CLIENT_VALUE)
                    extender.setCaptureRequestOption(intKey(KEY_SHOOTING_MODE), SAMSUNG_SHOOTING_MODE_VIDEO)
                    extender.setCaptureRequestOption(intKey(KEY_RECORDING_MIN_FPS), fps)
                    extender.setCaptureRequestOption(intKey(KEY_RECORDING_MAX_FPS), fps)
                }
                PLAIN, PLAIN_RISE -> Unit
            }
        }
        extender.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
    }
}

/**
 * Finds out what a forced frame rate (see [CameraXState.unlistedFpsRange])
 * really did, once per camera bind. Forcing is only a request: the phone may
 * honour it, ignore it, stutter, or fail the camera. Sensor timestamps and
 * the camera state tell which.
 *
 * Register it as the Preview's session capture callback, then [start] it with
 * the bound camera. [onResult] runs at most once, on the main thread:
 * the measured rate, or 0 with an error when the camera gave no usable video.
 */
class ForcedFpsCheck(
    private val waitForNudge: Boolean = false,
    private val onFirstFrame: (() -> Unit)? = null,
    private val onResult: (measured: Double, error: String?) -> Unit,
) : CameraCaptureSession.CaptureCallback() {
    companion object {
        /** Exposure and the session itself settle first. */
        private const val WARM_UP_NS = 600_000_000L
        private const val WINDOW_NS = 900_000_000L

        /** A longer gap is a pause (app in background), not stutter: start over. */
        private const val PAUSE_NS = 1_000_000_000L
        private const val NO_FRAMES_TIMEOUT_MS = 3500L
        private const val STALL_TIMEOUT_MS = 2000L
        private const val MAX_CHECK_DURATION_MS = 8000L
    }

    private val main = Handler(Looper.getMainLooper())
    private val readyToMeasure = AtomicBoolean(!waitForNudge)
    private val lastFrameUptimeMs = AtomicLong(0L)
    private var startedAtMs = 0L

    // Capture thread only.
    private var firstFrameNotified = false
    private var lastNs = 0L
    private var firstNs = 0L
    private var windowStartNs = 0L
    private var frames = 0
    private var measured = false

    // Main thread only.
    private var finished = false
    private var cameraState: LiveData<CameraState>? = null
    private val stateObserver = Observer<CameraState> { state ->
        when (val code = state.error?.code) {
            // The codes a bad capture request can cause. Others (camera used
            // by another app, disabled by policy) say nothing about the rate.
            CameraState.ERROR_STREAM_CONFIG,
            CameraState.ERROR_OTHER_RECOVERABLE_ERROR,
            CameraState.ERROR_CAMERA_FATAL_ERROR -> finish(0.0, "camera error $code")
        }
    }
    private val noFrames: Runnable = object : Runnable {
        override fun run() {
            if (finished) return
            // Only when the camera is open or stuck opening: a paused app moves to CLOSED/CLOSING.
            val type = cameraState?.value?.type
            if (type != CameraState.Type.OPEN && type != CameraState.Type.OPENING) return
            val nowMs = SystemClock.uptimeMillis()
            val lastMs = lastFrameUptimeMs.get()
            val stalled = lastMs == 0L || (nowMs - lastMs) >= STALL_TIMEOUT_MS
            val timedOut = (nowMs - startedAtMs) >= MAX_CHECK_DURATION_MS
            if (stalled || timedOut) {
                finish(0.0, "no frames")
            } else {
                // Frames are actively arriving (e.g. slow cold open); give measurement time to complete.
                main.postDelayed(this, STALL_TIMEOUT_MS)
            }
        }
    }

    fun start(camera: Camera) {
        if (finished) return
        startedAtMs = SystemClock.uptimeMillis()
        cameraState = camera.cameraInfo.cameraState.also { it.observeForever(stateObserver) }
        main.postDelayed(noFrames, NO_FRAMES_TIMEOUT_MS)
    }

    /** Called once [onFirstFrame]'s dynamic FPS nudge has been applied to the session. */
    fun markNudgeApplied() {
        readyToMeasure.set(true)
    }

    fun cancel() {
        finished = true
        main.removeCallbacks(noFrames)
        cameraState?.removeObserver(stateObserver)
        cameraState = null
    }

    private fun finish(measured: Double, error: String?) {
        if (finished) return
        cancel()
        onResult(measured, error)
    }

    override fun onCaptureCompleted(
        session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult
    ) {
        if (measured) return
        lastFrameUptimeMs.set(SystemClock.uptimeMillis())
        if (onFirstFrame != null && !firstFrameNotified) {
            firstFrameNotified = true
            main.post {
                if (!finished) onFirstFrame.invoke()
            }
        }
        if (!readyToMeasure.get()) return
        val now = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
        if (lastNs == 0L || now - lastNs > PAUSE_NS) {
            firstNs = now
            windowStartNs = 0L
            frames = 0
        }
        lastNs = now
        if (now - firstNs < WARM_UP_NS) return
        if (windowStartNs == 0L) {
            windowStartNs = now
            return
        }
        frames++
        val elapsed = now - windowStartNs
        if (elapsed < WINDOW_NS) return
        measured = true
        val rate = frames * 1e9 / elapsed
        main.post { finish(rate, null) }
    }
}
