package app.remote.host

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import io.socket.client.IO
import io.socket.client.Socket
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.*

class ShareService : Service() {
    companion object {
        const val APPROVE = "approve"
        const val REJECT = "reject"
        const val STOP = "stop"
        const val NEW_CODE = "new"
        var running = false
        var pending = false
        var status = "Not sharing"
        var listener: (() -> Unit)? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private val egl = EglBase.create()
    private var socket: Socket? = null
    private var factory: PeerConnectionFactory? = null
    private var capturer: ScreenCapturerAndroid? = null
    private var track: VideoTrack? = null
    private var peer: PeerConnection? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            APPROVE -> decide(true)
            REJECT -> decide(false)
            STOP -> stopSelf()
            NEW_CODE -> if (peer == null && !pending) socket?.emit("create")
            else -> if (!running && intent != null) begin(intent)
        }
        return START_NOT_STICKY
    }

    private fun begin(intent: Intent) {
        running = true
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("share", "Screen sharing", NotificationManager.IMPORTANCE_HIGH))
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notification())
        }
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>("data") ?: return stopSelf()
        startCapture(data)
        connect(intent.getStringExtra("url") ?: return stopSelf())
    }

    private fun startCapture(data: Intent) {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(this).createInitializationOptions())
        val f = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        factory = f
        val source = f.createVideoSource(true)
        val screen = ScreenCapturerAndroid(data, object : MediaProjection.Callback() {
            override fun onStop() { main.post { stopSelf() } }
        })
        screen.initialize(SurfaceTextureHelper.create("capture", egl.eglBaseContext), this, source.capturerObserver)
        val size = resources.displayMetrics
        screen.startCapture(size.widthPixels / 2, size.heightPixels / 2, 20)
        capturer = screen
        track = f.createVideoTrack("screen", source)
    }

    private fun connect(url: String) {
        val s = IO.socket(url)
        socket = s
        fun on(event: String, action: (JSONObject) -> Unit) {
            s.on(event) { args -> main.post { action(args.firstOrNull() as? JSONObject ?: JSONObject()) } }
        }
        on(Socket.EVENT_CONNECT) { s.emit("create") }
        on(Socket.EVENT_CONNECT_ERROR) { update("Cannot reach server. Retrying.") }
        on(Socket.EVENT_DISCONNECT) { closePeer(); pending = false; update("Server connection lost") }
        on("code") { update("Code: ${it.getString("code")}\nValid for 3 minutes") }
        on("request") { pending = true; update("${it.getString("name")} wants to view your screen") }
        on("start") { offer(it.getJSONArray("ice")) }
        on("signal") { receive(it) }
        on("ended") { closePeer(); pending = false; s.emit("create") }
        update("Connecting to server")
        s.connect()
    }

    private fun decide(ok: Boolean) {
        if (!pending) return
        pending = false
        socket?.emit("decision", JSONObject().put("ok", ok))
        if (!ok) socket?.emit("create")
        update(if (ok) "Starting session" else "Rejected")
    }

    private fun offer(ice: JSONArray) {
        val servers = (0 until ice.length()).map {
            val item = ice.getJSONObject(it)
            PeerConnection.IceServer.builder(item.getString("urls"))
                .setUsername(item.optString("username"))
                .setPassword(item.optString("credential"))
                .createIceServer()
        }
        val pc = factory?.createPeerConnection(PeerConnection.RTCConfiguration(servers), object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) {
                val json = JSONObject().put("candidate", c.sdp).put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex)
                socket?.emit("signal", JSONObject().put("candidate", json))
            }
            override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
                main.post { if (peer != null) update("A viewer is watching your screen ($state)") }
            }
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
            override fun onAddStream(s: MediaStream?) {}
            override fun onRemoveStream(s: MediaStream?) {}
            override fun onDataChannel(d: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {}
        }) ?: return
        peer = pc
        pc.addTrack(track, listOf("screen"))
        pc.createOffer(object : Sdp() {
            override fun onCreateSuccess(d: SessionDescription) {
                pc.setLocalDescription(Sdp(), d)
                socket?.emit("signal", JSONObject().put("sdp", d.description))
            }
        }, MediaConstraints())
    }

    private fun receive(msg: JSONObject) {
        if (msg.has("sdp")) {
            peer?.setRemoteDescription(Sdp(), SessionDescription(SessionDescription.Type.ANSWER, msg.getString("sdp")))
        } else if (msg.has("candidate")) {
            val c = msg.getJSONObject("candidate")
            peer?.addIceCandidate(IceCandidate(c.getString("sdpMid"), c.getInt("sdpMLineIndex"), c.getString("candidate")))
        }
    }

    open class Sdp : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String?) {}
        override fun onSetFailure(e: String?) {}
    }

    private fun closePeer() {
        val old = peer
        peer = null
        old?.dispose()
    }

    private fun notification(): Notification {
        fun action(label: String, name: String) = Notification.Action.Builder(null, label,
            PendingIntent.getService(this, name.hashCode(),
                Intent(this, ShareService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE)).build()
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = Notification.Builder(this, "share")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Screen sharing is on")
            .setContentText(status.replace("\n", ". "))
            .setContentIntent(open)
            .setOngoing(true)
        if (pending) b.addAction(action("Approve", APPROVE)).addAction(action("Reject", REJECT))
        b.addAction(action("Stop", STOP))
        return b.build()
    }

    private fun update(text: String) {
        if (!running) return
        status = text
        getSystemService(NotificationManager::class.java).notify(1, notification())
        listener?.invoke()
    }

    override fun onDestroy() {
        running = false
        pending = false
        status = "Not sharing"
        socket?.off()
        socket?.disconnect()
        closePeer()
        capturer?.stopCapture()
        listener?.invoke()
        super.onDestroy()
    }
}
