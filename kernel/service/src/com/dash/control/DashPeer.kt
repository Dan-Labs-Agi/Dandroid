package com.dash.control

import android.content.*
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.AudioAttributes
import android.media.projection.MediaProjection
import android.os.*
import android.util.Log
import com.dash.agent.Action
import com.dash.agent.Plan
import com.dash.agent.safety.CloudGate.Sensitivity
import kotlinx.coroutines.*
import org.webrtc.audio.JavaAudioDeviceModule
import org.json.JSONObject
import org.webrtc.*
import org.webrtc.PeerConnection.*
import org.webrtc.RtpTransceiver.RtpTransceiverDirection.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

internal open class PeerEvents : Observer {
    val gathered = CompletableDeferred<Unit>()
    override fun onIceGatheringChange(state: IceGatheringState) {
        if (state == IceGatheringState.COMPLETE) gathered.complete(Unit)
    }
    override fun onIceConnectionChange(state: IceConnectionState) {}
    override fun onIceConnectionReceivingChange(value: Boolean) {}
    override fun onIceCandidate(candidate: IceCandidate) {}
    override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}
    override fun onSignalingChange(state: SignalingState) {}
    override fun onAddStream(stream: MediaStream) {}
    override fun onRemoveStream(stream: MediaStream) {}
    override fun onDataChannel(channel: DataChannel) {}
    override fun onRenegotiationNeeded() {}
}

internal class Description : SdpObserver {
    private val result = CompletableDeferred<SessionDescription?>()
    override fun onCreateSuccess(value: SessionDescription) { result.complete(value) }
    override fun onSetSuccess() { result.complete(null) }
    override fun onCreateFailure(message: String) { result.completeExceptionally(IllegalStateException()) }
    override fun onSetFailure(message: String) = onCreateFailure(message)
    suspend fun await() = withTimeout(10_000) { result.await() }
}

