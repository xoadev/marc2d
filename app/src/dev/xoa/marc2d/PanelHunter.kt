package dev.xoa.marc2d

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.util.Size
import android.view.Display
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.Executor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Looks with the front camera until it sees what it hunts, and gives that frame as a JPEG. One hunt at a time. */
class PanelHunter(
	private val context: Context,
) {
	private val power = context.getSystemService(PowerManager::class.java)
	private val displays = context.getSystemService(DisplayManager::class.java)
	private val detector by lazy { PersonDetector(context) }

	// Deprecated for apps in front, which can use a window flag: this has to wake the screen from a service, with nobody there.
	@Suppress("DEPRECATION")
	private val screenOn =
		power
			.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "marc2d:hunt")
			.apply { setReferenceCounted(false) }

	/** Until it finds; cancelling it lets the camera go. */
	suspend fun search(target: HuntTarget): ByteArray {
		if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
			throw IOException("No camera permission: grant it to marc2d")
		}
		// A dark screen would hide that the camera is on.
		screenOn.acquire()
		val session = Session(target, currentRotation())
		try {
			return session.run()
		} finally {
			withContext(NonCancellable) { session.close() }
			if (screenOn.isHeld) screenOn.release()
		}
	}

	private fun currentRotation(): Int = displays.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0

	private inner class Session(
		private val target: HuntTarget,
		private val rotation: Int,
	) {
		private val thread = HandlerThread("marc2d-hunt").apply { start() }
		private val handler = Handler(thread.looper)
		private val executor = Executor { handler.post(it) }
		private val found = CompletableDeferred<ByteArray>()
		private var camera: CameraDevice? = null
		private var capture: CameraCaptureSession? = null
		private var reader: ImageReader? = null
		private var turn = 0

		@Volatile private var faceSeen = false
		private var lastLookMs = 0L

		suspend fun run(): ByteArray {
			val manager = context.getSystemService(CameraManager::class.java)
			val id = frontCameraId(manager)
			val characteristics = manager.getCameraCharacteristics(id)
			turn = uprightTurn(characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0, rotation)
			val faceMode = if (target == HuntTarget.Face) faceDetectMode(characteristics) else null
			val size = frameSize(characteristics)
			val frames = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, MAX_IMAGES)
			reader = frames
			frames.setOnImageAvailableListener({ look(it) }, handler)

			val device = openCamera(manager, id, executor) { found.completeExceptionally(it) }
			camera = device
			val session = createSession(device, listOf(OutputConfiguration(frames.surface)), executor)
			capture = session
			val request =
				device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).run {
					addTarget(frames.surface)
					faceMode?.let { set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, it) }
					build()
				}
			session.setRepeatingRequest(request, FaceWatch(), handler)
			return found.await()
		}

		/** The faces come with each frame's result, ahead of the frame itself. */
		private inner class FaceWatch : CameraCaptureSession.CaptureCallback() {
			override fun onCaptureCompleted(
				session: CameraCaptureSession,
				request: CaptureRequest,
				result: TotalCaptureResult,
			) {
				val faces = result.get(CaptureResult.STATISTICS_FACES) ?: return
				if (HuntDecision.faceSeen(faces.map { it.score })) faceSeen = true
			}
		}

		private fun look(frames: ImageReader) {
			val image = frames.acquireLatestImage() ?: return
			try {
				if (found.isCompleted) return
				when (target) {
					// The camera already found it: only this frame is turned into a picture.
					HuntTarget.Face -> {
						if (faceSeen) found.complete(photo(jpeg(image)))
					}

					HuntTarget.Person -> {
						val now = SystemClock.elapsedRealtime()
						if (now - lastLookMs < PERSON_LOOK_MS) return
						lastLookMs = now
						val jpeg = jpeg(image)
						if (detector.sees(upright(jpeg, DETECTION_SAMPLE))) found.complete(photo(jpeg))
					}
				}
			} catch (e: RuntimeException) {
				found.completeExceptionally(e)
			} finally {
				image.close()
			}
		}

		/** Upright, as whoever stands in front would see the panel. */
		private fun photo(jpeg: ByteArray): ByteArray {
			val picture = upright(jpeg, 1)
			return ByteArrayOutputStream().use {
				picture.compress(Bitmap.CompressFormat.JPEG, PHOTO_QUALITY, it)
				picture.recycle()
				it.toByteArray()
			}
		}

		private fun upright(
			jpeg: ByteArray,
			sample: Int,
		): Bitmap {
			val frame =
				BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = sample })
					?: throw IOException("A camera frame that cannot be decoded")
			if (turn == 0) return frame
			val turned = Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height, Matrix().apply { postRotate(turn.toFloat()) }, true)
			frame.recycle()
			return turned
		}

		fun close() {
			handler.post {
				// The errors from here on only say that something was already closing.
				runCatching { capture?.close() }
				runCatching { camera?.close() }
				runCatching { reader?.close() }
				thread.quitSafely()
			}
		}
	}

	private companion object {
		/** Enough for a face or a body across a room, and cheap to turn into JPEG a few times a second. */
		const val MAX_SIDE = 1280
		const val MAX_IMAGES = 2
		const val PERSON_LOOK_MS = 300L
		const val DETECTION_SAMPLE = 2
		const val PHOTO_QUALITY = 90
		const val FRAME_QUALITY = 95

		fun faceDetectMode(characteristics: CameraCharacteristics): Int {
			val modes = characteristics.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)?.toList().orEmpty()
			return when {
				CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE in modes -> CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE
				CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL in modes -> CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL
				else -> throw IOException("This camera cannot detect faces: hunt a person instead")
			}
		}

		fun frameSize(characteristics: CameraCharacteristics): Size {
			val sizes =
				characteristics
					.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
					?.getOutputSizes(ImageFormat.YUV_420_888)
					.orEmpty()
			return sizes.filter { maxOf(it.width, it.height) <= MAX_SIDE }.maxByOrNull { it.width * it.height }
				?: sizes.minByOrNull { it.width * it.height }
				?: throw IOException("The camera gives no frames to look at")
		}

		/** YUV_420_888 to NV21, which YuvImage turns into JPEG: whatever the planes' strides. */
		fun jpeg(image: Image): ByteArray {
			val width = image.width
			val height = image.height
			val nv21 = ByteArray(width * height * 3 / 2)
			val (y, u, v) = image.planes
			var at = 0
			for (row in 0 until height) {
				for (column in 0 until width) nv21[at++] = y.buffer.get(row * y.rowStride + column * y.pixelStride)
			}
			for (row in 0 until height / 2) {
				for (column in 0 until width / 2) {
					nv21[at++] = v.buffer.get(row * v.rowStride + column * v.pixelStride)
					nv21[at++] = u.buffer.get(row * u.rowStride + column * u.pixelStride)
				}
			}
			return ByteArrayOutputStream().use {
				YuvImage(nv21, ImageFormat.NV21, width, height, null).compressToJpeg(Rect(0, 0, width, height), FRAME_QUALITY, it)
				it.toByteArray()
			}
		}
	}
}

/**
 * Degrees to turn a front camera's frame clockwise so that it is upright with the panel turned by [rotation]: the sensor's
 * mounting plus the panel's turn, as Camera2's JPEG orientation counts it for a front camera.
 */
internal fun uprightTurn(
	sensorOrientation: Int,
	rotation: Int,
): Int {
	val panel =
		when (rotation) {
			Surface.ROTATION_90 -> 90
			Surface.ROTATION_180 -> 180
			Surface.ROTATION_270 -> 270
			else -> 0
		}
	return (sensorOrientation + panel) % FULL_TURN
}

private const val FULL_TURN = 360
