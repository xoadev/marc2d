package dev.xoa.marc2d

import java.io.File
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Against real sockets, and against the real ffmpeg when the machine has it: it is what Home Assistant and Frigate use. */
class RtspServerTest {
	private class FakeSource(
		private val frames: List<H264Frame> = listOf(KEY_FRAME),
		private val failing: Boolean = false,
	) : H264Source {
		@Volatile var starts = 0

		@Volatile var stops = 0

		@Volatile var keyFrameRequests = 0

		@Volatile private var feeding: kotlinx.coroutines.Job? = null

		@Volatile var fail: () -> Unit = {}

		override suspend fun start(
			onFrame: (H264Frame) -> Unit,
			onFailure: () -> Unit,
		): H264Parameters {
			check(!failing) { "camera in use" }
			starts++
			fail = onFailure
			feeding =
				CoroutineScope(Dispatchers.IO).launch {
					var index = 0
					var time = 0L
					while (isActive) {
						val frame = frames[index % frames.size]
						onFrame(H264Frame(frame.data, time, frame.keyFrame))
						index++
						time += 40_000
						delay(10.milliseconds)
					}
				}
			return PARAMETERS
		}

		override fun requestKeyFrame() {
			keyFrameRequests++
		}

		override fun stop() {
			stops++
			feeding?.cancel()
		}
	}

	private fun withServer(
		source: H264Source,
		onCamera: (Boolean) -> Unit = {},
		audio: AacSource? = null,
		onSound: (Boolean) -> Unit = {},
		handshakeTimeout: kotlin.time.Duration = 5.seconds,
		talk: TalkLine? = null,
		body: suspend (Int) -> Unit,
	) = runBlocking {
		val port = CompletableDeferred<Int>()
		val server =
			RtspServer(
				PASSWORD,
				source,
				stopDelay = 100.milliseconds,
				onCamera = onCamera,
				audio = audio,
				onSound = onSound,
				handshakeTimeout = handshakeTimeout,
				talk = talk,
			)
		val job = launch(Dispatchers.IO) { server.run(0, port::complete) }
		try {
			withTimeout(30.seconds) { body(port.await()) }
		} finally {
			job.cancelAndJoin()
		}
	}

