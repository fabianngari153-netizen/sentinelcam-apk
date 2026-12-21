package com.sentinelcam.cctv

import android.content.Context
import android.media.AudioManager
import android.util.Log
import okhttp3.*
import org.json.JSONObject
import org.webrtc.*
import java.util.concurrent.TimeUnit

class WebRtcIntercomManager(
    private val context: Context,
    private val supabaseUrl: String,
    private val supabaseKey: String,
    private val channelName: String = "intercom_front_gate",
    private val onStatus: (String) -> Unit
) {
    private val tag = "WebRtcIntercom"
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private var ws: WebSocket? = null
    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private val audioManager: AudioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var refCounter = 1
    private val topic = "realtime:$channelName"

    fun start() {
        initWebRtcFactory()
        connectSupabaseRealtime()
    }

    fun stop() {
        closePeer()
        ws?.close(1000, "Service stopped")
        ws = null
        try {
            factory?.dispose()
        } catch (_: Exception) {}
        factory = null
    }

    private fun initWebRtcFactory() {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context)
                .createInitializationOptions()
        )
        factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
    }

    private fun connectSupabaseRealtime() {
        val wsUrl = supabaseUrl
            .removeSuffix("/")
            .replace("https://", "wss://")
            .replace("http://", "ws://") +
            "/realtime/v1/websocket?apikey=$supabaseKey&vsn=1.0.0"

        val req = Request.Builder().url(wsUrl).build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(tag, "Connected to Supabase Realtime")
                val joinMsg = JSONObject().apply {
                    put("topic", topic)
                    put("event", "phx_join")
                    put("payload", JSONObject().apply {
                        put("config", JSONObject().apply {
                            put("broadcast", JSONObject().apply {
                                put("self", false)
                            })
                        })
                    })
                    put("ref", (refCounter++).toString())
                }
                webSocket.send(joinMsg.toString())
                onStatus("Intercom ready (listening)")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val msg = JSONObject(text)
                    val event = msg.optString("event")
                    if (event == "broadcast") {
                        val payloadWrapper = msg.optJSONObject("payload") ?: return
                        val innerEvent = payloadWrapper.optString("event")
                        val data = payloadWrapper.optJSONObject("payload") ?: return
                        handleSignal(innerEvent, data)
                    }
                } catch (e: Exception) {
                    Log.e(tag, "WS parse error: ${e.message}")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(tag, "Realtime WS error: ${t.message}")
                onStatus("Intercom reconnecting...")
            }
        })
    }

    private fun sendBroadcast(event: String, payload: JSONObject) {
        val msg = JSONObject().apply {
            put("topic", topic)
            put("event", "broadcast")
            put("payload", JSONObject().apply {
                put("type", "broadcast")
                put("event", event)
                put("payload", payload)
            })
            put("ref", (refCounter++).toString())
        }
        ws?.send(msg.toString())
    }

    private fun enableLoudspeaker() {
        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            audioManager.isSpeakerphoneOn = true
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            audioManager.setStreamVolume(AudioManager.STREAM_VOICE_CALL, maxVol, 0)
        } catch (e: Exception) {
            Log.w(tag, "Speaker route error: ${e.message}")
        }
    }

    private fun createPeerConnection(): PeerConnection? {
        closePeer()
        val f = factory ?: return null
        val iceServers = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
        )
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }

        return f.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                sendBroadcast("ice", JSONObject().apply {
                    put("candidate", candidate.sdp)
                    put("sdpMid", candidate.sdpMid)
                    put("sdpMLineIndex", candidate.sdpMLineIndex)
                })
            }

            override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {
                enableLoudspeaker()
                onStatus("Intercom LIVE • Speaking")
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                if (newState == PeerConnection.PeerConnectionState.DISCONNECTED ||
                    newState == PeerConnection.PeerConnectionState.CLOSED ||
                    newState == PeerConnection.PeerConnectionState.FAILED
                ) {
                    onStatus("Intercom ready (listening)")
                }
            }

            override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(p0: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(p0: Boolean) {}
            override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
            override fun onAddStream(p0: MediaStream?) { enableLoudspeaker() }
            override fun onRemoveStream(p0: MediaStream?) {}
            override fun onDataChannel(p0: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
        })
    }

    private fun handleSignal(event: String, data: JSONObject) {
        when (event) {
            "offer" -> {
                val sdp = data.optString("sdp")
                if (sdp.isEmpty()) return
                enableLoudspeaker()
                peerConnection = createPeerConnection()
                val pc = peerConnection ?: return

                pc.setRemoteDescription(
                    SimpleSdpObserver(),
                    SessionDescription(SessionDescription.Type.OFFER, sdp)
                )
                val constraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
                }
                pc.createAnswer(object : SimpleSdpObserver() {
                    override fun onCreateSuccess(desc: SessionDescription?) {
                        desc ?: return
                        pc.setLocalDescription(SimpleSdpObserver(), desc)
                        sendBroadcast("answer", JSONObject().apply {
                            put("type", "answer")
                            put("sdp", desc.description)
                        })
                    }
                }, constraints)
            }
            "ice" -> {
                val cand = data.optString("candidate")
                val mid = data.optString("sdpMid")
                val idx = data.optInt("sdpMLineIndex")
                if (cand.isNotEmpty()) {
                    peerConnection?.addIceCandidate(IceCandidate(mid, idx, cand))
                }
            }
            "hangup" -> {
                closePeer()
                onStatus("Intercom ready (listening)")
            }
        }
    }

    private fun closePeer() {
        try { peerConnection?.close() } catch (_: Exception) {}
        peerConnection = null
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(p0: String?) {}
        override fun onSetFailure(p0: String?) {}
    }
}
