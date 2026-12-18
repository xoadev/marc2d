package dev.xoa.marc2d

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A call from another panel, which opens at once, like a door station's: so that nobody is listened to without knowing,
 * it starts with a tone and shows the call screen until either panel hangs up. [busy] says the panel is on another call.
 */
class PanelTalk(
	private val context: Context,
	private val busy: () -> Boolean,
) : TalkLine {
	private val _active = MutableStateFlow(false)
	val active: StateFlow<Boolean> = _active.asStateFlow()

	@Volatile private var running = false

	@Volatile private var endFromHere: (() -> Unit)? = null

	@Volatile private var speaker: AudioTrack? = null
	private val main = Handler(Looper.getMainLooper())

	override fun open(
		send: (ShortArray) -> Unit,
		hangUp: () -> Unit,
	): Boolean {
		synchronized(this) {
			if (running || busy()) return false
			running = true
		}
		endFromHere = hangUp
		val manager = context.getSystemService(AudioManager::class.java)
		manager.mode = AudioManager.MODE_IN_COMMUNICATION
		useSpeaker(context)
		announce()
		speaker =
			monoPcmTrack(
				AudioAttributes.USAGE_VOICE_COMMUNICATION,
				AudioAttributes.CONTENT_TYPE_SPEECH,
				TALK_SAMPLE_RATE,
				AudioTrack.MODE_STREAM,
				maxOf(
					AudioTrack.getMinBufferSize(TALK_SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT),
					TALK_SAMPLE_RATE * BYTES_PER_SAMPLE * SPEAKER_BUFFER_MILLIS / MILLIS_PER_SECOND,
				),
			).apply { play() }
		Thread({ speak(send) }, "marc2d-talk-out").start()
		_active.value = true
		return true
	}

	override fun play(samples: ShortArray) {
		// Never blocking: the caller's voice comes on the connection's thread.
		speaker?.write(samples, 0, samples.size, AudioTrack.WRITE_NON_BLOCKING)
	}

	override fun close() {
		if (!running) return
		running = false
		endFromHere = null
		speaker?.release()
		speaker = null
		val manager = context.getSystemService(AudioManager::class.java)
		manager.clearCommunicationDevice()
		manager.mode = AudioManager.MODE_NORMAL
		_active.value = false
	}

	/** From the call screen: the caller's session ends, and with it its call. */
	fun hangUp() {
		endFromHere?.invoke()
	}

	private fun speak(send: (ShortArray) -> Unit) {
		try {
			recordMicrophone(TALK_TRACK, { running }, send)
		} catch (e: Exception) {
			if (running) Log.w(TAG, "Panel call voice stopped: ${e::class.simpleName}")
		}
	}

	private fun announce() {
		val tone = ToneGenerator(AudioManager.STREAM_VOICE_CALL, TONE_VOLUME)
		tone.startTone(ToneGenerator.TONE_PROP_ACK, TONE_MILLIS)
		main.postDelayed({ tone.release() }, TONE_MILLIS + TONE_RELEASE_MARGIN_MILLIS)
	}

	private companion object {
		const val TAG = "marc2d"
		const val TONE_VOLUME = 80
		const val TONE_MILLIS = 400
		const val TONE_RELEASE_MARGIN_MILLIS = 200L
		const val BYTES_PER_SAMPLE = 2
		const val MILLIS_PER_SECOND = 1000
		const val SPEAKER_BUFFER_MILLIS = 160
		val TALK_TRACK = RtspAudioTrack("", 0, TALK_CODEC, TALK_SAMPLE_RATE)
	}
}
