package dev.xoa.marc2d

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.net.URISyntaxException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Behind an interface so the protocol can be tested without a phone. */
interface H264Source {
	/** Throws if it cannot start; [onFailure] reports a stop later on. */
	suspend fun start(
		onFrame: (H264Frame) -> Unit,
		onFailure: () -> Unit,
	): H264Parameters

	/** A client that has just joined cannot decode anything until the next key frame. */
	fun requestKeyFrame()

	fun stop()
}

/**
 * The panel's side of a call from another panel, which reaches it over RTSP: the caller's voice comes in through the
 * ONVIF backchannel, and the panel's goes out on a track of its own. Called from the connection's threads.
 */
interface TalkLine {
	/** False if the panel cannot take a call now. [send] carries the panel's voice; [hangUp] ends the call from here. */
	fun open(
		send: (ShortArray) -> Unit,
		hangUp: () -> Unit,
	): Boolean

	fun play(samples: ShortArray)

	fun close()
}

interface AacSource {
	/** Throws if it cannot start; [onFailure] reports a stop later on. */
	suspend fun start(
		onFrame: (AacFrame) -> Unit,
		onFailure: () -> Unit,
	): AacConfig

	fun stop()
}

/**
 * An RTSP server that only turns the camera on while someone is watching: the camera starts with the first authenticated
 * DESCRIBE, because the SDP needs what the encoder produces, and stops shortly after the last client leaves.
 *
 * Only RTP over the RTSP connection, as Home Assistant and Frigate use by default: it needs no more ports, and a client
 * that falls behind is noticed here, instead of losing video without anyone knowing.
 */
