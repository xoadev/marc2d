package dev.xoa.marc2d

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.TextureView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readAvailable
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private val cameraClient by lazy { HttpClient(OkHttp) }
private val RETRY = 3.seconds
private const val BUFFER_BYTES = 16 * 1024

/** Who Talk calls on a camera: its intercom, or the panel the camera belongs to, which answers by itself. */
sealed interface TalkTo {
	data class Intercom(
		val name: String,
	) : TalkTo

	data class Panel(
		val name: String,
		val rtsp: String,
	) : TalkTo
}

/** Only another panel's camera comes with its stream: one with an intercom calls the intercom. */
internal fun talkTo(camera: CameraConfig): TalkTo? = camera.intercom?.let(TalkTo::Intercom) ?: camera.rtsp?.let { TalkTo.Panel(camera.name, it) }

@Composable
fun CameraScreen(
	cameras: List<CameraConfig>,
	connection: HaConnection,
	onTalk: (TalkTo) -> Unit,
	onClose: () -> Unit,
	modifier: Modifier = Modifier,
) {
	val pager = rememberPagerState { cameras.size }
	AutoClosingOverlay(onClose, modifier, closeDescription = "Exit") {
		HorizontalPager(state = pager, beyondViewportPageCount = 0, modifier = Modifier.fillMaxSize()) { page ->
			CameraView(cameras[page], connection, active = pager.currentPage == page)
		}
		val current = cameras.getOrNull(pager.currentPage)
		Text(
			text = current?.name.orEmpty(),
			color = Color.White,
			fontSize = 24.sp,
			modifier =
				Modifier
					.align(Alignment.TopStart)
					.padding(24.dp),
		)
		current?.let(::talkTo)?.let { target ->
			PixelButton(
				icon = PixelIcon.Talk,
				description = "Talk",
				onClick = { onTalk(target) },
				modifier =
					Modifier
						.align(Alignment.BottomEnd)
						.padding(24.dp),
			)
		}
		if (cameras.size > 1) {
			Row(
				horizontalArrangement = Arrangement.spacedBy(8.dp),
				modifier =
					Modifier
						.align(Alignment.BottomCenter)
						.padding(24.dp),
			) {
				repeat(cameras.size) { index ->
					Box(
						Modifier
							.size(10.dp)
							.background(if (index == pager.currentPage) Color.White else Color.DarkGray, CircleShape),
					)
				}
			}
		}
	}
}

@Composable
internal fun CameraView(
	camera: CameraConfig,
	connection: HaConnection,
	active: Boolean,
) {
	// Another panel's camera plays from its own stream; if that fails, HA's MJPEG is still there.
	var streamFailed by remember(camera) { mutableStateOf(false) }
	val stream = camera.rtsp
	if (stream != null && !streamFailed) {
		if (active) RtspCameraView(stream, camera.name) { streamFailed = true }
		return
	}
	var image by remember { mutableStateOf<Bitmap?>(null) }
	// Only the visible one is downloaded: each stream uses up network and strains the camera.
	LaunchedEffect(camera, connection, active) {
		if (active) streamFrames(camera, connection) { image = it }
	}
	Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
		val current = image
		if (current == null) {
			Text("Connecting…", color = Color.Gray, fontSize = 20.sp)
		} else {
			Image(current.asImageBitmap(), camera.name, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
		}
	}
}

@Composable
private fun RtspCameraView(
	url: String,
	name: String,
	onFail: () -> Unit,
) {
	var size by remember(url) { mutableStateOf<IntSize?>(null) }
	val viewer = remember(url) { RtspViewer(url, onSize = { width, height -> size = IntSize(width, height) }, onFailed = onFail) }
	DisposableEffect(viewer) {
		viewer.start()
		onDispose { viewer.stop() }
	}
	Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
		val shown = size
		AndroidView(
			factory = { context -> TextureView(context).also(viewer::showOn).apply { contentDescription = name } },
			modifier = if (shown == null) Modifier.fillMaxSize() else Modifier.aspectRatio(shown.width.toFloat() / shown.height),
		)
		if (shown == null) Text("Connecting…", color = Color.Gray, fontSize = 20.sp)
	}
}

private suspend fun streamFrames(
	camera: CameraConfig,
	connection: HaConnection,
	onImage: (Bitmap) -> Unit,
) {
	val url = connection.url.trim().trimEnd('/') + "/api/camera_proxy_stream/" + camera.entity
	while (true) {
		try {
			withContext(Dispatchers.IO) {
				cameraClient
					.prepareGet(url) { header("Authorization", "Bearer ${connection.token}") }
					.execute { response ->
						val channel = response.bodyAsChannel()
						val parser = MjpegParser()
						val buffer = ByteArray(BUFFER_BYTES)
						while (true) {
							val read = channel.readAvailable(buffer)
							if (read < 0) break
							parser.feed(buffer, read) { jpeg ->
								BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.let(onImage)
							}
						}
					}
			}
		} catch (e: CancellationException) {
			throw e
		} catch (_: Exception) {
			// The camera or HA may be away: keep showing the last image and retry.
		}
		delay(RETRY)
	}
}
