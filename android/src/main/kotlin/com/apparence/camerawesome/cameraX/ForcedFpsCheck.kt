package com.apparence.camerawesome.cameraX

import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Handler
import android.os.Looper
import androidx.camera.core.Camera
import androidx.camera.core.CameraState
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer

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
    private val onResult: (measured: Double, error: String?) -> Unit,
) : CameraCaptureSession.CaptureCallback() {
    companion object {
        /** Exposure and the session itself settle first. */
        private const val WARM_UP_NS = 700_000_000L
        private const val WINDOW_NS = 1_300_000_000L

        /** A longer gap is a pause (app in background), not stutter: start over. */
        private const val PAUSE_NS = 1_000_000_000L
        private const val NO_FRAMES_TIMEOUT_MS = 5000L
    }

    private val main = Handler(Looper.getMainLooper())

    // Capture thread only.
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
    private val noFrames = Runnable {
        // Only when the camera is open: a paused app has no frames either.
        if (cameraState?.value?.type == CameraState.Type.OPEN) finish(0.0, "no frames")
    }

    fun start(camera: Camera) {
        if (finished) return
        cameraState = camera.cameraInfo.cameraState.also { it.observeForever(stateObserver) }
        main.postDelayed(noFrames, NO_FRAMES_TIMEOUT_MS)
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