/** Screen capture for every [LiveModel], plus the WebRTC connection and microphone for those that use it. */
internal class DashPeer(private val owner: DashForeground, provider: LiveProvider, override val task: String,
    private val permission: Intent, screen: Pair<Int, Int>) : LiveHost, AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Skydive-WebRTC") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(worker + SupervisorJob())
    override val context: Context get() = owner
    override val handshakeMs get() = owner.handshake
    private val voice = task.isEmpty()
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var video: VideoSource? = null
    private var track: VideoTrack? = null
    private var audio: AudioSource? = null
    private var mic: AudioTrack? = null
    private var texture: SurfaceTextureHelper? = null
    private var capture: ScreenCapturerAndroid? = null
    @Volatile private var channel: DataChannel? = null
    /** Our own channel, once the model has replaced it with one it opened. */
    private var replaced: DataChannel? = null
    private var opened = false
    @Volatile private var closed = false
    @Volatile private var live = false
    private val shot = AtomicReference<CompletableDeferred<ByteArray?>?>()
    private val model: LiveModel = provider.open(this)
    private var size = sizeFor(screen)
    private fun sizeFor(screen: Pair<Int, Int>) =
        if (model.streamsScreen) DashVideo.captureSize(screen.first, screen.second)
        else DashVideo.pictureSize(screen.first, screen.second)
    override fun finish(reason: String?, denied: Boolean, server: String?) {
        main.post { if (!closed) owner.end(reason, accessDenied = denied, serverReason = server) }
    }
    override fun send(message: String) {
        if (closed) return
        scope.launch {
            if (!closed && channel?.send(DataChannel.Buffer(ByteBuffer.wrap(message.toByteArray()), false)) != true)
                finish("Connection lost")
        }
    }

    override fun dispatch(method: String, params: JSONObject, done: (Boolean) -> Unit) = owner.dispatch(method, params, done)
    override suspend fun act(action: Action, note: String, button: String, seen: Picture?) = owner.act(action, note, button, seen)
    override suspend fun run(plan: Plan, seen: Picture?, stopped: () -> Boolean) = owner.run(plan, seen, stopped)
    override suspend fun settle() = owner.settle()
    fun interrupt() = model.interrupt()

    /** Checks the screen on both sides of the capture, in case it changed in between. */
    override suspend fun picture(): Look {
        if (!live || closed) return Look.Missed("not sharing")
        val before = owner.look()
        if (before.sensitivity == Sensitivity.SENSITIVE) return Look.Private
        val window = owner.generation
        if (window < 0) return Look.Missed("no window")
        if (before.sensitivity != Sensitivity.NOT_SENSITIVE) return Look.Missed("unreadable")
        val next = CompletableDeferred<ByteArray?>()
        shot.getAndSet(next)?.complete(null)
        // A still screen produces no frames, so ask for the current one.
        texture?.forceFrame() ?: return Look.Missed("no capture")
        val jpeg = withTimeoutOrNull(PICTURE_TIMEOUT_MS) { next.await() } ?: return Look.Missed("no frame")
        val (w, h) = size
        if (!withContext(Dispatchers.Main) { owner.frame(window, System.currentTimeMillis(), w, h) }) return Look.Missed("changed")
        val after = owner.look()
        return when {
            after.sensitivity == Sensitivity.SENSITIVE -> Look.Private
            after.sensitivity != Sensitivity.NOT_SENSITIVE -> Look.Missed("unreadable")
            owner.generation != window -> Look.Missed("changed")
            else -> Look.Shown(Picture(jpeg, window, after.elements))
        }
    }

    private val events = object : PeerEvents() {
        override fun onConnectionChange(state: PeerConnectionState) {
            if (state == PeerConnectionState.FAILED || state == PeerConnectionState.DISCONNECTED ||
                state == PeerConnectionState.CLOSED) finish("Connection lost")
        }
        // DEMO MOCK: a local model has no cloud voice, so the spoken reply is muted in mocked Offline.
        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {
            if (owner.mock) (receiver.track() as? AudioTrack)?.setEnabled(false)
        }
        override fun onDataChannel(channel: DataChannel) {
            if (!model.opensChannel || channel.label() != model.channelLabel) return
            scope.launch {
                if (closed || replaced != null) return@launch channel.dispose()
                replaced = this@DashPeer.channel
                this@DashPeer.channel = channel
                channel.registerObserver(Listener(channel))
                // It usually arrives already open, and then never reports a change.
                if (channel.state() == DataChannel.State.OPEN) ready()
            }
        }
    }
    private fun ready() {
        if (opened) return
        opened = true
        model.opened()
    }
    private inner class Listener(private val source: DataChannel) : DataChannel.Observer {
        override fun onBufferedAmountChange(previous: Long) {}
        override fun onStateChange() {
            scope.launch {
                if (closed || channel !== source) return@launch
                when (source.state()) {
                    DataChannel.State.OPEN -> {
                        // Give the model a moment to open its own, or the first messages go unanswered.
                        if (model.opensChannel && replaced == null) delay(CHANNEL_MS)
                        if (!closed) ready()
                    }
                    DataChannel.State.CLOSED -> finish("Channel closed")
                    else -> Unit
                }
            }
        }
        override fun onMessage(buffer: DataChannel.Buffer) {
            if ((buffer.binary && model.textOnly) || buffer.data.remaining() > 65536) return finish("Invalid message")
            model.receive(Charsets.UTF_8.decode(buffer.data).toString())
        }
    }

    fun start() {
        scope.launch {
            var stage = "WebRTC"
            try {
                initialize(owner)
                val context = EglBase.create().also { egl = it }.eglBaseContext
                if (!model.usesWebRtc) {
                    stage = "Connection"
                    model.connect("")
                    return@launch
                }
                val encoder = DashVideo(context, { owner.generation }, { epoch, stamp, w, h ->
                    if (live && !closed) main.post {
                        if (!closed && owner.frame(epoch, stamp, w, h)) model.frame(JSONObject()
                            .put("input_window", epoch).put("frame_id", stamp).put("input_video_capture_ntp_ms", stamp)
                            .put("width", w).put("height", h))
                    }
                }, { finish("Video encoding failed") })
                if (model.streamsScreen) {
                    stage = "H.264"
                    check(encoder.supportedCodecs.isNotEmpty())
                }
                val builder = PeerConnectionFactory.builder().setVideoEncoderFactory(encoder)
                    .setVideoDecoderFactory(HardwareVideoDecoderFactory(context))
                val device = if (voice) JavaAudioDeviceModule.builder(owner.applicationContext).apply {
                    // Without this, replies would play through the earpiece.
                    if (model.speaks) setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                }.createAudioDeviceModule() else null
                val f = try {
                    if (device != null) builder.setAudioDeviceModule(device)
                    builder.createPeerConnectionFactory()
                } finally {
                    device?.release()
                }
                factory = f
                val peer = checkNotNull(f.createPeerConnection(RTCConfiguration(emptyList()).apply {
                    sdpSemantics = SdpSemantics.UNIFIED_PLAN
                    bundlePolicy = BundlePolicy.MAXBUNDLE
                    tcpCandidatePolicy = TcpCandidatePolicy.DISABLED
                }, events))
                pc = peer
                peer.setAudioPlayout(false)
                peer.setAudioRecording(false)
                if (voice) {
                    val source = f.createAudioSource(MediaConstraints()).also { audio = it }
                    mic = f.createAudioTrack("mic", source).apply { setEnabled(false) }
                    peer.addTransceiver(mic, RtpTransceiver.RtpTransceiverInit(SEND_RECV))
                } else peer.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                    RtpTransceiver.RtpTransceiverInit(if (model.speaks) RECV_ONLY else SEND_ONLY))
                if (model.streamsScreen) {
                    val source = f.createVideoSource(true).also { video = it }
                    source.adaptOutputFormat(size.first, size.second, DashVideo.MAX_FPS)
                    track = f.createVideoTrack("screen", source)
                    val sender = peer.addTransceiver(track, RtpTransceiver.RtpTransceiverInit(SEND_ONLY)).sender
                    DashVideo.configure(sender)
                } else peer.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                    RtpTransceiver.RtpTransceiverInit(RECV_ONLY))
                channel = peer.createDataChannel(model.channelLabel, model.channelInit())
                channel!!.let { it.registerObserver(Listener(it)) }
                stage = "Offer"
                val offer = Description().also { peer.createOffer(it, MediaConstraints()) }.await()!!
                Description().also { peer.setLocalDescription(it, offer) }.await()
                withTimeout(5000) { events.gathered.await() }
                val sdp = peer.localDescription.description
                if (model.streamsScreen) check(sdp.contains("H264/"))
                if (closed) return@launch
                stage = "Sign-in or signaling"
                val answer = model.connect(sdp)
                if (closed) return@launch
                stage = "Answer"
                Description().also { peer.setRemoteDescription(it,
                    SessionDescription(SessionDescription.Type.ANSWER, answer)) }.await()
            } catch (e: LiveError) {
                finish(e.message, e.denied)
            } catch (e: Exception) {
                Log.w("Dash", "$stage failed: " + e.javaClass.simpleName)
                finish("$stage failed")
            }
        }
    }

    // Serialize with activation and shutdown. Resize the existing projection
    // rather than consuming the single-use screen sharing grant again.
    fun resize(screen: Pair<Int, Int>) {
        val next = sizeFor(screen)
        scope.launch {
            if (closed || next == size) return@launch
            size = next
            try {
                video?.adaptOutputFormat(next.first, next.second, DashVideo.MAX_FPS)
                capture?.changeCaptureFormat(next.first, next.second, DashVideo.MAX_FPS)
            } catch (_: Exception) { finish("Screen resize failed") }
        }
    }

    override fun activate() {
        if (closed) return
        scope.launch {
            try {
                if (closed) return@launch
                val capturer = ScreenCapturerAndroid(permission, object : MediaProjection.Callback() {
                    // Android may end screen sharing when the phone locks; say why instead of a bare stop.
                    override fun onStop() = finish(if (owner.paused) "Screen sharing ended while the phone was locked" else null)
                    override fun onCapturedContentResize(width: Int, height: Int) {
                        main.post { if (!closed) owner.observe() }
                    }
                })
                val helper = SurfaceTextureHelper.create("Skydive-screen", egl!!.eglBaseContext)
                texture = helper
                val sink = video?.capturerObserver
                capturer.initialize(helper, owner, object : CapturerObserver {
                    override fun onCapturerStarted(success: Boolean) { sink?.onCapturerStarted(success) }
                    override fun onCapturerStopped() { sink?.onCapturerStopped() }
                    override fun onFrameCaptured(frame: VideoFrame) {
                        if (!live || closed || owner.generation < 0) return
                        sink?.onFrameCaptured(frame)
                        shot.getAndSet(null)?.complete(runCatching { jpeg(frame) }.getOrNull())
                    }
                })
                capture = capturer
                live = true
                capturer.startCapture(size.first, size.second, DashVideo.MAX_FPS)
                if (voice && model.usesWebRtc && !closed) {
                    if (model.speaks) pc!!.setAudioPlayout(true)
                    pc!!.setAudioRecording(true)
                    mic!!.setEnabled(true)
                }
                main.post {
                    if (closed) return@post
                    owner.connected(voice)
                    model.started()
                }
            } catch (_: Exception) { finish("Screen capture failed") }
        }
    }

    override fun close() {
        closed = true
        live = false
        val goodbye = model.goodbye()
        model.close()
        shot.getAndSet(null)?.complete(null)
        scope.launch {
            mic?.setEnabled(false)
            pc?.setAudioRecording(false)
            if (goodbye != null && channel?.state() == DataChannel.State.OPEN) {
                channel?.send(DataChannel.Buffer(ByteBuffer.wrap(goodbye.toByteArray()), false))
                delay(GOODBYE_MS)
            }
            runCatching { capture?.stopCapture() }
            capture?.dispose()
            channel?.unregisterObserver()
            channel?.dispose()
            channel = null
            replaced?.unregisterObserver()
            replaced?.dispose()
            pc?.dispose()
            track?.dispose()
            mic?.dispose()
            audio?.dispose()
            video?.dispose()
            texture?.dispose()
            factory?.dispose()
            egl?.release()
            worker.close()
        }
    }

    /** Null when the frame is from before a rotation. */
    private fun jpeg(frame: VideoFrame): ByteArray? {
        val image = frame.buffer.toI420() ?: return null
        try {
            val w = image.width
            val h = image.height
            if (w to h != size) return null
            val yuv = YuvImage(nv21(image), ImageFormat.NV21, w, h, null)
            // Small steps, so a busy screen loses no more detail than it must.
            for (quality in 85 downTo 15 step 7) {
                val out = ByteArrayOutputStream()
                if (yuv.compressToJpeg(Rect(0, 0, w, h), quality, out) && out.size() <= GeminiProtocol.MAX_JPEG)
                    return out.toByteArray()
            }
            return null
        } finally { image.release() }
    }

    companion object {
        private const val PICTURE_TIMEOUT_MS = 1_500L
        private const val GOODBYE_MS = 150L
        private const val CHANNEL_MS = 2_000L

        /** Android's JPEG encoder wants the planes packed, with V and U interleaved. */
        internal fun nv21(image: VideoFrame.I420Buffer): ByteArray {
            val w = image.width
            val h = image.height
            val out = ByteArray(w * h + 2 * ((w + 1) / 2) * ((h + 1) / 2))
            val y = image.dataY
            for (row in 0 until h) {
                y.position(row * image.strideY)
                y.get(out, row * w, w)
            }
            var at = w * h
            val u = image.dataU
            val v = image.dataV
            for (row in 0 until (h + 1) / 2) for (column in 0 until (w + 1) / 2) {
                out[at++] = v.get(row * image.strideV + column)
                out[at++] = u.get(row * image.strideU + column)
            }
            return out
        }

        private var initialized = false
        @Synchronized private fun initialize(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setEnableInternalTracer(false).createInitializationOptions())
            initialized = true
        }
    }
}