class RtspServer(
	private val password: String,
	private val source: H264Source,
	private val stopDelay: Duration = STOP_DELAY,
	/** So the panel shows whoever is in front that the camera is on. */
	private val onCamera: (Boolean) -> Unit = {},
	private val audio: AacSource? = null,
	/** Apart from [onCamera]: the panel shows the microphone differently. */
	private val onSound: (Boolean) -> Unit = {},
	/** Past it, a connection without a correct password only takes a place. */
	private val handshakeTimeout: Duration = HANDSHAKE_TIMEOUT,
	/** Without it, nobody can call the panel: the stream offers no backchannel. */
	private val talk: TalkLine? = null,
) {
	private val random = SecureRandom()
	private val packetizer = H264Packetizer()
	private val clients = AtomicInteger()
	private val lock = Mutex()
	private val viewers = mutableSetOf<Client>()
	private var parameters: H264Parameters? = null

	@Volatile private var audioConfig: AacConfig? = null

	@Volatile private var audioPacketizer: AacPacketizer? = null
	private var users = 0
	private var stopping: Job? = null
	private val talking = AtomicBoolean(false)

	/** Serves until cancelled. [onListening] gets the real port, as tests ask for 0. */
	suspend fun run(
		port: Int,
		onListening: (Int) -> Unit = {},
	) {
		val server = ServerSocket(port)
		try {
			onListening(server.localPort)
			coroutineScope {
				closeOnCancel(server)
				while (true) {
					val socket =
						try {
							withContext(Dispatchers.IO) { server.accept() }
						} catch (e: SocketException) {
							// Closing it is the only way to stop a blocked accept, which ignores cancellation.
							ensureActive()
							throw e
						}
					if (clients.incrementAndGet() > MAX_CLIENTS) {
						clients.decrementAndGet()
						socket.close()
						continue
					}
					launch(Dispatchers.IO) {
						try {
							Client(socket, this@coroutineScope).serve()
						} finally {
							clients.decrementAndGet()
						}
					}
				}
			}
		} finally {
			server.close()
			stopCamera()
		}
	}

	private fun CoroutineScope.closeOnCancel(closeable: Closeable) {
		launch {
			try {
				awaitCancellation()
			} finally {
				closeable.close()
			}
		}
	}

	private suspend fun acquire(scope: CoroutineScope): H264Parameters =
		lock.withLock {
			stopping?.cancel()
			stopping = null
			val current =
				parameters ?: coroutineScope {
					// At the same time: one after the other, a cold start could miss the time HA gives a picture.
					val sound = async { startSound(scope) }
					try {
						source
							.start(
								onFrame = ::deliver,
								onFailure = { scope.launch { failed() } },
							).also {
								parameters = it
								onCamera(true)
							}
					} catch (e: Throwable) {
						sound.await()
						stopSound()
						throw e
					}.also { sound.await() }
				}
			users++
			current
		}

	private suspend fun release(scope: CoroutineScope) {
		lock.withLock {
			users--
			if (users > 0) return
			stopping =
				scope.launch {
					delay(stopDelay)
					lock.withLock {
						if (users == 0) stopCamera()
					}
				}
		}
	}

	/** A microphone that fails does not take the video with it. */
	private suspend fun startSound(scope: CoroutineScope) {
		val microphone = audio ?: return
		try {
			val config =
				microphone.start(
					onFrame = ::deliverSound,
					onFailure = { scope.launch { lock.withLock { stopSound() } } },
				)
			audioPacketizer = AacPacketizer(config.sampleRate)
			audioConfig = config
			onSound(true)
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			logDisconnect(e)
		}
	}

	private fun stopSound() {
		if (audioConfig != null) {
			audio?.stop()
			onSound(false)
		}
		audioConfig = null
	}

	private fun stopCamera() {
		stopSound()
		if (parameters != null) {
			source.stop()
			onCamera(false)
		}
		parameters = null
	}

	private suspend fun failed() {
		lock.withLock { stopCamera() }
		synchronized(viewers) { viewers.toList() }.forEach { it.close() }
	}

	private fun deliver(frame: H264Frame) =
		broadcast { Outgoing(false, packetizer.packets(frame), packetizer.senderReportIfDue(frame.timestampUs), frame.keyFrame) }

	private fun deliverSound(frame: AacFrame) {
		val writer = audioPacketizer ?: return
		broadcast { Outgoing(true, listOf(writer.packet(frame)), writer.senderReportIfDue(frame.timestampUs), false) }
	}

	/** With nobody watching, nothing is built: packetizing would be work for no one. */
	private inline fun broadcast(build: () -> Outgoing) {
		val (outgoing, targets) =
			synchronized(viewers) {
				if (viewers.isEmpty()) return
				build() to viewers.toList()
			}
		targets.forEach { it.offer(outgoing) }
	}

	private class Outgoing(
		val isSound: Boolean,
		val packets: List<ByteArray>,
		val report: ByteArray?,
		val keyFrame: Boolean,
	)

	private inner class Client(
		private val socket: Socket,
		private val scope: CoroutineScope,
	) {
		private val nonce = randomHex()
		private val session = randomHex()
		private val output: OutputStream = socket.getOutputStream().buffered()
		private val queue = Channel<Outgoing>(MAX_QUEUED_FRAMES)
		private var videoChannel = 0

		@Volatile private var soundChannel: Int? = null

		/** A call: the panel's voice goes out on [talkChannel] and the caller's comes in on [voiceChannel]. */
		@Volatile private var talkChannel: Int? = null

		@Volatile private var voiceChannel: Int? = null
		private var wantsTalk = false

		@Volatile private var inCall = false
		private val talkTrack = RtspAudioTrack(RTSP_TALK_TRACK, RTP_TALK_PAYLOAD_TYPE, TALK_CODEC, TALK_SAMPLE_RATE)
		private val talkWriter = RtpWriter(RTP_TALK_PAYLOAD_TYPE, TALK_SAMPLE_RATE, random.nextInt())
		private var talkSamples = 0L
		private var acquired = false
		private var playing = false

		// Read by the handshake's deadline.
		@Volatile private var authorized = false
		private var failures = 0

		// Read by the camera's and the microphone's threads.
		@Volatile private var sawKeyFrame = false

		suspend fun serve() {
			try {
				socket.soTimeout = handshakeTimeout.inWholeMilliseconds.toInt()
				val input = BufferedInputStream(socket.getInputStream())
				coroutineScope {
					val watcher = launch { closeOnCancel(socket) }
					val sender = launch { sendFrames() }
					// A deadline for the whole handshake, not for each read: OPTIONS needs no password, and a client could keep
					// its place by asking for it now and then.
					val deadline =
						launch {
							delay(handshakeTimeout)
							if (!authorized) socket.close()
						}
					try {
						while (true) {
							val request = readRequest(input) ?: break
							if (!answer(request)) break
						}
					} finally {
						deadline.cancel()
						sender.cancel()
						watcher.cancel()
					}
				}
			} catch (e: IOException) {
				if (e !is SocketException) logDisconnect(e)
			} finally {
				synchronized(viewers) { viewers.remove(this) }
				close()
				endCall()
				if (acquired) withContext(NonCancellable) { release(scope) }
			}
		}

		fun offer(outgoing: Outgoing) {
			if (!sawKeyFrame && !outgoing.keyFrame) return
			sawKeyFrame = true
			if (outgoing.isSound && soundChannel == null) return
			// Waiting for it would hold back the rest, and dropping frames would break its video until the next key frame.
			if (queue.trySend(outgoing).isFailure) close()
		}

		fun close() {
			try {
				socket.close()
			} catch (_: IOException) {
				// It is closing anyway.
			}
		}

		private suspend fun sendFrames() {
			for (outgoing in queue) {
				val channel = if (outgoing.isSound) soundChannel ?: continue else videoChannel
				runInterruptible(Dispatchers.IO) {
					try {
						synchronized(output) {
							outgoing.packets.forEach { output.writeInterleaved(channel, it) }
							// RTCP goes on the channel after its track's.
							outgoing.report?.let { output.writeInterleaved(channel + 1, it) }
							output.flush()
						}
					} catch (_: IOException) {
						close()
					}
				}
			}
		}

		/** Skips the RTCP that clients interleave on the same connection. */
		private fun readRequest(input: InputStream): RtspRequest? {
			while (true) {
				input.mark(1)
				val first = input.read()
				if (first < 0) return null
				if (first == INTERLEAVED) {
					val (channel, packet) = readInterleaved(input) ?: return null
					if (inCall && channel == voiceChannel) hear(packet)
					continue
				}
				input.reset()
				return parseRequest(input)
			}
		}

		/** Returns whether to keep the connection. */
		private suspend fun answer(request: RtspRequest): Boolean {
			val cseq = request.headers["cseq"]
			if (cseq == null) {
				respond(BAD_REQUEST, null)
				return false
			}
			if (request.method == "OPTIONS") {
				respond(OK, cseq, listOf("Public" to "OPTIONS, DESCRIBE, SETUP, PLAY, GET_PARAMETER, TEARDOWN"))
				return true
			}
			if (!isAuthorized(request)) {
				if (request.headers["authorization"] != null) {
					// A wrong password, not the first request that asks for one: each costs time, and a few end the connection.
					failures++
					delay(FAILURE_DELAY)
				}
				respond(UNAUTHORIZED, cseq, listOf("WWW-Authenticate" to "Digest realm=\"$REALM\", nonce=\"$nonce\""))
				return failures < MAX_FAILURES
			}
			if (!authorized) {
				authorized = true
				socket.soTimeout = SESSION_READ_TIMEOUT
			}
			if (!request.isForTheCamera()) {
				respond(NOT_FOUND, cseq)
				return true
			}
			return when (request.method) {
				"DESCRIBE" -> {
					describe(request, cseq)
				}

				"SETUP" -> {
					setup(request, cseq)
				}

				"PLAY" -> {
					play(cseq)
				}

				"GET_PARAMETER", "SET_PARAMETER" -> {
					respond(OK, cseq, listOf(sessionHeader()))
					true
				}

				"TEARDOWN" -> {
					respond(OK, cseq, listOf(sessionHeader()))
					false
				}

				else -> {
					respond(NOT_ALLOWED, cseq)
					true
				}
			}
		}

		private suspend fun describe(
			request: RtspRequest,
			cseq: String,
		): Boolean {
			val parameters = acquireOrNull()
			if (parameters == null) {
				respond(UNAVAILABLE, cseq)
				return true
			}
			wantsTalk = talk != null && request.headers["require"]?.contains(RtspSession.BACKCHANNEL) == true
			val body = sdp(parameters, audioConfig, talk = wantsTalk)
			respond(
				OK,
				cseq,
				listOf(
					"Content-Type" to "application/sdp",
					"Content-Base" to "${request.uri.removeSuffix("/")}/",
					"Content-Length" to body.toByteArray().size.toString(),
				),
				body,
			)
			return true
		}

		private suspend fun setup(
			request: RtspRequest,
			cseq: String,
		): Boolean {
			val transport = request.headers["transport"].orEmpty()
			if ("TCP" !in transport.uppercase()) {
				respond(UNSUPPORTED_TRANSPORT, cseq)
				return true
			}
			if (acquireOrNull() == null) {
				respond(UNAVAILABLE, cseq)
				return true
			}
			val track = request.track()
			if ((track == RTSP_SOUND_TRACK && audioConfig == null) || (track in TALK_TRACKS && !wantsTalk)) {
				respond(NOT_FOUND, cseq)
				return true
			}
			// Up to 254: RTCP goes on the channel after it.
			val channel = interleavedChannel(transport)?.takeIf { it in 0..254 } ?: DEFAULT_CHANNELS.getValue(track)
			when (track) {
				RTSP_SOUND_TRACK -> soundChannel = channel
				RTSP_TALK_TRACK -> talkChannel = channel
				RTSP_VOICE_TRACK -> voiceChannel = channel
				else -> videoChannel = channel
			}
			respond(OK, cseq, listOf("Transport" to "RTP/AVP/TCP;unicast;interleaved=$channel-${channel + 1}", sessionHeader()))
			return true
		}

		private fun play(cseq: String): Boolean {
			if (!acquired) {
				respond(WRONG_STATE, cseq)
				return true
			}
			if (!inCall && talkChannel != null && voiceChannel != null && !startCall()) {
				respond(UNAVAILABLE, cseq)
				return false
			}
			respond(OK, cseq, listOf(sessionHeader(), "Range" to "npt=now-"))
			// From here only the writes tell if the client is gone: not all of them send anything over TCP while playing.
			socket.soTimeout = 0
			if (!playing) {
				playing = true
				synchronized(viewers) { viewers.add(this) }
				source.requestKeyFrame()
			}
			return true
		}

		/** One call at a time, and only if the panel can take it: someone else may be calling, or it may be on another call. */
		private fun startCall(): Boolean {
			val line = talk ?: return false
			if (!talking.compareAndSet(false, true)) return false
			if (!line.open(send = ::speak, hangUp = ::close)) {
				talking.set(false)
				return false
			}
			inCall = true
			return true
		}

		private fun endCall() {
			if (!inCall) return
			inCall = false
			talk?.close()
			talking.set(false)
		}

		private fun hear(packet: ByteArray) {
			val rtp = RtpPacket.parse(packet, packet.size) ?: return
			if (rtp.payloadType != RTP_VOICE_PAYLOAD_TYPE) return
			talk?.play(talkTrack.decode(packet, rtp.payloadOffset, rtp.payloadLength))
		}

		/** From the microphone's thread, in frames of 20 ms. */
		private fun speak(samples: ShortArray) {
			val channel = talkChannel ?: return
			val packet = talkWriter.packet(talkTrack.encode(samples), talkSamples * MICROS_PER_SECOND / TALK_SAMPLE_RATE, false)
			talkSamples += samples.size
			try {
				synchronized(output) {
					output.writeInterleaved(channel, packet)
					output.flush()
				}
			} catch (_: IOException) {
				close()
			}
		}

		private suspend fun acquireOrNull(): H264Parameters? {
			if (acquired) return parameters
			return try {
				acquire(scope).also { acquired = true }
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				logDisconnect(e)
				null
			}
		}

		private fun isAuthorized(request: RtspRequest): Boolean {
			val digest = digestFields(request.headers["authorization"] ?: return false) ?: return false
			if (digest["username"] != RTSP_USER || digest["realm"] != REALM || digest["nonce"] != nonce) return false
			val uri = digest["uri"] ?: return false
			val response = digest["response"] ?: return false
			val expected = digestResponse(RTSP_USER, REALM, password, nonce, request.method, uri)
			return MessageDigest.isEqual(expected.toByteArray(), response.lowercase().toByteArray())
		}

		private fun sessionHeader() = "Session" to "$session;timeout=$SESSION_TIMEOUT_SECONDS"

		private fun respond(
			status: String,
			cseq: String?,
			headers: List<Pair<String, String>> = emptyList(),
			body: String = "",
		) {
			val head =
				buildString {
					append("RTSP/1.0 $status\r\n")
					if (cseq != null) append("CSeq: $cseq\r\n")
					headers.forEach { (name, value) -> append("$name: $value\r\n") }
					append("\r\n")
				}
			synchronized(output) {
				output.write((head + body).toByteArray())
				output.flush()
			}
		}
	}

	private fun randomHex(): String {
		val bytes = ByteArray(16)
		random.nextBytes(bytes)
		return bytes.toHex()
	}

	private fun logDisconnect(e: Exception) {
		onProblem(e::class.simpleName ?: "error")
	}

	/** Never with the request: it carries the digest of the password. */
	var onProblem: (String) -> Unit = {}

	companion object {
		const val RTSP_USER = "marc2d"
		private const val REALM = "marc2d"
		private const val OK = "200 OK"
		private const val BAD_REQUEST = "400 Bad Request"
		private const val UNAUTHORIZED = "401 Unauthorized"
		private const val NOT_FOUND = "404 Not Found"
		private const val NOT_ALLOWED = "405 Method Not Allowed"
		private const val WRONG_STATE = "455 Method Not Valid In This State"
		private const val UNSUPPORTED_TRANSPORT = "461 Unsupported Transport"
		private const val UNAVAILABLE = "503 Service Unavailable"
		private const val MAX_CLIENTS = 8

		// About 4 seconds, counting the frames of both tracks.
		private const val MAX_QUEUED_FRAMES = 120
		private const val SESSION_READ_TIMEOUT = 30_000
		private const val MAX_FAILURES = 3
		private val FAILURE_DELAY = 1.seconds
		private val HANDSHAKE_TIMEOUT = 5.seconds
		private const val SESSION_TIMEOUT_SECONDS = 60

		/** Clients often connect twice in a row to look at the stream first: the camera should not blink between them. */
		private val STOP_DELAY = 10.seconds
	}
}

