package org.rideintercom.link

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.rideintercom.PeerQuality
import org.rideintercom.SessionStatus
import org.rideintercom.audio.description
import org.rideintercom.audio.voiceAttributes
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStats
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import kotlin.random.Random

internal interface RideDataRoom {
    val host: Boolean
    val riderId: String
    val distributed: Boolean get() = false
    val packetBytes: Int get() = RIDE_PACKET_BYTES
    val role: String get() = if (distributed) "peer" else if (host) "host" else "guest"
    fun ready(id: String, riderId: String): Boolean
    fun packet(id: String, bytes: ByteArray)
    fun removed(id: String)
    fun status(message: String)
}

internal class WebRtcCall(
    private val context: Context,
    private val scope: CoroutineScope,
    private val config: CallConfig,
    private val onFailure: (String) -> Unit,
    private val rideData: RideDataRoom? = null,
) : AutoCloseable {
    private class Peer(val connection: PeerConnection, val offerer: Boolean) {
        var dataRiderId: String? = null
        var dataChannel: DataChannel? = null
        @Volatile var dataReady = false
        var remoteDescriptionSet = false
        var remoteDescriptionPending = false
        val pendingIce = ArrayDeque<IceCandidate>()
        var state = PeerConnection.PeerConnectionState.NEW
        val createdAt = SystemClock.elapsedRealtime()
        var disconnectedAt: Long? = null
        var previousPackets: Pair<Long, Long>? = null
        var quality: PeerQuality? = null
        var qualitySampleAt = 0L
    }

    private val client = OkHttpClient.Builder().pingInterval(12, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()
    private val peers = linkedMapOf<String, Peer>()
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var factory: PeerConnectionFactory? = null
    private var source: AudioSource? = null
    private var track: AudioTrack? = null
    private var transport: Transport? = null
    private val cipher = config.invitation.cipher()
    private var endpointIndex = 0
    private var firstEndpoint = 0
    private var failures = 0
    private var reconnect: Job? = null
    private var deadline: Job? = null
    private var monitor: Job? = null
    private var joinedAt: Long? = null
    private var hostedIce = emptyList<PeerConnection.IceServer>()
    private var self = ""
    private var closed = false
    private var weakWindows = 0
    private var lastEvaluatedAt = 0L

    fun start() {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context)
            .createInitializationOptions())
        if (rideData == null) setupAudio()
        else factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
        connect(0)
        monitor = scope.launch {
            while (isActive) {
                delay(2_000)
                poll()
            }
        }
    }

    private fun setupAudio() {
        val hardwareAec = JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported()
        val hardwareNs = JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported()
        val module = JavaAudioDeviceModule.builder(context)
            .setAudioAttributes(voiceAttributes)
            .setUseHardwareAcousticEchoCanceler(hardwareAec)
            .setUseHardwareNoiseSuppressor(hardwareNs)
            .setEnableVolumeLogger(false)
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(errorMessage: String) = audioError("無法初始化麥克風")
                override fun onWebRtcAudioRecordStartError(
                    errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode,
                    errorMessage: String,
                ) = audioError("無法啟動麥克風")
                override fun onWebRtcAudioRecordError(errorMessage: String) = audioError("麥克風中斷")
            })
            .createAudioDeviceModule()
        val rtc = try {
            PeerConnectionFactory.builder().setAudioDeviceModule(module).createPeerConnectionFactory()
        } finally {
            module.release()
        }
        factory = rtc
        val constraints = MediaConstraints().apply {
            optional.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            optional.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            optional.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
        }
        val audioSource = rtc.createAudioSource(constraints)
        source = audioSource
        track = rtc.createAudioTrack("microphone", audioSource)
        SessionStatus.update { it.copy(effects = "AEC ${if (hardwareAec) "Android" else "WebRTC"} · " +
            "NS ${if (hardwareNs) "Android" else "WebRTC"} · AGC WebRTC（已設定）") }
    }

    private fun audioError(reason: String) {
        scope.launch { if (!closed) onFailure(reason) }
    }

    fun mute(muted: Boolean) { track?.setEnabled(!muted) }

    fun localBearerLost() {
        if (transport?.endpoint?.local != true) return
        if (config.endpoints.any { !it.local }) switchToInternet()
        else onFailure("離線網路已中斷，請重新建立群組")
    }

    private fun connect(index: Int) {
        if (closed) return
        endpointIndex = index
        self = newId()
        weakWindows = 0
        lastEvaluatedAt = 0
        val endpoint = config.endpoints[index]
        val active = if (endpoint.local) LocalWebSocketTransport(endpoint) { localSignalingSocket(context, endpoint) }
            else WebSocketTransport(endpoint, client)
        transport = active
        if (rideData == null) SessionStatus.update { it.copy(message = "連線中", localPeerId = self,
            signalingPath = active.endpoint.kind.name) }
        else rideData.status("網路訊號連線中")
        active.connect { event ->
            scope.launch {
                if (transport !== active || closed) return@launch
                when (event) {
                    TransportEvent.Open -> {
                        val room = if (rideData == null) config.invitation.room
                            else config.invitation.rideSignalingRoom(rideData.distributed)
                        val join = JSONObject().put("type", "join").put("id", self)
                            .put("profile", if (rideData == null) "legacy" else "ride").put("room", room)
                        if (!active.send(join.toString())) retry("無法加入房間")
                    }
                    is TransportEvent.Message -> receive(event.text)
                    is TransportEvent.Closed -> retry(event.reason)
                }
            }
        }
        deadline = scope.launch {
            delay(9_000)
            if (transport === active && joinedAt == null) retry("加入房間逾時")
        }
    }

    private fun retry(reason: String) {
        if (closed || transport == null) return
        val stable = joinedAt?.let { SystemClock.elapsedRealtime() - it > 30_000 } == true
        val failedEndpoint = endpointIndex
        disconnect()
        if (stable) failures = (failedEndpoint - firstEndpoint + config.endpoints.size) % config.endpoints.size
        failures = (failures + 1).coerceAtMost(1_000_000)
        val (offset, waitMillis) = retryStep(failures, config.endpoints.size)
        val next = (firstEndpoint + offset) % config.endpoints.size
        if (rideData == null) SessionStatus.update { it.copy(message = "$reason。重新連線中") }
        else rideData.status("$reason。網路路徑重連中")
        reconnect = scope.launch {
            delay(waitMillis + Random.nextLong(251))
            connect(next)
        }
    }

    private fun receive(text: String) {
        if (text.length > MAX_WIRE_BYTES) return
        val wire = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (wire.optString("type")) {
            "joined" -> if (joinedAt == null) {
                deadline?.cancel()
                joinedAt = SystemClock.elapsedRealtime()
                applyHostedIce(wire)
                if (rideData == null) SessionStatus.update { it.copy(message = "已加入房間，等待通話對象") }
                else rideData.status("網路訊號已連線")
                hello("*")
            }
            "ice_config" -> if (joinedAt != null) applyHostedIce(wire)
            "error" -> if (wire.optString("code") == "room_full") retry("訊號房間已滿")
            "left" -> {
                removePeer(wire.optString("id"))
                publish()
            }
            "signal" -> {
                if (joinedAt == null) return
                val frame = SignalFrame.parse(wire) ?: return
                val payload = cipher.open(frame, self) ?: return
                val peerId = frame.sender
                val kind = payload.optString("kind")
                if (frame.recipient == "*" && kind !in listOf("hello", "switch")) return
                when (kind) {
                    "hello" -> {
                        val data = rideData
                        val rider = payload.optString("rider")
                        if (data != null && (payload.optString("role") != (if (data.distributed) "peer" else if (data.host) "guest" else "host") ||
                            !idPattern.matches(rider) || rider == data.riderId)) return
                        val limit = when {
                            data == null -> MAX_PARTICIPANTS - 1
                            data.distributed || data.host -> MAX_RIDE_PARTICIPANTS - 1
                            else -> 1
                        }
                        if (peerId in peers || peers.size >= limit) return
                        val peer = createPeer(peerId) ?: return
                        peers[peerId] = peer
                        if (data != null) peer.dataRiderId = rider
                        hello(peerId)
                        if (peer.offerer) {
                            if (data != null) {
                                val channel = peer.connection.createDataChannel("ride-voice/1", DataChannel.Init().apply {
                                    ordered = false
                                    maxRetransmits = 0
                                })
                                if (channel == null) {
                                    removePeer(peerId)
                                    data.status("WebRTC 語音資料通道無法建立")
                                    return
                                }
                                attachDataChannel(peerId, channel)
                            }
                            describe(peerId, peer, offer = true)
                        }
                        publish()
                    }
                    "offer", "answer" -> peers[peerId]?.let { acceptDescription(peerId, it, kind, payload) }
                    "ice" -> peers[peerId]?.let { acceptIce(it, payload) }
                    "switch" -> {
                        if (rideData == null && peerId in peers && peerId < self && peerId == (peers.keys + self).minOrNull())
                            switchToInternet()
                    }
                }
            }
        }
    }

    private fun rtcConfig(endpoint: Endpoint) =
        PeerConnection.RTCConfiguration(
            if (endpoint.local) emptyList() else if (config.hosted) hostedIce else config.iceServers,
        ).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }

    private fun applyHostedIce(wire: JSONObject) {
        val endpoint = transport?.endpoint ?: return
        if (!config.hosted || endpoint.local) return
        val announced = HostedIceServer.parse(wire.optJSONArray("iceServers"))
        if (announced.isEmpty()) return
        hostedIce = announced.map { it.native() }
        peers.values.forEach { it.connection.setConfiguration(rtcConfig(endpoint)) }
    }

    private fun createPeer(id: String): Peer? {
        val rtc = factory ?: return null
        val endpoint = transport?.endpoint ?: return null
        val pcConfig = rtcConfig(endpoint)
        val generation = self
        val pc = rtc.createPeerConnection(pcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
            override fun onAddStream(stream: MediaStream) = Unit
            override fun onRemoveStream(stream: MediaStream) = Unit
            override fun onDataChannel(channel: DataChannel) {
                scope.launch {
                    if (!closed && generation == self && rideData != null && peers[id]?.offerer == false) attachDataChannel(id, channel)
                    else channel.dispose()
                }
            }
            override fun onRenegotiationNeeded() = Unit

            override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
                scope.launch {
                    if (closed || generation != self) return@launch
                    val peer = peers[id] ?: return@launch
                    peer.state = state
                    if (state == PeerConnection.PeerConnectionState.DISCONNECTED ||
                        state == PeerConnection.PeerConnectionState.FAILED) {
                        if (peer.disconnectedAt == null) peer.disconnectedAt = SystemClock.elapsedRealtime()
                    } else peer.disconnectedAt = null
                    publish()
                }
            }

            override fun onIceCandidate(candidate: IceCandidate) {
                scope.launch {
                    if (closed || generation != self || id !in peers) return@launch
                    if (endpoint.local && !localCandidate(candidate.sdp)) return@launch
                    send(id, "ice", JSONObject().put("mid", candidate.sdpMid)
                        .put("index", candidate.sdpMLineIndex).put("sdp", candidate.sdp))
                }
            }
        }) ?: return null
        rideData?.let { return Peer(pc, offerer = if (it.distributed) self < id else it.host) }
        val microphone = checkNotNull(track)
        val transceiver = pc.addTransceiver(microphone,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV, listOf("voice")))
        val opus = rtc.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO).codecs
            .filter { it.name.equals("opus", ignoreCase = true) }
        if (opus.isEmpty() || !transceiver.setCodecPreferences(opus).isSuccess) {
            pc.dispose()
            onFailure("WebRTC 無法啟用 Opus")
            return null
        }
        return Peer(pc, self < id)
    }

    private fun describe(id: String, peer: Peer, offer: Boolean) {
        val callback = sdpObserver(id, peer, onCreated = { description ->
            peer.connection.setLocalDescription(sdpObserver(id, peer, onSet = {
                send(id, if (offer) "offer" else "answer", JSONObject().put("sdp", description.description))
            }), description)
        })
        if (offer) peer.connection.createOffer(callback, MediaConstraints())
        else peer.connection.createAnswer(callback, MediaConstraints())
    }

    private fun acceptDescription(id: String, peer: Peer, kind: String, payload: JSONObject) {
        if (peer.remoteDescriptionSet || peer.remoteDescriptionPending || (kind == "offer") == peer.offerer) return
        val sdp = payload.optString("sdp")
        if (sdp.length !in 1..18_000) return
        val media = sdp.lineSequence().filter { it.startsWith("m=") }.toList().singleOrNull() ?: return
        if (rideData == null) {
            if (!media.startsWith("m=audio ") || !media.contains("UDP/TLS/RTP/SAVPF ")) return
        } else if (!media.startsWith("m=application ") || !media.contains("UDP/DTLS/SCTP ")) return
        val type = if (kind == "offer") SessionDescription.Type.OFFER else SessionDescription.Type.ANSWER
        peer.remoteDescriptionPending = true
        peer.connection.setRemoteDescription(sdpObserver(id, peer, onSet = {
            peer.remoteDescriptionSet = true
            peer.remoteDescriptionPending = false
            while (peer.pendingIce.isNotEmpty()) peer.connection.addIceCandidate(peer.pendingIce.removeFirst())
            if (kind == "offer") describe(id, peer, offer = false)
        }), SessionDescription(type, sdp))
    }

    private fun acceptIce(peer: Peer, payload: JSONObject) {
        val mid = payload.optString("mid")
        val index = payload.optInt("index", -1)
        val sdp = payload.optString("sdp")
        if (mid.length !in 1..32 || index != 0 || sdp.length !in 1..1_500) return
        if (transport?.endpoint?.local == true && !localCandidate(sdp)) return
        val candidate = IceCandidate(mid, index, sdp)
        if (peer.remoteDescriptionSet) peer.connection.addIceCandidate(candidate)
        else if (peer.pendingIce.size < 96) peer.pendingIce.addLast(candidate)
    }

    private fun sdpObserver(
        id: String,
        peer: Peer,
        onCreated: (SessionDescription) -> Unit = {},
        onSet: () -> Unit = {},
    ): SdpObserver = object : SdpObserver {
        private fun dispatch(action: () -> Unit) {
            scope.launch { if (peers[id] === peer && !closed) action() }
        }

        override fun onCreateSuccess(sdp: SessionDescription) = dispatch { onCreated(sdp) }
        override fun onSetSuccess() = dispatch(onSet)
        override fun onCreateFailure(error: String) = dispatch {
            peer.disconnectedAt = SystemClock.elapsedRealtime()
        }
        override fun onSetFailure(error: String) = onCreateFailure(error)
    }

    private fun hello(to: String) {
        val body = JSONObject()
        rideData?.let { body.put("role", it.role).put("rider", it.riderId) }
        send(to, "hello", body)
    }

    private fun attachDataChannel(id: String, channel: DataChannel) {
        val peer = peers[id]
        if (peer == null || peer.dataChannel != null || channel.label() != "ride-voice/1") {
            channel.dispose()
            return
        }
        peer.dataChannel = channel
        fun updateState() {
            if (peers[id] !== peer || peer.dataChannel !== channel) return
            when (channel.state()) {
                DataChannel.State.OPEN -> if (!peer.dataReady) {
                    peer.dataReady = peer.dataRiderId?.let { rideData?.ready(id, it) } == true
                    if (!peer.dataReady) removePeer(id)
                }
                DataChannel.State.CLOSING, DataChannel.State.CLOSED -> removePeer(id)
                else -> Unit
            }
        }
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit
            override fun onStateChange() { scope.launch { updateState() } }
            override fun onMessage(buffer: DataChannel.Buffer) {
                val data = rideData ?: return
                if (!buffer.binary || buffer.data.remaining() != data.packetBytes) return
                val bytes = ByteArray(data.packetBytes).also { buffer.data.get(it) }
                if (data.distributed) {
                    if (peer.dataReady) data.packet(id, bytes)
                } else scope.launch {
                    if (peers[id] === peer && peer.dataReady) data.packet(id, bytes)
                }
            }
        })
        updateState()
    }

    fun sendRidePacket(id: String, bytes: ByteArray) {
        val data = rideData ?: return
        val peer = peers[id] ?: return
        val channel = peer.dataChannel ?: return
        val capacity = if (data.distributed) 24 else 2
        if (bytes.size == data.packetBytes && peer.dataReady && channel.state() == DataChannel.State.OPEN &&
            channel.bufferedAmount() < capacity.toLong() * data.packetBytes) {
            channel.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), true))
        }
    }

    private fun removePeer(id: String) {
        val peer = peers.remove(id) ?: return
        val ready = peer.dataReady
        peer.dataReady = false
        peer.dataChannel?.let {
            it.unregisterObserver()
            it.close()
            it.dispose()
        }
        peer.connection.dispose()
        if (ready) rideData?.removed(id)
    }

    private fun send(to: String, kind: String, body: JSONObject = JSONObject()) {
        val active = transport ?: return
        val wire = cipher.seal(self, to, body.put("kind", kind)).json().toString()
        if (wire.length > MAX_WIRE_BYTES || !active.send(wire)) retry("無法傳送訊號")
    }

    private fun poll() {
        if (joinedAt == null) return
        val now = SystemClock.elapsedRealtime()
        val data = rideData
        if (data != null) {
            val stale = peers.filterValues { peer ->
                peer.disconnectedAt?.let { now - it > 8_000 } == true ||
                    (!peer.dataReady && now - peer.createdAt > 24_000)
            }.keys.toList()
            stale.forEach(::removePeer)
            if (data.distributed || (!data.host && peers.isEmpty())) hello("*")
            return
        }
        if (peers.values.any { peer ->
                peer.disconnectedAt?.let { now - it > 8_000 } == true ||
                    (peer.state in listOf(PeerConnection.PeerConnectionState.NEW,
                        PeerConnection.PeerConnectionState.CONNECTING) && now - peer.createdAt > 24_000)
            }) {
            retry("語音連線中斷")
            return
        }
        val connected = peers.filterValues { it.state == PeerConnection.PeerConnectionState.CONNECTED }
        if (transport?.endpoint?.local == true && self == (peers.keys + self).minOrNull() &&
            config.endpoints.any { !it.local }) {
            val window = connected.values.filter { it.qualitySampleAt >= now - 3_500 &&
                it.qualitySampleAt > lastEvaluatedAt }
            weakWindows = if (window.any { poorQuality(it.quality) }) weakWindows + 1 else 0
            lastEvaluatedAt = now
            if (weakWindows >= 3) {
                send("*", "switch")
                switchToInternet()
                return
            }
        }
        if (connected.isNotEmpty()) {
            val recording = audioManager.activeRecordingConfigurations.firstOrNull {
                it.clientAudioSource == android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION
            }
            val effects = factory?.audioProcessingState?.let { state ->
                "AEC ${state.echoCancellation.effective} · NS ${state.noiseSuppression.effective} · " +
                    "AGC ${state.autoGainControl.effective}"
            }
            SessionStatus.update { it.copy(microphone = recording?.audioDevice?.description() ?: "待 Android 回報",
                effects = effects ?: it.effects) }
        }
        connected.forEach { (id, peer) ->
            peer.connection.getStats { report ->
                scope.launch {
                    if (peers[id] === peer && !closed) {
                        updateStats(id, peer, report.statsMap.values)
                        publish()
                    }
                }
            }
        }
    }

    private fun switchToInternet() {
        if (transport?.endpoint?.local != true || reconnect?.isActive == true) return
        val index = config.endpoints.indexOfFirst { !it.local }
        if (index < 0) return
        val active = transport
        reconnect = scope.launch {
            // Leave the old relay open briefly so the encrypted switch notice can be delivered.
            delay(1_000)
            if (transport !== active || closed) return@launch
            disconnect()
            firstEndpoint = index
            failures = 0
            connect(index)
        }
        SessionStatus.update { it.copy(message = "正在切換至網際網路") }
    }

    private fun updateStats(id: String, peer: Peer, stats: Collection<RTCStats>) {
        val inbound = stats.firstOrNull { it.type == "inbound-rtp" &&
            (it.members["kind"] ?: it.members["mediaType"]) == "audio" }
        val byId = stats.associateBy { it.id }
        val pairId = stats.firstNotNullOfOrNull { it.members["selectedCandidatePairId"] as? String }
        val pair = byId[pairId] ?: stats.firstOrNull { it.type == "candidate-pair" &&
            it.members["nominated"] == true && it.members["state"] == "succeeded" }
        val candidate = byId[pair?.members?.get("localCandidateId") as? String]
        val received = inbound?.members?.get("packetsReceived") as? Number
        val lost = inbound?.members?.get("packetsLost") as? Number
        val loss = if (received == null || lost == null) null else {
            val current = received.toLong() to lost.toLong()
            val previous = peer.previousPackets
            peer.previousPackets = current
            if (previous == null) null else intervalLoss(previous, current)
        }
        peer.qualitySampleAt = SystemClock.elapsedRealtime()
        peer.quality = PeerQuality(id, peer.state.name,
            (pair?.members?.get("currentRoundTripTime") as? Number)?.toDouble()?.times(1_000),
            (inbound?.members?.get("jitter") as? Number)?.toDouble()?.times(1_000),
            loss, received?.toLong(), candidate?.members?.get("candidateType") as? String)
    }

    private fun publish() {
        if (rideData != null) return
        val quality = peers.map { (id, peer) ->
            if (peer.state == PeerConnection.PeerConnectionState.CONNECTED) {
                peer.quality ?: PeerQuality(id, peer.state.name)
            } else PeerQuality(id, peer.state.name)
        }
        val count = quality.count { it.connection == "CONNECTED" }
        SessionStatus.update {
            it.copy(peers = quality, localPeerCount = count,
                message = when {
                    reconnect?.isActive == true && it.message == "正在切換至網際網路" -> it.message
                    count > 0 -> "通話中 · $count 位通話對象"
                    peers.isNotEmpty() -> "正在建立語音連線"
                    joinedAt != null -> "已加入房間，等待通話對象"
                    else -> it.message
                })
        }
    }

    private fun disconnect() {
        deadline?.cancel()
        joinedAt = null
        hostedIce = emptyList()
        transport?.close()
        transport = null
        peers.keys.toList().forEach(::removePeer)
        if (rideData == null) SessionStatus.update { it.copy(peers = emptyList(), localPeerCount = 0, microphone = "—") }
    }

    override fun close() {
        closed = true
        reconnect?.cancel()
        monitor?.cancel()
        disconnect()
        track?.dispose()
        source?.dispose()
        factory?.dispose()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }
}

internal fun localCandidate(sdp: String): Boolean {
    val tokens = sdp.split(' ')
    if (tokens.size < 8 || tokens[6] != "typ" || tokens[7] != "host") return false
    return runCatching { Endpoint(TransportKind.LOCAL_LAN, "ws://${tokens[4]}"); true }.getOrDefault(false)
}

internal fun intervalLoss(previous: Pair<Long, Long>, current: Pair<Long, Long>): Double? {
    val received = current.first - previous.first
    val lost = (current.second - previous.second).coerceAtLeast(0)
    return if (received < 0 || received + lost == 0L) null else 100.0 * lost / (received + lost)
}

internal fun poorQuality(quality: PeerQuality?): Boolean = quality != null &&
    ((quality.roundTripMs ?: 0.0) > 400 || (quality.jitterMs ?: 0.0) > 80 ||
        (quality.lossPercent ?: 0.0) > 12)
