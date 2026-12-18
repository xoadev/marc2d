package dev.xoa.marc2d

import android.graphics.SurfaceTexture
import android.util.Log
import android.view.Surface
import android.view.TextureView
import java.io.IOException

/**
 * Another panel's camera, played from its RTSP stream: the video alone, decoded on a thread of its own. [onFailed] is told
 * once if the stream cannot be opened or stops, so that the camera falls back to HA.
 */
class RtspViewer(
	private val url: String,
	onSize: (width: Int, height: Int) -> Unit,
	private val onFailed: () -> Unit,
) {
	@Volatile private var running = true

	@Volatile private var session: RtspSession? = null

	@Volatile private var surface: Surface? = null
	private val video = VideoDecoder(onSize)

	fun start() {
		Thread({ receive() }, "marc2d-rtsp-view").start()
	}

	fun stop() {
		if (!running) return
		running = false
		val open = session
		// The teardown is network work: not on the main thread.
		Thread({ open?.close() }, "marc2d-rtsp-view-close").start()
	}

	/** Shows the video on [view] while it has a surface. */
	fun showOn(view: TextureView) {
		view.surfaceTextureListener =
			object : TextureView.SurfaceTextureListener {
				override fun onSurfaceTextureAvailable(
					texture: SurfaceTexture,
					width: Int,
					height: Int,
				) {
					surface = Surface(texture)
				}

				override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
					val gone = surface
					surface = null
					gone?.release()
					return true
				}

				override fun onSurfaceTextureSizeChanged(
					texture: SurfaceTexture,
					width: Int,
					height: Int,
				) = Unit

				override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
			}
	}

	private fun receive() {
		val opened =
			try {
				RtspSession.open(url, backchannel = false)
			} catch (e: IOException) {
				// Never the URL: it carries the password.
				Log.w(TAG, "Panel camera RTSP not opened, through HA instead: ${e.message}")
				if (running) onFailed()
				return
			}
		session = opened
		if (!running) {
			opened.close()
			return
		}
		val depacketizer = H264Depacketizer()
		try {
			opened.receive { media, rtp, data ->
				if (!running) throw IOException("Stopped")
				if (media == RtspMedia.Video) {
					depacketizer.push(rtp, data)?.let { video.decode(it, rtp.timestamp, opened.offer.video?.parameters, surface) }
				}
			}
		} catch (e: Exception) {
			if (running) {
				Log.w(TAG, "Panel camera RTSP stopped, through HA instead: ${e::class.simpleName}")
				onFailed()
			}
		} finally {
			video.release()
		}
	}

	private companion object {
		const val TAG = "marc2d"
	}
}
