package dev.xoa.marc2d

import android.annotation.SuppressLint
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import java.io.IOException
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine

/** The one facing whoever stands in front of the panel; any camera if it has none. */
internal fun frontCameraId(manager: CameraManager): String =
	manager.cameraIdList.firstOrNull {
		manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
	} ?: manager.cameraIdList.firstOrNull() ?: throw IOException("No camera")

/** [onLost] is told when the camera goes after it opened: another use with more priority took it, such as a QR scan. */
@SuppressLint("MissingPermission") // Checked by whoever opens it.
internal suspend fun openCamera(
	manager: CameraManager,
	id: String,
	executor: Executor,
	onLost: (IOException) -> Unit,
): CameraDevice =
	suspendCancellableCoroutine { continuation ->
		manager.openCamera(
			id,
			executor,
			object : CameraDevice.StateCallback() {
				override fun onOpened(device: CameraDevice) {
					if (continuation.isActive) continuation.resume(device) else device.close()
				}

				override fun onDisconnected(device: CameraDevice) {
					device.close()
					lost(continuation)
				}

				override fun onError(
					device: CameraDevice,
					error: Int,
				) {
					device.close()
					lost(continuation)
				}

				private fun lost(continuation: CancellableContinuation<CameraDevice>) {
					val problem = IOException("Camera lost")
					if (continuation.isActive) continuation.resumeWithException(problem) else onLost(problem)
				}
			},
		)
	}

internal suspend fun createSession(
	device: CameraDevice,
	outputs: List<OutputConfiguration>,
	executor: Executor,
): CameraCaptureSession =
	suspendCancellableCoroutine { continuation ->
		device.createCaptureSession(
			SessionConfiguration(
				SessionConfiguration.SESSION_REGULAR,
				outputs,
				executor,
				object : CameraCaptureSession.StateCallback() {
					override fun onConfigured(session: CameraCaptureSession) {
						continuation.resume(session)
					}

					override fun onConfigureFailed(session: CameraCaptureSession) {
						continuation.resumeWithException(IOException("Camera session failed"))
					}
				},
			),
		)
	}
