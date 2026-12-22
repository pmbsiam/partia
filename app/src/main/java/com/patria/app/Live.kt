package com.patria.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.Query
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.io.File
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/**
 * Records camera + mic continuously and cuts the stream into ~2 second MP4 files.
 * The encoders never stop between files, so there are no gaps at the joins.
 */
class Segmenter(private val ctx: Context, private val video: Boolean, private val onSegment: (File, Long) -> Unit) {
    private val width = 640
    private val height = 480
    private val rate = 44100
    @Volatile private var running = false
    private val lock = Any()
    private val camThread = HandlerThread("patria-cam").apply { start() }
    private val handler = Handler(camThread.looper)
    private var camera: CameraDevice? = null
    private var videoEncoder: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null
    private var muxer: MediaMuxer? = null
    private var videoTrack = -1
    private var audioTrack = -1
    private var file: File? = null
    private var segmentStart = 0L
    private var lastTime = 0L
    private var videoBase = -1L
    private var rotation = 270
    private val threads = mutableListOf<Thread>()

    @SuppressLint("MissingPermission")
    fun start(preview: Surface?) {
        running = true
        threads += thread { audioLoop() }
        if (!video) return
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 700_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val input = encoder.createInputSurface()
        encoder.start()
        videoEncoder = encoder
        encoderSurface = input
        threads += thread { val info = MediaCodec.BufferInfo(); while (running) drain(encoder, info, true) }

        val manager = ctx.getSystemService(CameraManager::class.java)
        val id = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        } ?: manager.cameraIdList.first()
        rotation = manager.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                if (!running) return device.close()
                camera = device
                val targets = listOfNotNull(input, preview)
                @Suppress("DEPRECATION")
                device.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        runCatching {
                            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                            targets.forEach { request.addTarget(it) }
                            session.setRepeatingRequest(request.build(), null, handler)
                        }
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {}
                }, handler)
            }
            override fun onDisconnected(device: CameraDevice) = device.close()
            override fun onError(device: CameraDevice, error: Int) = device.close()
        }, handler)
    }

    @SuppressLint("MissingPermission")
    private fun audioLoop() {
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 8192))
        val echo = if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(record.audioSessionId) else null
        echo?.enabled = true
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        record.startRecording()
        val pcm = ByteArray(2048)
        val info = MediaCodec.BufferInfo()
        var samples = 0L
        while (running) {
            val read = record.read(pcm, 0, pcm.size)
            if (read <= 0) continue
            val index = encoder.dequeueInputBuffer(10_000)
            if (index >= 0) {
                encoder.getInputBuffer(index)!!.apply { clear(); put(pcm, 0, read) }
                encoder.queueInputBuffer(index, 0, read, samples * 1_000_000 / rate, 0)
            }
            samples += read / 2
            drain(encoder, info, false)
        }
        record.stop(); record.release(); echo?.release(); encoder.stop(); encoder.release()
    }

    private fun drain(encoder: MediaCodec, info: MediaCodec.BufferInfo, isVideo: Boolean) {
        while (true) {
            val index = encoder.dequeueOutputBuffer(info, if (isVideo) 10_000L else 0L)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(lock) {
                    if (isVideo) { videoFormat = encoder.outputFormat } else { audioFormat = encoder.outputFormat }
                }
                continue
            }
            if (index < 0) return
            val buffer = encoder.getOutputBuffer(index)!!
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) write(isVideo, buffer, info)
            encoder.releaseOutputBuffer(index, false)
        }
    }

    private fun write(isVideo: Boolean, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        synchronized(lock) {
        if (audioFormat == null || (video && videoFormat == null)) return@synchronized
        if (isVideo && videoBase < 0) videoBase = info.presentationTimeUs
        val time = if (isVideo) info.presentationTimeUs - videoBase else info.presentationTimeUs
        val boundary = if (video) isVideo && info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 else true
        if (muxer == null) {
            if (!boundary) return@synchronized
            startFile(time)
        } else if (boundary && time - segmentStart >= 2_000_000) {
            close()
            startFile(time)
        }
        val pts = time - segmentStart
        if (pts < 0) return@synchronized
        lastTime = maxOf(lastTime, time)
        val out = MediaCodec.BufferInfo().apply { set(info.offset, info.size, pts, info.flags) }
        muxer?.writeSampleData(if (isVideo) videoTrack else audioTrack, buffer, out)
    }
    }

    private fun startFile(time: Long) {
        val f = File(ctx.cacheDir, "seg_${System.nanoTime()}.mp4")
        val m = MediaMuxer(f.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        if (video) { videoTrack = m.addTrack(videoFormat!!); m.setOrientationHint(rotation) }
        audioTrack = m.addTrack(audioFormat!!)
        m.start()
        muxer = m; file = f; segmentStart = time
    }

    private fun close() {
        val m = muxer ?: return
        val ok = runCatching { m.stop() }.isSuccess
        runCatching { m.release() }
        muxer = null
        file?.let { if (ok) onSegment(it, (lastTime - segmentStart) / 1000) else it.delete() }
    }

    fun stop() {
        if (!running) return
        running = false
        camera?.close()
        threads.forEach { it.join(1500) }
        synchronized(lock) { close() }
        videoEncoder?.let { runCatching { it.stop() }; it.release() }
        encoderSurface?.release()
        camThread.quitSafely()
    }
}

