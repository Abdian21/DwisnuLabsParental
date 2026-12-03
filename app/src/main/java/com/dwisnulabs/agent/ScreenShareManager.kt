package com.dwisnulabs.agent

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import com.google.firebase.database.ChildEventListener
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.ValueEventListener
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.Executors

/**
 * Berbagi layar live (screen sharing) via WebRTC.
 * Sinyal offer/answer/ICE lewat Firebase Realtime Database.
 * Penonton membuka halaman /live di Worker Cloudflare.
 */
object ScreenShareManager {
    private const val TAG = "ScreenShare"
    const val REQUEST_CODE_SCREEN_SHARE = 4201
    const val WORKER_BASE_URL = "https://dwisnulabs-parental-bot.abdianrabbani1.workers.dev"

    // Token izin MediaProjection, didapat sekali lewat dialog sistem di HP anak.
    var projectionResultCode: Int = Activity.RESULT_CANCELED
    var projectionData: Intent? = null

    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var capturer: VideoCapturer? = null
    private var videoSource: VideoSource? = null
    private var eglBase: EglBase? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var answerListener: ValueEventListener? = null
    private var candidateListener: ChildEventListener? = null
    private var db: FirebaseDatabase? = null

    @Volatile
    var isSharing: Boolean = false
        private set

    private var currentDeviceId: String? = null

    /** Dipanggil FirebaseDeviceManager saat perintah LIVE_START masuk. */
    fun requestSharing(context: Context, deviceId: String) {
        if (isSharing) return
        currentDeviceId = deviceId
        if (projectionData != null && projectionResultCode == Activity.RESULT_OK) {
            startSession(context.applicationContext, deviceId)
        } else {
            // Minta izin rekam layar dulu. Dialog sistem muncul di HP anak.
            val intent = Intent(context, ScreenShareActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra("deviceId", deviceId)
            }
            context.startActivity(intent)
        }
    }

    /** Dipanggil ScreenShareActivity setelah dialog izin dijawab. */
    fun onProjectionGranted(context: Context, deviceId: String, resultCode: Int, data: Intent?) {
        projectionResultCode = resultCode
        projectionData = data
        if (resultCode == Activity.RESULT_OK && data != null) {
            startSession(context.applicationContext, deviceId)
        } else {
            Log.w(TAG, "Izin berbagi layar ditolak")
            TelegramBotClient.sendMessage(
                TelegramConfig.PARENT_CHAT_ID,
                "Berbagi layar dibatalkan di HP anak (izin rekam layar tidak diberikan)."
            )
        }
    }

    fun stopSharing(context: Context, deviceId: String) {
        executor.execute {
            try {
                val id = deviceId.ifEmpty { currentDeviceId ?: "" }
                if (id.isNotEmpty() && db != null) {
                    answerListener?.let { db!!.getReference("live/$id/answer").removeEventListener(it) }
                    candidateListener?.let { db!!.getReference("live/$id/candidates/viewer").removeEventListener(it) }
                    db!!.getReference("live/$id").removeValue()
                }
                answerListener = null
                candidateListener = null
                runCatching { capturer?.stopCapture() }
                runCatching { capturer?.dispose() }
                runCatching { videoSource?.dispose() }
                runCatching { peerConnection?.close() }
                runCatching { peerConnection?.dispose() }
                runCatching { factory?.dispose() }
                runCatching { eglBase?.release() }
                capturer = null
                videoSource = null
                peerConnection = null
                factory = null
                eglBase = null
                isSharing = false
                Log.i(TAG, "Berbagi layar berhenti")
            } catch (e: Exception) {
                Log.e(TAG, "stopSharing gagal", e)
            }
        }
    }