internal class RtspRequest(
	val method: String,
	val uri: String,
	val headers: Map<String, String>,
) {
	fun isForTheCamera(): Boolean {
		val path =
			try {
				URI(uri).path.orEmpty()
			} catch (_: URISyntaxException) {
				return false
			}
		return path.trimEnd('/') in listOf(RTSP_PATH) + ALL_TRACKS.map { "$RTSP_PATH/$it" }
	}

	/** The video's for the stream itself, as clients that set it up whole ask. */
	fun track(): String = ALL_TRACKS.firstOrNull { uri.trimEnd('/').endsWith("/$it") } ?: RTSP_TRACK
}

/** Sizes are bounded: anyone on the network can connect before authenticating. */
internal fun parseRequest(input: InputStream): RtspRequest? {
	val lines = mutableListOf<String>()
	var total = 0
	while (true) {
		val line = readRtspLine(input, MAX_REQUEST) ?: return null
		if (line.isEmpty()) break
		total += line.length
		if (total > MAX_REQUEST) throw IOException("Request too long")
		lines += line
	}
	val parts = lines.firstOrNull()?.split(" ") ?: throw IOException("Empty request")
	if (parts.size != 3) throw IOException("Bad request line")
	val headers = rtspHeaders(lines.drop(1))
	val length = headers["content-length"]?.toLongOrNull() ?: 0
	if (length !in 0..MAX_REQUEST) throw IOException("Body too long")
	input.skipNBytes(length)
	return RtspRequest(parts[0], parts[1], headers)
}

