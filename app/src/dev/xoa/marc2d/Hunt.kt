package dev.xoa.marc2d

import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** What a hunt looks for, by the name HA uses. */
enum class HuntTarget(
	val label: String,
) {
	Face("face"),
	Person("person"),
	;

	companion object {
		fun fromLabel(label: String?): HuntTarget? = entries.firstOrNull { it.label == label }
	}
}

/** How a hunt ended, by the name HA uses: one picture, or none. */
sealed class HuntResult(
	val label: String,
) {
	class Found(
		val photo: ByteArray,
	) : HuntResult("found")

	data object Timeout : HuntResult("timeout")

	/** The camera or the detection could not run: the log says why. */
	data object Failed : HuntResult("failed")
}

object HuntDecision {
	/** COCO's first class, as EfficientDet-Lite0's label map has it. */
	const val PERSON_CLASS = 0

	/** Below it, EfficientDet-Lite0 takes coats on a hanger and shadows for people. */
	const val PERSON_MIN_SCORE = 0.5f

	/** Camera2's face scores go from 1 to 100, and above 50 is a confident one. */
	const val FACE_MIN_SCORE = 50

	/** The model's outputs: its classes as floats, its scores, and how many of them count. */
	fun personSeen(
		classes: FloatArray,
		scores: FloatArray,
		count: Int,
	): Boolean = (0 until min(count, min(classes.size, scores.size))).any { classes[it].roundToInt() == PERSON_CLASS && scores[it] >= PERSON_MIN_SCORE }

	fun faceSeen(scores: List<Int>): Boolean = scores.any { it >= FACE_MIN_SCORE }
}

/** [search] gives the picture of the first one it sees: the hunt ends with it, or when [limit] runs out. */
suspend fun hunt(
	limit: Duration,
	onProblem: (Exception) -> Unit,
	search: suspend () -> ByteArray,
): HuntResult =
	try {
		withTimeoutOrNull(limit) { HuntResult.Found(search()) } ?: HuntResult.Timeout
	} catch (e: CancellationException) {
		throw e
	} catch (e: Exception) {
		onProblem(e)
		HuntResult.Failed
	}
