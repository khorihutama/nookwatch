package id.nookwatch.camera.rtc

import android.content.Context
import id.nookwatch.camera.core.Candidate
import id.nookwatch.camera.core.IceServerSpec
import id.nookwatch.camera.core.Messages
import id.nookwatch.camera.core.Profile
import id.nookwatch.camera.core.Protocol
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.ScheduledExecutorService

/**
 * WebRTC side of the camera. One capture session (camera + microphone,
 * opened once) feeds up to two send-only PeerConnections, one per viewer.
 *
 * Privacy rule: [startCapture] builds everything (factory, audio device
 * module, camera capturer, encoder) and [stopCapture] tears all of it down,
 * so between sessions no camera, microphone, encoder or PeerConnection
 * exists in the process.
 *
 * Every public method runs on [executor]; WebRTC callbacks are posted back
 * to it.
 */
class RtcEngine(
    context: Context,
    private val executor: ScheduledExecutorService,
    private val sink: Sink,
) {
    interface Sink {
        fun send(text: String)
        fun peerFailed(viewerId: String)
        fun captureFailed(reason: String)
        fun pathChanged(viewerId: String, path: String)
    }

    private class Session(
        val egl: EglBase,
        val adm: JavaAudioDeviceModule,
        val factory: PeerConnectionFactory,
        val textures: SurfaceTextureHelper,
        val capturer: CameraVideoCapturer,
        val videoSource: VideoSource,
        val video: VideoTrack,
        val audioSource: AudioSource,
        val audio: AudioTrack,
        val ice: List<PeerConnection.IceServer>,
    )

    private class Peer(val pc: PeerConnection) {
        var remoteSet = false
        val pending = mutableListOf<IceCandidate>()
    }

    private val app = context.applicationContext
    private var session: Session? = null
    private val peers = HashMap<String, Peer>()
    private var maxBitrateBps = BITRATE_NORMAL
    private var preferredFacing: String = detectInitialFacing()
    private var switching = false

    @Volatile
    var facing: String = preferredFacing
        private set

    val canSwitchCamera: Boolean
        get() = runCatching {
            val enumerator = Camera2Enumerator(app)
            val names = enumerator.deviceNames
            names.any { enumerator.isBackFacing(it) } && names.any { enumerator.isFrontFacing(it) }
        }.getOrDefault(false)

    val capturing: Boolean get() = session != null
    val peerCount: Int get() = peers.size

    init {
        initOnce(app)
    }

    private fun detectInitialFacing(): String = runCatching {
        val enumerator = Camera2Enumerator(app)
        val names = enumerator.deviceNames
        when {
            names.any { enumerator.isBackFacing(it) } -> Protocol.FACING_BACK
            names.any { enumerator.isFrontFacing(it) } -> Protocol.FACING_FRONT
            else -> Protocol.FACING_BACK
        }
    }.getOrDefault(Protocol.FACING_BACK)

    /** Opens the camera and microphone. Called only when the first viewer starts watching. */
    fun startCapture(profile: Profile, ice: List<IceServerSpec>) {
        if (session != null) return
        val enumerator = Camera2Enumerator(app)
        val names = enumerator.deviceNames
        val name = if (preferredFacing == Protocol.FACING_FRONT) {
            names.firstOrNull { enumerator.isFrontFacing(it) }
                ?: names.firstOrNull { enumerator.isBackFacing(it) }
                ?: names.firstOrNull()
        } else {
            names.firstOrNull { enumerator.isBackFacing(it) }
                ?: names.firstOrNull { enumerator.isFrontFacing(it) }
                ?: names.firstOrNull()
        }
        if (name == null) {
            sink.captureFailed("no_camera")
            return
        }
        val actualFacing = if (enumerator.isFrontFacing(name)) Protocol.FACING_FRONT else Protocol.FACING_BACK
        facing = actualFacing
        preferredFacing = actualFacing
        val egl = EglBase.create()
        val adm = JavaAudioDeviceModule.builder(app)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()
        val factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        val capturer = enumerator.createCapturer(name, object : CameraVideoCapturer.CameraEventsHandler {
            override fun onCameraError(error: String?) = post { sink.captureFailed("camera_error") }
            override fun onCameraDisconnected() = post { sink.captureFailed("camera_disconnected") }
            override fun onCameraFreezed(error: String?) = Unit
            override fun onCameraOpening(cameraName: String?) = Unit
            override fun onFirstFrameAvailable() = Unit
            override fun onCameraClosed() = Unit
        })
        val textures = SurfaceTextureHelper.create("nw-capture", egl.eglBaseContext)
        val videoSource = factory.createVideoSource(false)
        capturer.initialize(textures, app, videoSource.capturerObserver)
        capturer.startCapture(profile.width, profile.height, profile.fps)
        val video = factory.createVideoTrack("nw-video", videoSource)
        val audioSource = factory.createAudioSource(MediaConstraints())
        val audio = factory.createAudioTrack("nw-audio", audioSource)
        maxBitrateBps = bitrateFor(profile)
        session = Session(egl, adm, factory, textures, capturer, videoSource, video, audioSource, audio, ice.map(::toIceServer))
    }

    /**
     * Switches between front and back camera lenses. Safe on single-camera
     * devices and while in standby (sets the preferred lens for the next stream).
     * Runs on [executor] and invokes [onDone] on [executor].
     */
    fun switchCamera(onDone: (facing: String, switched: Boolean) -> Unit) {
        val enumerator = runCatching { Camera2Enumerator(app) }.getOrNull()
        if (enumerator == null) {
            onDone(facing, false)
            return
        }
        val names = enumerator.deviceNames
        val backName = names.firstOrNull { enumerator.isBackFacing(it) }
        val frontName = names.firstOrNull { enumerator.isFrontFacing(it) }
        if (backName == null || frontName == null) {
            onDone(facing, false)
            return
        }
        val targetFacing = if (facing == Protocol.FACING_BACK) Protocol.FACING_FRONT else Protocol.FACING_BACK
        val targetName = if (targetFacing == Protocol.FACING_FRONT) frontName else backName

        val s = session
        if (s == null) {
            preferredFacing = targetFacing
            facing = targetFacing
            onDone(facing, true)
            return
        }
        if (switching) {
            onDone(facing, false)
            return
        }
        switching = true
        val handler = object : CameraVideoCapturer.CameraSwitchHandler {
            override fun onCameraSwitchDone(isFrontCamera: Boolean) = post {
                switching = false
                val next = if (isFrontCamera) Protocol.FACING_FRONT else Protocol.FACING_BACK
                facing = next
                preferredFacing = next
                onDone(next, true)
            }

            override fun onCameraSwitchError(errorDescription: String?) = post {
                switching = false
                onDone(facing, false)
            }
        }
        runCatching { s.capturer.switchCamera(handler, targetName) }.onFailure {
            switching = false
            onDone(facing, false)
        }
    }

    /** Closes every PeerConnection and releases camera, microphone and encoder. */
    fun stopCapture() {
        switching = false
        peers.keys.toList().forEach(::closePeer)
        val s = session ?: return
        session = null
        try {
            s.capturer.stopCapture()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        s.capturer.dispose()
        s.textures.dispose()
        s.video.dispose()
        s.audio.dispose()
        s.videoSource.dispose()
        s.audioSource.dispose()
        s.factory.dispose()
        s.adm.release()
        s.egl.release()
    }

    fun changeProfile(profile: Profile) {
        val s = session ?: return
        s.capturer.changeCaptureFormat(profile.width, profile.height, profile.fps)
        maxBitrateBps = bitrateFor(profile)
        peers.values.forEach { applyBitrate(it.pc) }
    }

    /** Creates the viewer's send-only PeerConnection and sends the offer. */
    fun openPeer(viewerId: String) {
        val s = session ?: return
        closePeer(viewerId)
        val config = PeerConnection.RTCConfiguration(s.ice).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            // No TCP candidates: they would open passive listening sockets.
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        val pc = s.factory.createPeerConnection(config, observer(viewerId))
        if (pc == null) {
            sink.peerFailed(viewerId)
            return
        }
        val init = { RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("nw")) }
        pc.addTransceiver(s.video, init())
        pc.addTransceiver(s.audio, init())
        applyBitrate(pc)
        peers[viewerId] = Peer(pc)
        pc.createOffer(object : SdpAdapter() {
            override fun onCreateSuccess(sdp: SessionDescription) = post {
                val p = peers[viewerId] ?: return@post
                p.pc.setLocalDescription(object : SdpAdapter() {
                    override fun onSetSuccess() = post {
                        if (peers[viewerId] != null) sink.send(Messages.offer(viewerId, sdp.description))
                    }
                    override fun onSetFailure(error: String?) = post { sink.peerFailed(viewerId) }
                }, sdp)
            }
            override fun onCreateFailure(error: String?) = post { sink.peerFailed(viewerId) }
        }, MediaConstraints())
    }

    fun closePeer(viewerId: String) {
        peers.remove(viewerId)?.pc?.dispose()
    }

    fun onAnswer(viewerId: String, sdp: String) {
        val p = peers[viewerId] ?: return
        p.pc.setRemoteDescription(object : SdpAdapter() {
            override fun onSetSuccess() = post {
                val peer = peers[viewerId] ?: return@post
                peer.remoteSet = true
                peer.pending.forEach { peer.pc.addIceCandidate(it) }
                peer.pending.clear()
            }
            override fun onSetFailure(error: String?) = post { sink.peerFailed(viewerId) }
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    fun onRemoteCandidate(viewerId: String, c: Candidate) {
        val p = peers[viewerId] ?: return
        if (c.candidate.isEmpty()) return
        val ic = IceCandidate(c.sdpMid ?: "0", c.sdpMLineIndex ?: 0, c.candidate)
        if (p.remoteSet) p.pc.addIceCandidate(ic) else p.pending += ic
    }

    /** Reads the selected candidate pair and reports the media path. */
    fun pollPaths() {
        peers.forEach { (id, p) ->
            p.pc.getStats { report ->
                val stats = report.statsMap
                val pair = stats.values.firstOrNull {
                    it.type == "candidate-pair" && it.members["state"] == "succeeded" && it.members["nominated"] == true
                } ?: return@getStats
                val local = stats[pair.members["localCandidateId"] as? String] ?: return@getStats
                val path = when (local.members["candidateType"]) {
                    "host" -> "P2P"
                    "srflx", "prflx" -> "STUN"
                    "relay" -> "TURN"
                    else -> return@getStats
                }
                post { if (peers.containsKey(id)) sink.pathChanged(id, path) }
            }
        }
    }

    private fun observer(viewerId: String) = object : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) = post {
            if (peers.containsKey(viewerId)) {
                sink.send(Messages.ice(viewerId, Candidate(candidate.sdp, candidate.sdpMid, candidate.sdpMLineIndex)))
            }
        }

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) {
                post { if (peers.containsKey(viewerId)) sink.send(Messages.ice(viewerId, Candidate("", null, null))) }
            }
        }

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
            if (newState == PeerConnection.PeerConnectionState.FAILED) post { if (peers.containsKey(viewerId)) sink.peerFailed(viewerId) }
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onDataChannel(channel: DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) = Unit
    }

    private fun applyBitrate(pc: PeerConnection) {
        pc.senders.filter { it.track()?.kind() == "video" }.forEach { sender ->
            val params = sender.parameters
            params.encodings.forEach { it.maxBitrateBps = maxBitrateBps }
            sender.parameters = params
        }
    }

    private fun post(block: () -> Unit) {
        if (!executor.isShutdown) executor.execute(block)
    }

    private open class SdpAdapter : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) = Unit
        override fun onSetFailure(error: String?) = Unit
    }

    companion object {
        private const val BITRATE_NORMAL = 1_200_000
        private const val BITRATE_THROTTLED = 350_000

        @Volatile
        private var initialised = false

        private fun bitrateFor(p: Profile) = if (p == Profile.NORMAL) BITRATE_NORMAL else BITRATE_THROTTLED

        private fun initOnce(app: Context) {
            if (initialised) return
            synchronized(this) {
                if (initialised) return
                PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions())
                initialised = true
            }
        }

        private fun toIceServer(s: IceServerSpec): PeerConnection.IceServer {
            val b = PeerConnection.IceServer.builder(s.urls)
            s.username?.let { b.setUsername(it) }
            s.credential?.let { b.setPassword(it) }
            return b.createIceServer()
        }
    }
}