/** Without its CRLF. [limit] bounds it: the other side may be anyone. */
internal fun readRtspLine(
	input: InputStream,
	limit: Int,
): String? {
	val line = ByteArrayOutputStream()
	while (true) {
		val byte = input.read()
		if (byte < 0) return null
		if (byte == '\n'.code) break
		if (line.size() >= limit) throw IOException("Line too long")
		if (byte != '\r'.code) line.write(byte)
	}
	return line.toString(Charsets.UTF_8)
}

/** Keyed by lowercase name. */
internal fun rtspHeaders(lines: List<String>): Map<String, String> =
	lines
		.mapNotNull { line ->
			val colon = line.indexOf(':')
			if (colon > 0) line.take(colon).trim().lowercase() to line.substring(colon + 1).trim() else null
		}.toMap()

/** RFC 2326, 10.12. */
internal fun interleaved(
	channel: Int,
	packet: ByteArray,
): ByteArray = ByteArrayOutputStream(INTERLEAVED_PREFIX + packet.size).apply { writeInterleaved(channel, packet) }.toByteArray()

/** Streamed, so the packet is not copied once per viewer to prefix it. */
internal fun OutputStream.writeInterleaved(
	channel: Int,
	packet: ByteArray,
) {
	write(INTERLEAVED)
	write(channel)
	write(packet.size shr 8)
	write(packet.size)
	write(packet)
}