/** Camera preview that records, uploading each segment in order. */
@Composable
fun Broadcaster(video: Boolean, collection: String, storageId: String, modifier: Modifier) {
    val ctx = LocalContext.current.applicationContext
    val queue = remember { Channel<File>(Channel.UNLIMITED) }
    val segmenter = remember { Segmenter(ctx, video) { file, _ -> queue.trySend(file) } }
    LaunchedEffect(Unit) {
        appScope.launch(Dispatchers.IO) {
            var seq = System.currentTimeMillis()
            for (f in queue) {
                runCatching {
                    val ref = store.reference.child("segments/$myId/$storageId/$seq.mp4")
                    ref.putFile(Uri.fromFile(f)).await()
                    db.document("$collection/segments/${myId}_$seq")
                        .set(mapOf("seq" to seq, "from" to myId, "url" to ref.downloadUrl.await().toString())).await()
                }
                f.delete()
                seq++
            }
        }
    }
    DisposableEffect(Unit) { onDispose { segmenter.stop(); queue.close() } }
    if (!video) {
        LaunchedEffect(Unit) { segmenter.start(null) }
        Box(modifier, Alignment.Center) { Icon(Icons.Filled.Mic, "Mic on", Modifier.size(64.dp)) }
    } else AndroidView({ c ->
        TextureView(c).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                var surface: Surface? = null
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    st.setDefaultBufferSize(640, 480)
                    surface = Surface(st)
                    runCatching { segmenter.start(surface) }.onFailure { ctx.toast(it.message) }
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { segmenter.stop(); surface?.release(); return true }
            }
        }
    }, modifier.aspectRatio(3f / 4f))
}

/** Joins incoming segments into one continuous playlist. */
@Composable
fun SegmentPlayer(segments: List<DocumentSnapshot>, modifier: Modifier) {
    val ctx = LocalContext.current
    val player = remember { ExoPlayer.Builder(ctx).build().apply { playWhenReady = true } }
    var last by remember { mutableLongStateOf(-1L) }
    DisposableEffect(Unit) { onDispose { player.release() } }
    LaunchedEffect(segments.map { it.id }) {
        val sorted = segments.sortedBy { it.n("seq") }
        if (last < 0 && sorted.size < 2) return@LaunchedEffect // small buffer before starting
        val fresh = if (last < 0) sorted.takeLast(2) else sorted.filter { it.n("seq") > last }
        if (fresh.isEmpty()) return@LaunchedEffect
        val ended = player.playbackState == Player.STATE_ENDED
        fresh.forEach { player.addMediaItem(MediaItem.fromUri(it.s("url"))); last = it.n("seq") }
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        else if (ended) player.seekTo(player.mediaItemCount - fresh.size, 0)
        while (player.mediaItemCount - player.currentMediaItemIndex > 5) player.seekToNextMediaItem() // catch up
        if (player.currentMediaItemIndex > 4) player.removeMediaItems(0, player.currentMediaItemIndex - 2)
        player.play()
    }
    Box(modifier, Alignment.Center) {
        PlayerSurface(player, Modifier.fillMaxSize(), false)
        if (last < 0) CircularProgressIndicator()
    }
}

