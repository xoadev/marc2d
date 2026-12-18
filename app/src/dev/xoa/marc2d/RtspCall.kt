package dev.xoa.marc2d

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Log
import android.view.Surface
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Opens as soon as it rings, to show who is at the door. SIP, if any, only tells the intercom someone answered. Started and
 * stopped from the main thread; the session runs on threads of its own.
 */
class RtspCall(
	private val context: Context,
	private val url: String,
	/** The street is far quieter than another panel, which needs no boost. */
	private val soundGain: Int = STREET_GAIN,
	/** When the other side ends the session, as a panel does on hanging up: a VTO's calls end through SIP instead. */
	private val onEnded: () -> Unit = {},
) {
	@Volatile private var running = true

	/** So the conversation goes on without SIP. */
	@Volatile var isAnswered = false
		private set

	@Volatile private var session: RtspSession? = null

	@Volatile private var surface: Surface? = null
	private val video = VideoDecoder()
	private var speaker: AudioTrack? = null

	fun start() {
		Thread({ receive() }, "marc2d-rtsp-in").start()
	}

	fun setSurface(surface: Surface?) {
		this.surface = surface
	}

	fun answer() {
		if (isAnswered || !running) return
		isAnswered = true
		val manager = context.getSystemService(AudioManager::class.java)
		manager.mode = AudioManager.MODE_IN_COMMUNICATION
		useSpeaker(context)
		Thread({ speak() }, "marc2d-rtsp-out").start()
	}

	fun stop() {
		if (!running) return
		running = false
		val open = session
		// The teardown is network work: not on the main thread.
		Thread({ open?.close() }, "marc2d-rtsp-close").start()
		if (isAnswered) {
			val manager = context.getSystemService(AudioManager::class.java)
			manager.clearCommunicationDevice()
			manager.mode = AudioManager.MODE_NORMAL
		}
	}

	private fun receive() {
		val opened =
			try {
				RtspSession.open(url)
			} catch (e: IOException) {
				// Never the URL: it carries the password.
				Log.w(TAG, "Intercom RTSP not opened: ${e.message}")
				if (running) onEnded()
				return
			}
		session = opened
		if (!running) {
			opened.close()
			return
		}
		val offer = opened.offer
		Log.i(TAG, "Intercom RTSP: video ${offer.video != null}, sound ${offer.sound?.codec}, voice ${offer.voice?.codec}")
		val depacketizer = H264Depacketizer()
		try {
			opened.receive { media, rtp, data ->
				if (!running) throw IOException("Stopped")
				when (media) {
					RtspMedia.Video -> depacketizer.push(rtp, data)?.let { video.decode(it, rtp.timestamp, offer.video?.parameters, surface) }
					RtspMedia.Sound -> if (isAnswered) offer.sound?.let { play(it, it.decode(data, rtp.payloadOffset, rtp.payloadLength)) }
				}
			}
		} catch (e: Exception) {
			if (running) Log.w(TAG, "Intercom RTSP stopped: ${e::class.simpleName}")
		} finally {
			video.release()
			speaker?.release()
			speaker = null
		}
		if (running) onEnded()
	}

	private fun play(
		track: RtspAudioTrack,
		samples: ShortArray,
	) {
		val out = speaker ?: createSpeaker(track.sampleRate).also { speaker = it }
		// Never blocking: the video comes on the same thread.
		val louder = amplify(samples, soundGain)
		out.write(louder, 0, louder.size, AudioTrack.WRITE_NON_BLOCKING)
	}

	private fun createSpeaker(sampleRate: Int): AudioTrack {
		val minimum = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
		return monoPcmTrack(
			AudioAttributes.USAGE_VOICE_COMMUNICATION,
			AudioAttributes.CONTENT_TYPE_SPEECH,
			sampleRate,
			AudioTrack.MODE_STREAM,
			// Enough for the network's ups and downs, little enough not to delay the conversation.
			maxOf(minimum, sampleRate * 2 * SPEAKER_BUFFER_MILLIS / 1000),
		).apply { play() }
	}

	private fun speak() {
		try {
			// The session may still be opening when answering right away, as with Talk.
			while (running && session == null) Thread.sleep(WAIT_MILLIS)
			val open = session ?: return
			val voice = open.offer.voice
			if (voice == null) {
				Log.w(TAG, "Intercom RTSP has no backchannel")
				return
			}
			recordMicrophone(voice, { running }) { open.sendVoice(it) }
		} catch (e: Exception) {
			if (running) Log.w(TAG, "Intercom RTSP voice stopped: ${e::class.simpleName}")
		}
	}

	private companion object {
		const val TAG = "marc2d"
		const val SPEAKER_BUFFER_MILLIS = 160
		const val WAIT_MILLIS = 50L
	}
}

/**
 * The access units since the last key frame are kept, so a new surface shows the picture at once. [onSize] gets the
 * picture's size whenever it changes, so that whoever shows it keeps its proportions.
 */