	private class RtspClient(
		port: Int,
	) : AutoCloseable {
		// withTimeout cannot stop a blocked read: without this, a bug here would hang the tests instead of failing them.
		private val socket = Socket("127.0.0.1", port).apply { soTimeout = 10_000 }
		private val input = socket.getInputStream().buffered()
		private var cseq = 0

		fun request(
			method: String,
			uri: String = URI,
			headers: List<String> = emptyList(),
			password: String? = PASSWORD,
			nonce: String? = null,
		): Response {
			val auth =
				if (nonce != null && password != null) {
					val response = digestResponse("marc2d", "marc2d", password, nonce, method, uri)
					listOf("""Authorization: Digest username="marc2d", realm="marc2d", nonce="$nonce", uri="$uri", response="$response"""")
				} else {
					emptyList()
				}
			val text = (listOf("$method $uri RTSP/1.0", "CSeq: ${++cseq}") + headers + auth + "" + "").joinToString("\r\n")
			socket.getOutputStream().write(text.toByteArray())
			return read()
		}

		fun read(): Response {
			val lines = mutableListOf<String>()
			val line = StringBuilder()
			while (true) {
				val byte = input.read()
				check(byte >= 0) { "connection closed" }
				if (byte == '\n'.code) {
					if (line.isEmpty()) break
					lines += line.toString()
					line.clear()
				} else if (byte != '\r'.code) {
					line.append(byte.toChar())
				}
			}
			val headers = lines.drop(1).associate { it.substringBefore(":").lowercase() to it.substringAfter(":").trim() }
			val body = ByteArray(headers["content-length"]?.toInt() ?: 0)
			input.readNBytes(body, 0, body.size)
			return Response(lines[0].split(" ")[1].toInt(), headers, String(body))
		}

		fun nonceFromRejection(): String {
			val response = request("DESCRIBE")
			assertEquals(401, response.status)
			return Regex("nonce=\"([^\"]+)\"").find(response.headers.getValue("www-authenticate"))!!.groupValues[1]
		}

		fun readInterleaved(): Pair<Int, ByteArray> {
			check(input.read() == '$'.code)
			return checkNotNull(readInterleaved(input)) { "connection closed" }
		}

		override fun close() {
			socket.close()
		}
	}

	private class FakeAudio(
		private val frames: List<ByteArray> = listOf(byteArrayOf(1, 2, 3)),
		private val failing: Boolean = false,
		private val config: AacConfig = AacConfig(16_000, 1, byteArrayOf(0x14, 0x08)),
	) : AacSource {
		@Volatile var stops = 0

		@Volatile var fail: () -> Unit = {}

		@Volatile private var feeding: kotlinx.coroutines.Job? = null

		override suspend fun start(
			onFrame: (AacFrame) -> Unit,
			onFailure: () -> Unit,
		): AacConfig {
			check(!failing) { "microphone in use" }
			fail = onFailure
			feeding =
				CoroutineScope(Dispatchers.IO).launch {
					var index = 0
					var time = 0L
					while (isActive) {
						onFrame(AacFrame(frames[index % frames.size], time))
						index++
						time += 64_000
						delay(10.milliseconds)
					}
				}
			return config
		}

		override fun stop() {
			stops++
			feeding?.cancel()
		}
	}

	/** The called panel: what it hears, and a way to speak and to hang up as the panel would. */
	private class FakeTalk(
		private val takesCalls: Boolean = true,
	) : TalkLine {
		val heard = java.util.concurrent.CopyOnWriteArrayList<Short>()

		@Volatile var opens = 0

		@Volatile var closes = 0

		@Volatile var send: ((ShortArray) -> Unit)? = null

		@Volatile var hangUp: (() -> Unit)? = null

		override fun open(
			send: (ShortArray) -> Unit,
			hangUp: () -> Unit,
		): Boolean {
			if (!takesCalls) return false
			opens++
			this.send = send
			this.hangUp = hangUp
			return true
		}

		override fun play(samples: ShortArray) {
			heard += samples.toList()
		}

		override fun close() {
			closes++
		}
	}

	private class Response(
		val status: Int,
		val headers: Map<String, String>,
		val body: String,
	)

	@Test
	fun `an interleaved packet is a dollar, its channel, its length and the packet`() {
		val packet = ByteArray(300) { it.toByte() }
		assertContentEquals(byteArrayOf('$'.code.toByte(), 2, 1, 44) + packet, interleaved(2, packet))
	}

	@Test
	fun `nothing turns the camera on before authenticating`() {
		val source = FakeSource()
		withServer(source) { port ->
			RtspClient(port).use { client ->
				assertEquals(200, client.request("OPTIONS").status)
				val nonce = client.nonceFromRejection()
				assertEquals(401, client.request("DESCRIBE", password = "wrong", nonce = nonce).status)
				assertEquals(401, client.request("SETUP", headers = listOf(TCP)).status)
				assertEquals(401, client.request("PLAY").status)
			}
			delay(200.milliseconds)
			assertEquals(0, source.starts)
		}
	}

	@Test
	fun `three wrong passwords end the connection`() {
		withServer(FakeSource()) { port ->
			RtspClient(port).use { client ->
				val nonce = client.nonceFromRejection()
				assertEquals(401, client.request("DESCRIBE", password = "wrong1", nonce = nonce).status)
				assertEquals(401, client.request("DESCRIBE", password = "wrong2", nonce = nonce).status)
				assertEquals(401, client.request("DESCRIBE", password = "wrong3", nonce = nonce).status)
				val closed =
					withContext(Dispatchers.IO) {
						try {
							client.request("OPTIONS")
							false
						} catch (_: Exception) {
							true
						}
					}
				assertTrue(closed)
			}
		}
	}

	@Test
	fun `a connection without the password does not keep its place`() {
		withServer(FakeSource(), handshakeTimeout = 300.milliseconds) { port ->
			Socket("127.0.0.1", port).use { socket ->
				withContext(Dispatchers.IO) {
					socket.soTimeout = 5000
					assertEquals(-1, socket.getInputStream().read())
				}
			}
		}
	}

	@Test
	fun `a client that keeps asking without the password does not keep its place either`() {
		withServer(FakeSource(), handshakeTimeout = 300.milliseconds) { port ->
			RtspClient(port).use { client ->
				// OPTIONS needs no password, and each one used to restart the wait.
				val closed =
					withContext(Dispatchers.IO) {
						repeat(20) {
							try {
								client.request("OPTIONS")
							} catch (_: Exception) {
								return@withContext true
							}
							Thread.sleep(200)
						}
						false
					}
				assertTrue(closed, "still connected after 4 s without the password")
			}
		}
	}

	@Test
	fun `once it has the password, a slow client keeps its connection`() {
		withServer(FakeSource(), handshakeTimeout = 300.milliseconds) { port ->
			RtspClient(port).use { client ->
				assertEquals(200, client.request("DESCRIBE", nonce = client.nonceFromRejection()).status)
				delay(600.milliseconds)
				assertEquals(200, client.request("OPTIONS").status)
			}
		}
	}

	@Test
	fun `the camera starts when asked and stops after the last client`() {
		val source = FakeSource()
		withServer(source) { port ->
			RtspClient(port).use { client ->
				val nonce = client.nonceFromRejection()
				val described = client.request("DESCRIBE", nonce = nonce)
				assertEquals(200, described.status)
				assertTrue("sprop-parameter-sets=Z0IAHg==,aM4=" in described.body, described.body)
				assertTrue("profile-level-id=42001e" in described.body, described.body)
				assertEquals(1, source.starts)

				val setup = client.request("SETUP", "$URI/track0", listOf(TCP), nonce = nonce)
				assertEquals(200, setup.status)
				assertTrue("interleaved=0-1" in setup.headers.getValue("transport"))
				assertEquals(200, client.request("PLAY", nonce = nonce).status)
				// The server asks for it right after answering PLAY, so the reply can arrive first.
				waitFor { source.keyFrameRequests > 0 }

				val packet = client.readInterleaved().second
				assertEquals(0x80, packet[0].toInt() and 0xFF)
				assertEquals(96, packet[1].toInt() and 0x7F)
			}
			waitFor { source.stops == 1 }
			assertEquals(1, source.starts)
		}
	}

	@Test
	fun `it says when the camera is on, for as long as it really is`() {
		val changes = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
		val source = FakeSource()
		withServer(source, onCamera = { changes += it }) { port ->
			RtspClient(port).use { client ->
				assertEquals(emptyList(), changes.toList())
				assertEquals(200, client.request("DESCRIBE", nonce = client.nonceFromRejection()).status)
				assertEquals(listOf(true), changes.toList())
			}
			waitFor { source.stops == 1 }
			waitFor { changes.size == 2 }
			assertEquals(listOf(true, false), changes.toList())
		}
	}

	@Test
	fun `a camera that is lost stops saying it is on`() {
		val changes = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
		val source = FakeSource()
		withServer(source, onCamera = { changes += it }) { port ->
			RtspClient(port).use { client ->
				client.request("DESCRIBE", nonce = client.nonceFromRejection())
				source.fail()
				waitFor { changes.size == 2 }
			}
			assertEquals(listOf(true, false), changes.toList())
		}
	}

	@Test
	fun `without sound, the stream only describes the video`() {
		withServer(FakeSource()) { port ->
			RtspClient(port).use { client ->
				val nonce = client.nonceFromRejection()
				assertFalse("m=audio" in client.request("DESCRIBE", nonce = nonce).body)
				assertEquals(404, client.request("SETUP", "$URI/track1", listOf(SOUND), nonce = nonce).status)
			}
		}
	}

	@Test
	fun `sound goes on its own channel, with the video`() {
		val microphone = FakeAudio()
		val sound = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
		val source = FakeSource()
		withServer(source, audio = microphone, onSound = { sound += it }) { port ->
			RtspClient(port).use { client ->
				val nonce = client.nonceFromRejection()
				val described = client.request("DESCRIBE", nonce = nonce).body
				assertTrue("a=rtpmap:97 mpeg4-generic/16000/1" in described, described)
				assertTrue("config=1408" in described, described)
				assertEquals(listOf(true), sound.toList())
				assertEquals(200, client.request("SETUP", "$URI/track0", listOf(TCP), nonce = nonce).status)
				val setup = client.request("SETUP", "$URI/track1", listOf(SOUND), nonce = nonce)
				assertTrue("interleaved=2-3" in setup.headers.getValue("transport"))
				assertEquals(200, client.request("PLAY", nonce = nonce).status)
				val channels = mutableSetOf<Int>()
				repeat(40) { channels += client.readInterleaved().first }
				// The RTCP of each track follows it, on the next channel, but only every few seconds.
				assertTrue(channels.containsAll(setOf(0, 2)), channels.toString())
				assertTrue(channels.all { it in 0..3 }, channels.toString())
			}
			waitFor { source.stops == 1 }
			waitFor { sound.size == 2 }
			assertEquals(1, microphone.stops)
		}
	}

	@Test
	fun `a client that does not ask for the sound does not get it`() {
		withServer(FakeSource(), audio = FakeAudio()) { port ->
			RtspClient(port).use { client ->
				val nonce = client.nonceFromRejection()
				client.request("DESCRIBE", nonce = nonce)
				client.request("SETUP", "$URI/track0", listOf(TCP), nonce = nonce)
				client.request("PLAY", nonce = nonce)
				repeat(10) { assertTrue(client.readInterleaved().first in 0..1) }
			}
		}
	}

	@Test
	fun `a microphone that cannot start leaves the video`() {
		val sound = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
		withServer(FakeSource(), audio = FakeAudio(failing = true), onSound = { sound += it }) { port ->
			RtspClient(port).use { client ->
				val described = client.request("DESCRIBE", nonce = client.nonceFromRejection())
				assertEquals(200, described.status)
				assertFalse("m=audio" in described.body)
			}
			assertEquals(emptyList(), sound.toList())
		}
	}

	@Test
	fun `losing the microphone does not stop the video`() {
		val microphone = FakeAudio()
		val sound = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
		val source = FakeSource()
		withServer(source, audio = microphone, onSound = { sound += it }) { port ->
			RtspClient(port).use { client ->
				val nonce = client.nonceFromRejection()
				client.request("DESCRIBE", nonce = nonce)
				client.request("SETUP", "$URI/track0", listOf(TCP), nonce = nonce)
				client.request("PLAY", nonce = nonce)
				microphone.fail()
				waitFor { sound.size == 2 }
				assertEquals(0, source.stops)
				client.readInterleaved()
			}
		}
	}

	@Test
	fun `a client that comes back in time does not restart the camera`() {
		val source = FakeSource()
		withServer(source) { port ->
			repeat(2) {
				RtspClient(port).use { client ->
					assertEquals(200, client.request("DESCRIBE", nonce = client.nonceFromRejection()).status)
				}
			}
			assertEquals(1, source.starts)
			waitFor { source.stops == 1 }
		}
	}

	@Test
	fun `clients share the camera, which waits for all of them`() {
		val source = FakeSource()
		withServer(source) { port ->
			val first = RtspClient(port)
			RtspClient(port).use { second ->
				assertEquals(200, first.request("DESCRIBE", nonce = first.nonceFromRejection()).status)
				assertEquals(200, second.request("DESCRIBE", nonce = second.nonceFromRejection()).status)
			}
			delay(300.milliseconds)
			assertEquals(1, source.starts)
			assertEquals(0, source.stops)
			first.close()
			waitFor { source.stops == 1 }
		}
	}

	@Test
	fun `a client only gets frames from a key frame on`() {
		val source = FakeSource(listOf(OTHER_FRAME, OTHER_FRAME, KEY_FRAME))
		withServer(source) { port ->
			RtspClient(port).use { client ->
				val nonce = client.nonceFromRejection()
				client.request("DESCRIBE", nonce = nonce)
				client.request("SETUP", "$URI/track0", listOf(TCP), nonce = nonce)
				client.request("PLAY", nonce = nonce)
				assertEquals(KEY_NAL_TYPE, client.readInterleaved().second[12].toInt() and 0x1F)
			}
		}
	}

	@Test
	fun `a camera that cannot start is an answer, not a dead connection`() {
		withServer(FakeSource(failing = true)) { port ->
			RtspClient(port).use { client ->
				assertEquals(503, client.request("DESCRIBE", nonce = client.nonceFromRejection()).status)
				assertEquals(200, client.request("OPTIONS").status)
			}
		}
	}

	@Test
	fun `losing the camera ends the clients, so they retry`() {
		val source = FakeSource()
		withServer(source) { port ->
			RtspClient(port).use { client ->
				val nonce = client.nonceFromRejection()
				client.request("DESCRIBE", nonce = nonce)
				client.request("SETUP", "$URI/track0", listOf(TCP), nonce = nonce)
				client.request("PLAY", nonce = nonce)
				client.readInterleaved()
				source.fail()
				withContext(Dispatchers.IO) {
					while (true) {
						try {
							client.readInterleaved()
						} catch (_: Exception) {
							break
						}
					}
				}
			}
			assertEquals(1, source.stops)
		}
	}

	@Test
	fun `udp is refused so that clients fall back to tcp`() {
		withServer(FakeSource()) { port ->
			RtspClient(port).use { client ->
				val nonce = client.nonceFromRejection()
				client.request("DESCRIBE", nonce = nonce)
				val udp = client.request("SETUP", "$URI/track0", listOf("Transport: RTP/AVP;unicast;client_port=5000-5001"), nonce = nonce)
				assertEquals(461, udp.status)
			}
		}
	}

	@Test
	fun `other paths do not exist`() {
		val source = FakeSource()
		withServer(source) { port ->
			RtspClient(port).use { client ->
				val uri = "rtsp://127.0.0.1/other"
				val nonce = client.nonceFromRejection()
				assertEquals(404, client.request("DESCRIBE", uri, nonce = nonce).status)
			}
			assertEquals(0, source.starts)
		}
	}

	@Test
	fun `an endless request is cut`() {
		withServer(FakeSource()) { port ->
			Socket("127.0.0.1", port).use { socket ->
				withContext(Dispatchers.IO) {
					socket.soTimeout = 5000
					val junk = ByteArray(1024) { 'a'.code.toByte() }
					val ended =
						try {
							repeat(64) { socket.getOutputStream().write(junk) }
							socket.getInputStream().read() < 0
						} catch (_: SocketException) {
							// A close with unread data arrives as a reset.
							true
						}
					assertTrue(ended)
				}
			}
		}
	}

	/** What really matters: the client that Home Assistant and Frigate are built on understands it, Digest included. */
	@Test
	fun `ffmpeg reads the stream`() {
		val tools = listOf("ffmpeg", "ffprobe").map { tool(it) }
		if (tools.any { it == null }) return
		val annexB = File.createTempFile("marc2d", ".h264")
		try {
			val encoded =
				ProcessBuilder(
					tools[0],
					"-y",
					"-loglevel",
					"error",
					"-f",
					"lavfi",
					"-i",
					"testsrc=size=320x240:rate=15:duration=2",
					"-c:v",
					"libx264",
					"-g",
					"5",
					"-pix_fmt",
					"yuv420p",
					"-f",
					"h264",
					annexB.path,
				).inheritIO().start()
			assertTrue(encoded.waitFor(60, TimeUnit.SECONDS))
			if (encoded.exitValue() != 0) return
			val units = nalUnits(annexB.readBytes())
			val sps = units.first { it[0].toInt() and 0x1F == 7 }
			val pps = units.first { it[0].toInt() and 0x1F == 8 }
			val frames =
				units.filter { it[0].toInt() and 0x1F in listOf(1, 5) }.map { unit ->
					val key = unit[0].toInt() and 0x1F == 5
					H264Frame(if (key) annexBOf(sps, pps, unit) else annexBOf(unit), 0, key)
				}
			withServer(FakeH264File(H264Parameters(sps, pps), frames)) { port ->
				val probe =
					withContext(Dispatchers.IO) {
						val process =
							ProcessBuilder(
								tools[1],
								"-v",
								"error",
								"-rtsp_transport",
								"tcp",
								"-show_entries",
								"stream=codec_name,width,height",
								"-of",
								"csv=p=0",
								"rtsp://marc2d:$PASSWORD@127.0.0.1:$port/camera",
							).redirectErrorStream(true).start()
						assertTrue(process.waitFor(20, TimeUnit.SECONDS))
						process.inputStream.bufferedReader().readText()
					}
				assertTrue("h264,320,240" in probe, probe)
			}
		} finally {
			annexB.delete()
		}
	}

	/** The same, with the sound: Home Assistant only keeps a track if ffmpeg recognises it. */
	@Test
	fun `ffmpeg reads the sound and the video`() {
		val tools = listOf("ffmpeg", "ffprobe").map { tool(it) }
		if (tools.any { it == null }) return
		val video = File.createTempFile("marc2d", ".h264")
		val sound = File.createTempFile("marc2d", ".aac")
		try {
			val common = listOf(tools[0], "-y", "-loglevel", "error", "-f", "lavfi", "-i")
			val encodedVideo =
				ProcessBuilder(
					common + listOf("testsrc=size=320x240:rate=15:duration=2", "-c:v", "libx264", "-g", "5", "-pix_fmt", "yuv420p", "-f", "h264", video.path),
				).inheritIO().start()
			val encodedSound =
				ProcessBuilder(
					common + listOf("sine=frequency=440:sample_rate=16000:duration=2", "-c:a", "aac", "-b:a", "32k", "-ac", "1", "-f", "adts", sound.path),
				).inheritIO().start()
			assertTrue(encodedVideo.waitFor(60, TimeUnit.SECONDS) && encodedSound.waitFor(60, TimeUnit.SECONDS))
			if (encodedVideo.exitValue() != 0 || encodedSound.exitValue() != 0) return
			val units = nalUnits(video.readBytes())
			val sps = units.first { it[0].toInt() and 0x1F == 7 }
			val pps = units.first { it[0].toInt() and 0x1F == 8 }
			val frames =
				units.filter { it[0].toInt() and 0x1F in listOf(1, 5) }.map { unit ->
					val key = unit[0].toInt() and 0x1F == 5
					H264Frame(if (key) annexBOf(sps, pps, unit) else annexBOf(unit), 0, key)
				}
			withServer(FakeH264File(H264Parameters(sps, pps), frames), audio = FakeAudio(adtsFrames(sound.readBytes()))) { port ->
				val probe =
					withContext(Dispatchers.IO) {
						val process =
							ProcessBuilder(
								tools[1],
								"-v",
								"error",
								"-rtsp_transport",
								"tcp",
								"-show_entries",
								"stream=codec_name,sample_rate",
								"-of",
								"csv=p=0",
								"rtsp://marc2d:$PASSWORD@127.0.0.1:$port/camera",
							).redirectErrorStream(true).start()
						assertTrue(process.waitFor(20, TimeUnit.SECONDS))
						process.inputStream.bufferedReader().readText()
					}
				assertTrue("h264" in probe, probe)
				assertTrue("aac,16000" in probe, probe)
			}
		} finally {
			video.delete()
			sound.delete()
		}
	}

	/** The raw frames, as the panel's encoder delivers them: ffmpeg writes them with ADTS headers. */
	private fun adtsFrames(data: ByteArray): List<ByteArray> {
		val frames = mutableListOf<ByteArray>()
		var at = 0
		while (at + 7 <= data.size) {
			val size =
				((data[at + 3].toInt() and 0x03) shl 11) or
					((data[at + 4].toInt() and 0xFF) shl 3) or
					((data[at + 5].toInt() and 0xFF) shr 5)
			frames += data.copyOfRange(at + 7, at + size)
			at += size
		}
		return frames
	}

	private class FakeH264File(
		private val parameters: H264Parameters,
		frames: List<H264Frame>,
	) : H264Source {
		private val inner = FakeSource(frames)

		override suspend fun start(
			onFrame: (H264Frame) -> Unit,
			onFailure: () -> Unit,
		): H264Parameters {
			inner.start(onFrame, onFailure)
			return parameters
		}

		override fun requestKeyFrame() = inner.requestKeyFrame()

		override fun stop() = inner.stop()
	}

	private fun panelUrl(port: Int) = "rtsp://marc2d:$PASSWORD@127.0.0.1:$port/camera"

	/** One frame of voice, 20 ms at the call's rate, different in each sample so that a shift or a swap shows. */
	private val voice = ShortArray(TALK_SAMPLE_RATE / VOICE_FRAMES_PER_SECOND) { (it * 37 - 4000).toShort() }

	@Test
	fun `only whoever asks for the backchannel is offered a call`() {
		withServer(FakeSource(), talk = FakeTalk()) { port ->
			RtspClient(port).use { client ->
				val nonce = client.nonceFromRejection()
				val watching = client.request("DESCRIBE", nonce = nonce).body
				assertFalse("a=sendonly" in watching, watching)
				val calling = client.request("DESCRIBE", headers = listOf("Require: ${RtspSession.BACKCHANNEL}"), nonce = nonce).body
				assertTrue("a=rtpmap:98 L16/16000" in calling, calling)
				assertTrue("a=rtpmap:99 L16/16000\r\na=sendonly" in calling, calling)
			}
		}
	}

	@Test
	fun `a panel that takes no calls offers none`() {
		withServer(FakeSource()) { port ->
			val session = withContext(Dispatchers.IO) { RtspSession.open(panelUrl(port)) }
			assertEquals(null, session.offer.voice)
			session.close()
		}
	}

	@Test
	fun `a call carries both voices until the caller hangs up`() {
		val talk = FakeTalk()
		withServer(FakeSource(), talk = talk) { port ->
			val session = withContext(Dispatchers.IO) { RtspSession.open(panelUrl(port)) }
			assertEquals("L16", session.offer.voice?.codec)
			assertEquals(1, talk.opens)
			val received = java.util.concurrent.CopyOnWriteArrayList<Short>()
			val sound = checkNotNull(session.offer.sound)
			val receiving =
				CoroutineScope(Dispatchers.IO).launch {
					session.receive { media, rtp, data ->
						if (media == RtspMedia.Sound) received += sound.decode(data, rtp.payloadOffset, rtp.payloadLength).toList()
					}
				}
			withContext(Dispatchers.IO) { session.sendVoice(voice) }
			waitFor { talk.heard.size == voice.size }
			assertContentEquals(voice.toList(), talk.heard)
			checkNotNull(talk.send)(voice)
			waitFor { received.size == voice.size }
			assertContentEquals(voice.toList(), received)

			withContext(Dispatchers.IO) { session.close() }
			receiving.join()
			waitFor { talk.closes == 1 }
		}
	}

	@Test
	fun `the called panel hanging up ends the caller's session`() {
		val talk = FakeTalk()
		withServer(FakeSource(), talk = talk) { port ->
			val session = withContext(Dispatchers.IO) { RtspSession.open(panelUrl(port)) }
			val receiving = CoroutineScope(Dispatchers.IO).launch { session.receive { _, _, _ -> } }
			checkNotNull(talk.hangUp)()
			receiving.join()
			waitFor { talk.closes == 1 }
		}
	}

	@Test
	fun `a panel already on a call refuses another`() {
		val talk = FakeTalk()
		withServer(FakeSource(), talk = talk) { port ->
			val first = withContext(Dispatchers.IO) { RtspSession.open(panelUrl(port)) }
			assertFailsWith<java.io.IOException> { withContext(Dispatchers.IO) { RtspSession.open(panelUrl(port)) } }
			assertEquals(1, talk.opens)
			first.close()
		}
	}

	@Test
	fun `a panel that cannot take a call refuses it`() {
		val talk = FakeTalk(takesCalls = false)
		withServer(FakeSource(), talk = talk) { port ->
			assertFailsWith<java.io.IOException> { withContext(Dispatchers.IO) { RtspSession.open(panelUrl(port)) } }
		}
	}

	@Test
	fun `watching another panel opens no call`() {
		val talk = FakeTalk()
		withServer(FakeSource(), talk = talk) { port ->
			val session = withContext(Dispatchers.IO) { RtspSession.open(panelUrl(port), backchannel = false) }
			assertEquals(null, session.offer.voice)
			assertEquals(0, talk.opens)
			session.close()
		}
	}

	private suspend fun waitFor(condition: () -> Boolean) {
		while (!condition()) delay(10.milliseconds)
	}

	private fun tool(name: String): String? =
		System
			.getenv("PATH")
			.orEmpty()
			.split(File.pathSeparator)
			.map { File(it, name) }
			.firstOrNull { it.canExecute() }
			?.path

	private companion object {
		const val PASSWORD = "s3cr3t-Password_1"
		const val URI = "rtsp://127.0.0.1/camera"
		const val TCP = "Transport: RTP/AVP/TCP;unicast;interleaved=0-1"
		const val SOUND = "Transport: RTP/AVP/TCP;unicast;interleaved=2-3"
		const val KEY_NAL_TYPE = 5
		val PARAMETERS = H264Parameters(byteArrayOf(0x67, 0x42, 0x00, 0x1E), byteArrayOf(0x68, 0xCE.toByte()))
		val KEY_FRAME = H264Frame(annexBOf(byteArrayOf(0x65, 1, 2, 3)), 0, true)
		val OTHER_FRAME = H264Frame(annexBOf(byteArrayOf(0x41, 1, 2, 3)), 0, false)

		fun annexBOf(vararg units: ByteArray): ByteArray = units.fold(ByteArray(0)) { all, unit -> all + byteArrayOf(0, 0, 0, 1) + unit }
	}
}
