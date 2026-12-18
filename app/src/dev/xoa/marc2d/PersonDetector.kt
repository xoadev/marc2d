package dev.xoa.marc2d

import android.content.Context
import android.graphics.Bitmap
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * EfficientDet-Lite0, COCO, with its metadata: TensorFlow's task library build,
 * lite-model_efficientdet_lite0_detection_metadata_1.tflite, from
 * https://storage.googleapis.com/download.tensorflow.org/models/tflite/task_library/object_detection/android/
 * (SHA-256 2e04c53bfeac0ac2a30c057c7e2a777594ce39baaac35a92f74fb1e8c4fc4e0b), shipped in the assets. Not thread-safe: one hunt
 * uses it at a time.
 */
class PersonDetector(
	context: Context,
) {
	private val interpreter = Interpreter(model(context))
	private val input = ByteBuffer.allocateDirect(SIDE * SIDE * CHANNELS).order(ByteOrder.nativeOrder())
	private val pixels = IntArray(SIDE * SIDE)
	private val boxes = Array(1) { Array(DETECTIONS) { FloatArray(BOX) } }
	private val classes = Array(1) { FloatArray(DETECTIONS) }
	private val scores = Array(1) { FloatArray(DETECTIONS) }
	private val count = FloatArray(1)

	/** [frame] upright, any size: it is stretched to the model's square, as its task library does. */
	fun sees(frame: Bitmap): Boolean {
		val square = Bitmap.createScaledBitmap(frame, SIDE, SIDE, true)
		square.getPixels(pixels, 0, SIDE, 0, 0, SIDE, SIDE)
		if (square !== frame) square.recycle()
		input.rewind()
		for (pixel in pixels) {
			input.put((pixel shr RED_SHIFT and BYTE).toByte())
			input.put((pixel shr GREEN_SHIFT and BYTE).toByte())
			input.put((pixel and BYTE).toByte())
		}
		input.rewind()
		// The order of the model's outputs, as its metadata gives them.
		interpreter.runForMultipleInputsOutputs(arrayOf(input), mapOf(0 to boxes, 1 to classes, 2 to scores, 3 to count))
		return HuntDecision.personSeen(classes[0], scores[0], count[0].toInt())
	}

	fun close() = interpreter.close()

	private companion object {
		const val MODEL = "efficientdet_lite0.tflite"
		const val SIDE = 320
		const val CHANNELS = 3
		const val DETECTIONS = 25
		const val BOX = 4
		const val RED_SHIFT = 16
		const val GREEN_SHIFT = 8
		const val BYTE = 0xff

		/** Read whole, not mapped: a compressed asset cannot be mapped. */
		fun model(context: Context): ByteBuffer {
			val bytes = context.assets.open(MODEL).use { it.readBytes() }
			return ByteBuffer
				.allocateDirect(bytes.size)
				.order(ByteOrder.nativeOrder())
				.put(bytes)
				.apply { rewind() }
		}
	}
}