internal class VideoDecoder(
	private val onSize: (width: Int, height: Int) -> Unit = { _, _ -> },
) {
	private var codec: MediaCodec? = null
	private var shownOn: Surface? = null
	private val sinceKeyFrame = ArrayDeque<ByteArray>()
	private val info = MediaCodec.BufferInfo()

	fun decode(
		unit: ByteArray,
		timestamp: Long,
		parameters: H264Parameters?,
		surface: Surface?,
	) {
		if (H264Depacketizer.isKeyFrame(unit)) sinceKeyFrame.clear()
		if (sinceKeyFrame.size < MAX_KEPT) sinceKeyFrame.addLast(unit)
		if (surface != shownOn) {
			release()
			shownOn = surface
			if (surface != null) {
				codec = create(surface, parameters)
				sinceKeyFrame.dropLast(1).forEach { feed(it, timestamp) }
			}
		}
		feed(unit, timestamp)
	}

	private fun create(
		surface: Surface,
		parameters: H264Parameters?,
	): MediaCodec? =
		try {
			val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, MAX_WIDTH, MAX_HEIGHT)
			parameters?.let {
				format.setByteBuffer("csd-0", ByteBuffer.wrap(H264Depacketizer.START_CODE + it.sps))
				format.setByteBuffer("csd-1", ByteBuffer.wrap(H264Depacketizer.START_CODE + it.pps))
			}
			MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
				configure(format, surface, null, 0)
				start()
			}
		} catch (e: Exception) {
			Log.w("marc2d", "Video decoder: ${e::class.simpleName}")
			null
		}

	private fun feed(
		unit: ByteArray,
		timestamp: Long,
	) {
		val decoder = codec ?: return
		try {
			val index = decoder.dequeueInputBuffer(INPUT_TIMEOUT_US)
			if (index >= 0) {
				decoder.getInputBuffer(index)?.apply {
					clear()
					put(unit)
				}
				decoder.queueInputBuffer(index, 0, unit.size, timestamp * MICROS_PER_SECOND / VIDEO_CLOCK, 0)
			}
			while (true) {
				val out = decoder.dequeueOutputBuffer(info, 0)
				when {
					out >= 0 -> decoder.releaseOutputBuffer(out, true)
					out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> reportSize(decoder.outputFormat)
					out == MediaCodec.INFO_TRY_AGAIN_LATER -> break
				}
			}
		} catch (e: IllegalStateException) {
			// A surface gone from under it: the next one starts a new decoder.
			release()
		}
	}

	/** The crop, when there is one, is the picture: the rest is the encoder's padding up to whole macroblocks. */
	private fun reportSize(format: MediaFormat) {
		val width =
			if (format.containsKey(KEY_CROP_LEFT)) {
				format.getInteger(KEY_CROP_RIGHT) - format.getInteger(KEY_CROP_LEFT) + 1
			} else {
				format.getInteger(MediaFormat.KEY_WIDTH)
			}
		val height =
			if (format.containsKey(KEY_CROP_TOP)) {
				format.getInteger(KEY_CROP_BOTTOM) - format.getInteger(KEY_CROP_TOP) + 1
			} else {
				format.getInteger(MediaFormat.KEY_HEIGHT)
			}
		if (width > 0 && height > 0) onSize(width, height)
	}

	fun release() {
		codec?.let {
			try {
				it.stop()
			} catch (_: IllegalStateException) {
				// Already stopped.
			}
			it.release()
		}
		codec = null
		shownOn = null
	}

	private companion object {
		const val MAX_WIDTH = 1920
		const val MAX_HEIGHT = 1080
		const val MAX_KEPT = 120
		const val INPUT_TIMEOUT_US = 10_000L
		const val KEY_CROP_LEFT = "crop-left"
		const val KEY_CROP_RIGHT = "crop-right"
		const val KEY_CROP_TOP = "crop-top"
		const val KEY_CROP_BOTTOM = "crop-bottom"
	}
}

/** Blocks the calling thread while [running]. */
internal fun recordMicrophone(
	track: RtspAudioTrack,
	running: () -> Boolean,
	send: (ShortArray) -> Unit,
) {
	val frameSamples = track.frameSamples
	// The communication source already gets Android's echo cancelling and noise suppression for calls. Adding them again
	// by hand crashed the Pixel 3a's audio service (add_remove_audio_effect), leaving the panel without sound.
	val microphone =
		monoMicrophone(MediaRecorder.AudioSource.VOICE_COMMUNICATION, track.sampleRate, frameSamples * 2 * MICROPHONE_BUFFERED_FRAMES)
	try {
		microphone.startRecording()
		val frame = ShortArray(frameSamples)
		while (running()) {
			var read = 0
			while (read < frame.size && running()) {
				val got = microphone.read(frame, read, frame.size - read)
				if (got < 0) return
				read += got
			}
			if (running()) send(frame)
		}
	} finally {
		microphone.release()
	}
}

/** There is no earpiece on the wall: calls always go to the speaker. */
internal fun useSpeaker(context: Context) {
	val manager = context.getSystemService(AudioManager::class.java)
	manager.availableCommunicationDevices
		.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
		?.let(manager::setCommunicationDevice)
}

/**
 * The VTO's street sound arrives at about -20 dBFS on average, but the Pixel 3a plays calls through the speaker far quieter
 * than media, even at the call volume's top. ponytail: a fixed gain, where loud peaks clip; a limiter, or a volume set
 * from Home Assistant, if one gain does not suit every intercom.
 */
private const val STREET_GAIN = 3

private const val MICROPHONE_BUFFERED_FRAMES = 6