/** Once its `$` has been read. Null if the stream ends, even halfway. */
internal fun readInterleaved(input: InputStream): Pair<Int, ByteArray>? {
	val channel = input.read()
	val high = input.read()
	val low = input.read()
	if (channel < 0 || high < 0 || low < 0) return null
	val length = (high shl 8) or low
	val packet = input.readNBytes(length)
	return if (packet.size < length) null else channel to packet
}

internal fun interleavedChannel(transport: String?): Int? =
	transport
		?.let { INTERLEAVED_CHANNEL.find(it) }
		?.groupValues
		?.get(1)
		?.toIntOrNull()

internal fun digestFields(header: String): Map<String, String>? {
	if (!header.startsWith("Digest ", ignoreCase = true)) return null
	return Regex("(\\w+)=(?:\"([^\"]*)\"|([^,\\s]+))")
		.findAll(header.substring("Digest ".length))
		.associate { it.groupValues[1].lowercase() to it.groupValues[2].ifEmpty { it.groupValues[3] } }
}

/** Digest without `qop` (RFC 2617), as RTSP servers ask for it. */
internal fun digestResponse(
	user: String,
	realm: String,
	password: String,
	nonce: String,
	method: String,
	uri: String,
): String = md5("${md5("$user:$realm:$password")}:$nonce:${md5("$method:$uri")}")

