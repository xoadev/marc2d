package dev.xoa.marc2d

import android.view.Surface
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking

class HuntTest {
	@Test
	fun `a person counts only above the threshold and among the detections that count`() {
		val person = HuntDecision.PERSON_CLASS.toFloat()
		assertTrue(HuntDecision.personSeen(floatArrayOf(2f, person), floatArrayOf(0.9f, HuntDecision.PERSON_MIN_SCORE), 2))
		assertFalse(HuntDecision.personSeen(floatArrayOf(person), floatArrayOf(HuntDecision.PERSON_MIN_SCORE - 0.01f), 1))
		assertFalse(HuntDecision.personSeen(floatArrayOf(2f, person), floatArrayOf(0.9f, 0.9f), 1))
		assertFalse(HuntDecision.personSeen(floatArrayOf(person), floatArrayOf(0.9f), 0))
	}

	@Test
	fun `a face counts only when the camera is confident`() {
		assertTrue(HuntDecision.faceSeen(listOf(10, HuntDecision.FACE_MIN_SCORE)))
		assertFalse(HuntDecision.faceSeen(listOf(HuntDecision.FACE_MIN_SCORE - 1)))
		assertFalse(HuntDecision.faceSeen(emptyList()))
	}

	@Test
	fun `the first picture ends the hunt`() =
		runBlocking {
			val photo = byteArrayOf(1, 2, 3)
			val result = hunt(1.seconds, {}) { photo }
			assertContentEquals(photo, assertIs<HuntResult.Found>(result).photo)
		}

	@Test
	fun `nothing seen in time ends without a picture`() =
		runBlocking {
			assertEquals(HuntResult.Timeout, hunt(50.milliseconds, {}) { awaitCancellation() })
		}

	@Test
	fun `a camera that cannot look ends as failed and says why`() =
		runBlocking {
			val problems = mutableListOf<Exception>()
			assertEquals(HuntResult.Failed, hunt(1.seconds, problems::add) { throw IOException("Camera lost") })
			assertEquals("Camera lost", problems.single().message)
		}

	@Test
	fun `a front camera's frame turns with the panel`() {
		assertEquals(270, uprightTurn(270, Surface.ROTATION_0))
		assertEquals(0, uprightTurn(270, Surface.ROTATION_90))
		assertEquals(180, uprightTurn(270, Surface.ROTATION_270))
	}

	@Test
	fun `targets go by the names HA uses`() {
		assertEquals(HuntTarget.Person, HuntTarget.fromLabel("person"))
		assertEquals(HuntTarget.Face, HuntTarget.fromLabel("face"))
		assertEquals(null, HuntTarget.fromLabel("cat"))
	}
}
