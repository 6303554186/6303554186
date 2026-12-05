package com.kidguard.child.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.google.android.gms.tasks.Tasks
import com.google.firebase.database.*
import com.kidguard.child.KidGuardApplication
import org.webrtc.*
import com.google.gson.JsonParser
import com.kidguard.child.BuildConfig
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class WebRTCSignalingService : Service() {

    companion object {
        private const val NOTIFICATION_ID = 9005
        private const val STREAM_ID = "kidguard-stream"
        const val ACTION_START = "com.kidguard.child.START_WEBRTC"
        const val ACTION_STOP = "com.kidguard.child.STOP_WEBRTC"
        const val EXTRA_TYPE = "type"     // "camera" | "audio" | "screen"
        const val EXTRA_FACING = "facing" // "front" | "back"
    }

    private val db = FirebaseDatabase.getInstance(
        "https://kidguard-3b499-default-rtdb.asia-southeast1.firebasedatabase.app"
    ).reference
    private val executor = Executors.newSingleThreadExecutor()
    private val factoryInit = AtomicBoolean(false)

    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var capturer: VideoCapturer? = null
    private var texHelper: SurfaceTextureHelper? = null
    private var vSource: VideoSource? = null
    private var aSource: AudioSource? = null
    private var vTrack: VideoTrack? = null
    private var aTrack: AudioTrack? = null

    private var ansListener: ValueEventListener? = null
    private var candListener: ChildEventListener? = null
    private val iceQueue = mutableListOf<IceCandidate>()
    private var remoteSet = false
    private var settingRemote = false
    private var offerSent = false
    private var lastAnsSdp: String? = null

    private var code = ""
    private var mode = "camera"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        loadCode()
        ensureFactory()
    }

    private fun runOnExec(block: () -> Unit) {
        if (!executor.isShutdown && !executor.isTerminated) {
            try { executor.execute(block) } catch (_: Exception) {}
        }
    }

    private fun loadCode() {
        val raw = getSharedPreferences("kidguard_prefs", Context.MODE_PRIVATE).getString("pairing_code", null)
            ?: getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE).getString("flutter.pairing_code", null)
        code = raw?.trim()?.uppercase()?.replace(Regex("^(DEV_|CHILD_)"), "").orEmpty()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        loadCode()
        if (intent?.action == ACTION_STOP) {
            runOnExec { cleanup(true); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
            return START_NOT_STICKY
        }
        mode = intent?.getStringExtra(EXTRA_TYPE) ?: "camera"
        val facing = intent?.getStringExtra(EXTRA_FACING) ?: "back"
        startFg()
        if (code.isNotBlank()) runOnExec { beginStream(mode, facing) } else stopSelf()
        return START_STICKY
    }

    private fun startFg() {
        val channel = if (mode == "screen") KidGuardApplication.CHANNEL_MEDIA_PROJECTION else KidGuardApplication.CHANNEL_PROTECTION
        val title = when (mode) {
            "audio" -> "Audio Stream Active"
            "screen" -> "Screen Mirroring Active"
            else -> "Camera Stream Active"
        }
        val notif = NotificationCompat.Builder(this, channel)
            .setContentTitle(title)
            .setContentText("Connected with parent console")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fgsType = when (mode) {
                "screen" -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                "audio" -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            startForeground(NOTIFICATION_ID, notif, fgsType)
        } else startForeground(NOTIFICATION_ID, notif)
    }

    private fun ensureFactory() {
        if (factoryInit.compareAndSet(false, true)) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(this).setEnableInternalTracer(false).createInitializationOptions()
            )
        }
        if (factory == null) {
            factory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(null, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(null))
                .createPeerConnectionFactory()
        }
    }

    private fun beginStream(type: String, facing: String) {
        cleanup(false)
        ensureFactory()
        val path = "devices/$code/stream"
        val node = db.child(path)
        Tasks.whenAllComplete(listOf(
            node.child("offer").removeValue(), node.child("answer").removeValue(),
            node.child("childCandidates").removeValue(), node.child("parentCandidates").removeValue()
        )).addOnCompleteListener {
            runOnExec {
                if (factory == null) return@runOnExec
                node.child("status").setValue("active")
                node.child("mode").setValue(type)
                setupPeer(path)
                if (type == "audio" || type == "screen") setupAudio() else setupCameraAndAudio(facing)
                listenSignaling(path)
                sendOffer(path)
            }
        }
    }

    private fun setupPeer(path: String) {
        remoteSet = false; settingRemote = false; offerSent = false; lastAnsSdp = null
        synchronized(iceQueue) { iceQueue.clear() }
        val cfg = PeerConnection.RTCConfiguration(buildIceServersWithMetered()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            iceCandidatePoolSize = 2
        }
        pc = factory?.createPeerConnection(cfg, object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) {
                if (code.isBlank()) return
                db.child(path).child("childCandidates").push().setValue(mapOf(
                    "candidate" to c.sdp,
                    "sdpMid" to (c.sdpMid?.ifBlank { "0" } ?: "0"),
                    "sdpMLineIndex" to c.sdpMLineIndex,
                    "timestamp" to System.currentTimeMillis()
                ))
            }
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {
                if (s == PeerConnection.IceConnectionState.FAILED) db.child(path).child("status").setValue("disconnected")
                else if (s == PeerConnection.IceConnectionState.CONNECTED) db.child(path).child("status").setValue("active")
            }
            override fun onDataChannel(dc: DataChannel) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
            override fun onRemoveStream(s: MediaStream) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver, s: Array<out MediaStream>) {}
            override fun onAddStream(s: MediaStream) {}
        })
    }

    private fun buildIceServersWithMetered(): List<PeerConnection.IceServer> {
        val servers = mutableListOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
        )
        val apiKey = BuildConfig.METERED_API_KEY.trim()
        if (apiKey.isBlank()) return servers

        var connection: HttpURLConnection? = null
        try {
            val encodedApiKey = java.net.URLEncoder.encode(apiKey, Charsets.UTF_8.name())
            connection = URL(
                "https://kidguard-webrtc.metered.live/api/v1/turn/credentials?apiKey=$encodedApiKey"
            ).openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                val root = JsonParser.parseString(connection.inputStream.bufferedReader().use { it.readText() })
                if (root.isJsonArray) {
                    root.asJsonArray.forEach { element ->
                        if (!element.isJsonObject) return@forEach
                        val item = element.asJsonObject
                        val username = item.get("username")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                        val credential = item.get("credential")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                        val urlsElement = item.get("urls") ?: return@forEach
                        val urls = when {
                            urlsElement.isJsonArray -> urlsElement.asJsonArray.mapNotNull {
                                if (it.isJsonPrimitive && it.asJsonPrimitive.isString) it.asString else null
                            }
                            urlsElement.isJsonPrimitive && urlsElement.asJsonPrimitive.isString ->
                                listOf(urlsElement.asString)
                            else -> emptyList()
                        }
                        urls.filter { it.isNotBlank() }.forEach { url ->
                            val builder = PeerConnection.IceServer.builder(url)
                            if (username.isNotBlank()) builder.setUsername(username)
                            if (credential.isNotBlank()) builder.setPassword(credential)
                            servers.add(builder.createIceServer())
                        }
                    }
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("KidGuardWebRTC", "Metered TURN credential fetch failed; using STUN fallback", e)
        } finally {
            connection?.disconnect()
        }
        return servers
    }

    private fun setupAudio() {
        val f = factory ?: return; val p = pc ?: return
        aSource = f.createAudioSource(MediaConstraints())
        aTrack = f.createAudioTrack("AUDIO_TRACK_ID", aSource)
        p.addTrack(aTrack, listOf(STREAM_ID))
    }

    private fun setupCameraAndAudio(facing: String) {
        val f = factory ?: return; val p = pc ?: return
        setupAudio()
        texHelper = SurfaceTextureHelper.create("CaptureThread", null)
        val cap = createCapturer(facing) ?: return
        capturer = cap
        vSource = f.createVideoSource(false)
        cap.initialize(texHelper, applicationContext, vSource?.capturerObserver)
        cap.startCapture(1280, 720, 24)
        vTrack = f.createVideoTrack("VIDEO_TRACK_ID", vSource)
        p.addTrack(vTrack, listOf(STREAM_ID))
    }

    private fun createCapturer(facing: String): VideoCapturer? {
        val cam = Camera2Enumerator(this)
        for (name in cam.deviceNames) {
            if (facing.equals("front", true) && cam.isFrontFacing(name)) return cam.createCapturer(name, null)
            if (facing.equals("back", true) && cam.isBackFacing(name)) return cam.createCapturer(name, null)
        }
        return cam.deviceNames.firstOrNull()?.let { cam.createCapturer(it, null) }
    }

    private fun sendOffer(path: String) {
        if (offerSent) return; offerSent = true
        val p = pc ?: return
        p.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                if (sdp == null) return
                p.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        db.child(path).child("offer").setValue(mapOf(
                            "type" to sdp.type.canonicalForm(), "sdp" to sdp.description, "timestamp" to System.currentTimeMillis()
                        ))
                    }
                    override fun onSetFailure(e: String?) {}
                    override fun onCreateSuccess(s: SessionDescription?) {}
                    override fun onCreateFailure(e: String?) {}
                }, sdp)
            }
            override fun onCreateFailure(e: String?) {}
            override fun onSetSuccess() {}
            override fun onSetFailure(e: String?) {}
        }, MediaConstraints())
    }

    private fun listenSignaling(path: String) {
        detachListeners()
        ansListener = object : ValueEventListener {
            override fun onDataChange(snap: DataSnapshot) {
                val sdp = snap.child("sdp").getValue(String::class.java) ?: return
                if (sdp.isBlank() || sdp == lastAnsSdp || remoteSet || settingRemote) return
                if (pc?.signalingState() == PeerConnection.SignalingState.HAVE_LOCAL_OFFER) {
                    lastAnsSdp = sdp; settingRemote = true
                    pc?.setRemoteDescription(object : SdpObserver {
                        override fun onSetSuccess() { runOnExec { settingRemote = false; remoteSet = true; flushIce() } }
                        override fun onSetFailure(e: String?) { runOnExec { settingRemote = false } }
                        override fun onCreateSuccess(s: SessionDescription?) {}
                        override fun onCreateFailure(e: String?) { runOnExec { settingRemote = false } }
                    }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
                }
            }
            override fun onCancelled(e: DatabaseError) {}
        }
        db.child(path).child("answer").addValueEventListener(ansListener!!)

        candListener = object : ChildEventListener {
            override fun onChildAdded(snap: DataSnapshot, prev: String?) {
                val m = snap.value as? Map<*, *> ?: return
                val cand = m["candidate"] as? String ?: return
                val mid = m["sdpMid"]?.toString()?.ifBlank { "0" } ?: "0"
                val idx = (m["sdpMLineIndex"] as? Number)?.toInt() ?: 0
                val ice = IceCandidate(mid, idx, cand)
                runOnExec {
                    if (remoteSet && !settingRemote && pc != null) pc?.addIceCandidate(ice)
                    else synchronized(iceQueue) { iceQueue.add(ice) }
                }
            }
            override fun onChildChanged(s: DataSnapshot, p: String?) {}
            override fun onChildRemoved(s: DataSnapshot) {}
            override fun onChildMoved(s: DataSnapshot, p: String?) {}
            override fun onCancelled(e: DatabaseError) {}
        }
        db.child(path).child("parentCandidates").addChildEventListener(candListener!!)
    }

    private fun flushIce() {
        val p = pc ?: return
        synchronized(iceQueue) { iceQueue.forEach { p.addIceCandidate(it) }; iceQueue.clear() }
    }

    private fun detachListeners() {
        if (code.isNotBlank()) {
            val n = db.child("devices/$code/stream")
            ansListener?.let { n.child("answer").removeEventListener(it) }
            candListener?.let { n.child("parentCandidates").removeEventListener(it) }
        }
        ansListener = null; candListener = null
    }

    private fun cleanup(markStopped: Boolean) {
        detachListeners()
        remoteSet = false; settingRemote = false; offerSent = false; lastAnsSdp = null
        synchronized(iceQueue) { iceQueue.clear() }
        runCatching { capturer?.stopCapture() }; runCatching { capturer?.dispose() }; capturer = null
        runCatching { vTrack?.dispose() }; vTrack = null
        runCatching { aTrack?.dispose() }; aTrack = null
        runCatching { vSource?.dispose() }; vSource = null
        runCatching { aSource?.dispose() }; aSource = null
        runCatching { texHelper?.dispose() }; texHelper = null
        runCatching { pc?.close() }; runCatching { pc?.dispose() }; pc = null
        if (markStopped && code.isNotBlank()) db.child("devices/$code/stream/status").setValue("stopped")
    }

    override fun onDestroy() {
        super.onDestroy()
        runOnExec { cleanup(true); runCatching { factory?.dispose() }; factory = null; executor.shutdown() }
    }
}