internal fun md5(text: String): String =
	MessageDigest
		.getInstance("MD5")
		.digest(text.toByteArray())
		.toHex()

internal fun sdp(
	parameters: H264Parameters,
	audio: AacConfig? = null,
	talk: Boolean = false,
): String {
	val encoder = Base64.getEncoder()
	val profile =
		parameters.sps
			.drop(1)
			.take(3)
			.toByteArray()
			.toHex()
	val sets = "${encoder.encodeToString(parameters.sps)},${encoder.encodeToString(parameters.pps)}"
	val video =
		listOf(
			"v=0",
			"o=- 0 0 IN IP4 0.0.0.0",
			"s=marc2d",
			"c=IN IP4 0.0.0.0",
			"t=0 0",
			"a=control:*",
			"m=video 0 RTP/AVP $RTP_PAYLOAD_TYPE",
			"a=rtpmap:$RTP_PAYLOAD_TYPE H264/90000",
			"a=fmtp:$RTP_PAYLOAD_TYPE packetization-mode=1;profile-level-id=$profile;sprop-parameter-sets=$sets",
			"a=control:$RTSP_TRACK",
		)
	val sound =
		audio
			?.let {
				listOf(
					"m=audio 0 RTP/AVP $RTP_AUDIO_PAYLOAD_TYPE",
					"a=rtpmap:$RTP_AUDIO_PAYLOAD_TYPE mpeg4-generic/${it.sampleRate}/${it.channels}",
					"a=fmtp:$RTP_AUDIO_PAYLOAD_TYPE streamtype=5;profile-level-id=1;mode=AAC-hbr;sizelength=13;indexlength=3;indexdeltalength=3;config=${it.config.toHex()}",
					"a=control:$RTSP_SOUND_TRACK",
				)
			}.orEmpty()
	// The panel's voice, and the caller's through the ONVIF backchannel: sendonly, as the client sees it.
	val call =
		if (talk) {
			listOf(
				"m=audio 0 RTP/AVP $RTP_TALK_PAYLOAD_TYPE",
				"a=rtpmap:$RTP_TALK_PAYLOAD_TYPE $TALK_CODEC/$TALK_SAMPLE_RATE",
				"a=control:$RTSP_TALK_TRACK",
				"m=audio 0 RTP/AVP $RTP_VOICE_PAYLOAD_TYPE",
				"a=rtpmap:$RTP_VOICE_PAYLOAD_TYPE $TALK_CODEC/$TALK_SAMPLE_RATE",
				"a=sendonly",
				"a=control:$RTSP_VOICE_TRACK",
			)
		} else {
			emptyList()
		}
	return (video + sound + call + "").joinToString("\r\n")
}