@Composable
private fun KeepScreenOn() {
    val activity = LocalContext.current as android.app.Activity
    DisposableEffect(Unit) {
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
}

@Composable
private fun LiveChat(liveId: String, modifier: Modifier) {
    val rows = liveQuery(liveId) { db.collection("lives/$liveId/chat").orderBy("createdAt", Query.Direction.DESCENDING).limit(60) }
    var text by remember { mutableStateOf("") }
    Column(modifier) {
        LazyColumn(Modifier.weight(1f).padding(horizontal = 12.dp), reverseLayout = true) {
            items(rows, key = { it.id }) { Text("${it.s("name")}: ${it.s("text")}", Modifier.padding(2.dp)) }
        }
        OutlinedTextField(text, { text = it.take(300) }, Modifier.fillMaxWidth().padding(8.dp), placeholder = { Text("Live chat") }, singleLine = true,
            trailingIcon = {
                IconButton({
                    if (text.isNotBlank()) db.collection("lives/$liveId/chat").add(mapOf("uid" to myId, "name" to myName,
                        "text" to text.trim(), "createdAt" to FieldValue.serverTimestamp()))
                    text = ""
                }) { Icon(Icons.AutoMirrored.Filled.Send, "Send") }
            })
    }
}

@Composable
fun GoLiveScreen(back: () -> Unit) {
    val ctx = LocalContext.current
    var title by remember { mutableStateOf("") }
    var membersOnly by remember { mutableStateOf(false) }
    var liveId by remember { mutableStateOf<String?>(null) }
    val start = withPermission(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO) {
        ctx.job {
            val ref = db.collection("lives").document()
            ref.set(mapOf("hostId" to myId, "hostName" to myName, "title" to title.trim(), "active" to true,
                "visibility" to if (membersOnly) "members" else "public", "createdAt" to FieldValue.serverTimestamp())).await()
            liveId = ref.id
        }
    }
    val id = liveId
    DisposableEffect(id) { onDispose { if (id != null) db.document("lives/$id").update("active", false) } }
    Screen(if (id == null) "Go live" else "● You are live", back) {
        if (id == null) Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(title, { title = it.take(100) }, Modifier.fillMaxWidth(), label = { Text("Stream title") })
            SwitchRow("Members only", membersOnly) { membersOnly = it }
            GradientButton("Go live", enabled = title.isNotBlank(), onClick = start)
        } else {
            KeepScreenOn()
            Box(Modifier.fillMaxWidth().height(360.dp), Alignment.Center) { Broadcaster(true, "lives/$id", id, Modifier.fillMaxHeight()) }
            LiveChat(id, Modifier.weight(1f))
        }
    }
}

@Composable
fun LiveScreen(id: String, back: () -> Unit) {
    val live = liveDoc("lives/$id")
    val segments = liveQuery(id) { db.collection("lives/$id/segments").orderBy("seq", Query.Direction.DESCENDING).limit(8) }
    Screen(live?.s("title") ?: "Live", back) {
        KeepScreenOn()
        if (live?.b("active") == false) Text("This live stream has ended.", Modifier.padding(16.dp))
        else SegmentPlayer(segments, Modifier.fillMaxWidth().height(380.dp))
        LiveChat(id, Modifier.weight(1f))
    }
}

@Composable
fun CallScreen(id: String, back: () -> Unit) {
    val call = liveDoc("calls/$id")
    val segments = liveQuery(id) { db.collection("calls/$id/segments").orderBy("seq", Query.Direction.DESCENDING).limit(20) }
    var granted by remember { mutableStateOf(false) }
    val state = call?.s("state").orEmpty()
    val video = call?.b("video") == true
    val caller = call?.s("caller") == myId
    val perms = if (video) arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO) else arrayOf(Manifest.permission.RECORD_AUDIO)
    val permit = withPermission(*perms) {
        granted = true
        if (!caller) db.document("calls/$id").update("state", "active")
    }
    fun end() { db.document("calls/$id").update("state", "ended"); back() }
    LaunchedEffect(caller, call != null) { if (call != null && caller) permit() }
    LaunchedEffect(state) { if (state == "ended") back() }
    BackHandler { end() }
    Screen(if (state == "active") "In call" else if (caller) "Calling…" else "${call?.s("callerName") ?: ""} is calling", ::end) {
        KeepScreenOn()
        if (state == "active" && granted) {
            SegmentPlayer(segments.filter { it.s("from") != myId }, Modifier.weight(1f).fillMaxWidth())
            Broadcaster(video, "calls/$id", id, Modifier.height(180.dp).align(Alignment.End).padding(8.dp))
            Text("Video is sent in short pieces, so replies arrive about 6 seconds later. Use earphones to avoid echo.",
                Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
        } else Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) { CircularProgressIndicator() }
        Row(Modifier.fillMaxWidth().padding(20.dp), Arrangement.SpaceEvenly) {
            if (!caller && !granted) FloatingActionButton(permit, containerColor = Color(0xFF22C55E)) { Icon(Icons.Filled.Call, "Accept") }
            FloatingActionButton(::end, containerColor = Color.Red) { Icon(Icons.Filled.CallEnd, "End", tint = Color.White) }
        }
    }
}