    private fun startSession(context: Context, deviceId: String) {
        if (isSharing) return
        val data = projectionData ?: return
        executor.execute {
            try {
                val database = FirebaseDatabase.getInstance()
                db = database
                // Bersihkan sesi lama bila ada.
                database.getReference("live/$deviceId").removeValue()

                val egl = EglBase.create()
                eglBase = egl
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context)
                        .createInitializationOptions()
                )
                val f = PeerConnectionFactory.builder()
                    .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
                    .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
                    .createPeerConnectionFactory()
                factory = f

                val iceServers = listOf(
                    PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
                )
                val rtcConfig = PeerConnection.RTCConfiguration(iceServers)
                val pc = f.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                    override fun onIceCandidate(candidate: IceCandidate) {
                        val map = mapOf(
                            "sdp" to candidate.sdp,
                            "sdpMLineIndex" to candidate.sdpMLineIndex,
                            "sdpMid" to (candidate.sdpMid ?: "")
                        )
                        database.getReference("live/$deviceId/candidates/agent").push().setValue(map)
                    }

                    override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}
                    override fun onSignalingChange(state: PeerConnection.SignalingState) {}
                    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                        Log.i(TAG, "ICE state: $state")
                    }
                    override fun onIceConnectionReceivingChange(receiving: Boolean) {}
                    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
                    override fun onAddStream(stream: MediaStream) {}
                    override fun onRemoveStream(stream: MediaStream) {}
                    override fun onDataChannel(dc: org.webrtc.DataChannel) {}
                    override fun onRenegotiationNeeded() {}
                    override fun onAddTrack(receiver: RtpReceiver, streams: Array<MediaStream>) {}
                }) ?: return@execute
                peerConnection = pc

                // Tangkap layar lewat MediaProjection.
                val cap = ScreenCapturerAndroid(data, object : android.media.projection.MediaProjection.Callback() {})
                capturer = cap
                val source = f.createVideoSource(cap.isScreencast)
                videoSource = source
                val helper = SurfaceTextureHelper.create("ScreenCaptureThread", egl.eglBaseContext)
                cap.initialize(helper, context, source.capturerObserver)
                val metrics = DisplayMetrics()
                val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getMetrics(metrics)
                cap.startCapture(metrics.widthPixels, metrics.heightPixels, 30)
                val track: VideoTrack = f.createVideoTrack("screen-video", source)
                pc.addTrack(track, listOf("screen-stream"))

                // Buat offer dan kirim ke Firebase.
                pc.createOffer(object : SdpObserver {
                    override fun onCreateSuccess(desc: SessionDescription) {
                        pc.setLocalDescription(object : SdpObserver {
                            override fun onCreateSuccess(d: SessionDescription) {}
                            override fun onSetSuccess() {}
                            override fun onCreateFailure(error: String) {}
                            override fun onSetFailure(error: String) {}
                        }, desc)
                        val offer = mapOf("type" to desc.type.canonicalForm(), "sdp" to desc.description)
                        database.getReference("live/$deviceId/offer").setValue(offer)
                    }

                    override fun onSetSuccess() {}
                    override fun onCreateFailure(error: String) {
                        Log.e(TAG, "createOffer gagal: $error")
                    }
                    override fun onSetFailure(error: String) {}
                }, MediaConstraints())

                listenForAnswer(database, deviceId, pc)
                listenForViewerCandidates(database, deviceId, pc)
                isSharing = true
                mainHandler.post {
                    TelegramBotClient.sendMessage(
                        TelegramConfig.PARENT_CHAT_ID,
                        "Berbagi layar dimulai. Buka tautan ini untuk menonton live:\n$WORKER_BASE_URL/live?device=$deviceId"
                    )
                }
                Log.i(TAG, "Sesi berbagi layar dimulai untuk $deviceId")
            } catch (e: Exception) {
                Log.e(TAG, "startSession gagal", e)
                isSharing = false
            }
        }
    }

    private fun listenForAnswer(database: FirebaseDatabase, deviceId: String, pc: PeerConnection) {
        val ref = database.getReference("live/$deviceId/answer")
        val listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val sdp = snapshot.child("sdp").getValue(String::class.java) ?: return
                if (sdp.isBlank()) return
                val desc = SessionDescription(SessionDescription.Type.ANSWER, sdp)
                pc.setRemoteDescription(object : SdpObserver {
                    override fun onCreateSuccess(d: SessionDescription) {}
                    override fun onSetSuccess() {
                        Log.i(TAG, "Remote answer dipasang")
                    }
                    override fun onCreateFailure(error: String) {}
                    override fun onSetFailure(error: String) {
                        Log.e(TAG, "setRemoteDescription gagal: $error")
                    }
                }, desc)
            }

            override fun onCancelled(error: DatabaseError) {}
        }
        answerListener = listener
        ref.addValueEventListener(listener)
    }

    private fun listenForViewerCandidates(database: FirebaseDatabase, deviceId: String, pc: PeerConnection) {
        val ref = database.getReference("live/$deviceId/candidates/viewer")
        val listener = object : ChildEventListener {
            override fun onChildAdded(snapshot: DataSnapshot, previousChildName: String?) {
                val sdp = snapshot.child("sdp").getValue(String::class.java) ?: return
                val mid = snapshot.child("sdpMid").getValue(String::class.java) ?: ""
                val idx = snapshot.child("sdpMLineIndex").getValue(Int::class.java) ?: 0
                pc.addIceCandidate(IceCandidate(mid, idx, sdp))
            }

            override fun onChildChanged(snapshot: DataSnapshot, previousChildName: String?) {}
            override fun onChildRemoved(snapshot: DataSnapshot) {}
            override fun onChildMoved(snapshot: DataSnapshot, previousChildName: String?) {}
            override fun onCancelled(error: DatabaseError) {}
        }
        candidateListener = listener
        ref.addChildEventListener(listener)
    }
}