const val RTSP_PORT = 8554
const val RTSP_PATH = "/camera"
private const val RTSP_TRACK = "track0"
private const val RTSP_SOUND_TRACK = "track1"
private const val RTSP_TALK_TRACK = "track2"
private const val RTSP_VOICE_TRACK = "track3"
private val ALL_TRACKS = listOf(RTSP_TRACK, RTSP_SOUND_TRACK, RTSP_TALK_TRACK, RTSP_VOICE_TRACK)
private val TALK_TRACKS = setOf(RTSP_TALK_TRACK, RTSP_VOICE_TRACK)
private val DEFAULT_CHANNELS = mapOf(RTSP_TRACK to 0, RTSP_SOUND_TRACK to 2, RTSP_TALK_TRACK to 4, RTSP_VOICE_TRACK to 6)

// Uncompressed: on the home network the bandwidth does not matter, and both sides already handle it.
internal const val TALK_CODEC = "L16"
internal const val TALK_SAMPLE_RATE = 16_000
private const val RTP_TALK_PAYLOAD_TYPE = 98
private const val RTP_VOICE_PAYLOAD_TYPE = 99
private const val MAX_REQUEST = 16 * 1024
internal const val INTERLEAVED = '$'.code
private const val INTERLEAVED_PREFIX = 4
private val INTERLEAVED_CHANNEL = Regex("interleaved=(\\d+)")
