/**
 * SPDX-FileCopyrightText: 2025 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.fido.core.hybrid.controller

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresPermission
import androidx.annotation.VisibleForTesting
import com.google.android.gms.fido.fido2.api.common.ErrorCode
import com.upokecenter.cbor.CBORObject
import com.upokecenter.cbor.CBORType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.microg.gms.fido.core.RequestHandlingException
import org.microg.gms.fido.core.hybrid.ble.HybridClientScan
import org.microg.gms.fido.core.hybrid.generateEcKeyPair
import org.microg.gms.fido.core.hybrid.transport.ClientTunnelTransport
import org.microg.gms.fido.core.hybrid.transport.TunnelCallback
import org.microg.gms.fido.core.hybrid.tryResumeData
import org.microg.gms.fido.core.hybrid.tryResumeWithError
import org.microg.gms.fido.core.hybrid.tunnel.TunnelException
import org.microg.gms.fido.core.hybrid.tunnel.TunnelWebsocket
import org.microg.gms.fido.core.hybrid.utils.CryptoHelper
import org.microg.gms.fido.core.hybrid.utils.NoiseCrypter
import org.microg.gms.fido.core.hybrid.utils.NoiseHandshakeState
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorGetInfoResponse
import java.io.ByteArrayInputStream
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.util.concurrent.atomic.AtomicReference

private const val TAG = "HybridClientController"

interface HybridClientSession {
    val peerGetInfo: AuthenticatorGetInfoResponse
    suspend fun transact(ctapCommand: ByteArray): ByteArray
    fun sendShutdown()
}

/**
 * Pure caBLE v2 initiator state machine matching GMS `ClientTunnelTransport` (`ciwq`) and Chromium
 * `FidoTunnelDevice`: Noise KNpsk0 handshake with ServerHello tag verification, post-handshake
 * `getInfo` extraction before sending any CTAP command, sequential CTAP transactions, out-of-band
 * `UPDATE` (0x02) frame handling, and graceful `SHUTDOWN` (0x00).
 */
internal class HybridClientTunnelState(
    private val staticKey: Pair<ECPublicKey, ECPrivateKey>,
    private val sendRaw: (ByteArray) -> Unit,
    private val log: (String) -> Unit = { Log.d(TAG, it) },
) : HybridClientSession {
    private enum class Phase {
        NONE,
        CLIENT_HELLO_SENT,
        AWAITING_POST_HANDSHAKE,
        READY,
        CLOSED,
    }

    private val lock = Any()
    private val transactMutex = Mutex()
    private var phase = Phase.NONE
    private var ephemeralKeyPair: Pair<ECPublicKey, ECPrivateKey>? = null
    private var noise: NoiseHandshakeState? = null
    private var crypter: NoiseCrypter? = null
    private var protocolRevision: Int = 1
    private var cachedGetInfo: AuthenticatorGetInfoResponse? = null
    private val readyDeferred = CompletableDeferred<AuthenticatorGetInfoResponse>()
    private var pendingCtapResponse: CompletableDeferred<ByteArray>? = null

    override val peerGetInfo: AuthenticatorGetInfoResponse
        get() = cachedGetInfo ?: error("Hybrid tunnel not ready")

    suspend fun awaitReady(): AuthenticatorGetInfoResponse = readyDeferred.await()

    fun onSocketConnected(psk: ByteArray) {
        val hello = synchronized(lock) {
            if (phase != Phase.NONE) return
            val nh = NoiseHandshakeState(mode = 3).also { noise = it }
            nh.mixHash(byteArrayOf(1))
            nh.mixHash(CryptoHelper.uncompress(staticKey.first))
            nh.mixKeyAndHash(psk)

            val eph = generateEcKeyPair().also { ephemeralKeyPair = it }
            val ephPub = CryptoHelper.uncompress(eph.first)
            nh.mixHash(ephPub)
            nh.mixKey(ephPub)

            val ciphertext = nh.encryptAndHash(ByteArray(0))
            phase = Phase.CLIENT_HELLO_SENT
            ephPub + ciphertext
        }
        log(">> ClientHello sent")
        sendRaw(hello)
    }

    fun onMessage(data: ByteArray) {
        val action: () -> Unit = synchronized(lock) {
            when (phase) {
                Phase.CLIENT_HELLO_SENT -> handleServerHelloLocked(data)
                Phase.AWAITING_POST_HANDSHAKE -> handlePostHandshakeLocked(data)
                Phase.READY -> handleTunnelMessageLocked(data)
                Phase.CLOSED -> ({})
                Phase.NONE -> failLocked(RequestHandlingException(ErrorCode.UNKNOWN_ERR, "Message received before handshake"))
            }
        }
        action()
    }

    fun onSocketError(error: Throwable) {
        val action = synchronized(lock) {
            val wrapped = if (error is RequestHandlingException) {
                error
            } else {
                RequestHandlingException(ErrorCode.UNKNOWN_ERR, error.message ?: "Tunnel error")
            }
            failLocked(wrapped)
        }
        action()
    }

    fun onSocketClosed() {
        val action = synchronized(lock) {
            failLocked(RequestHandlingException(ErrorCode.UNKNOWN_ERR, "Tunnel closed"))
        }
        action()
    }

    override suspend fun transact(ctapCommand: ByteArray): ByteArray = transactMutex.withLock {
        val deferred = CompletableDeferred<ByteArray>()
        val encrypted = synchronized(lock) {
            if (phase != Phase.READY) {
                throw RequestHandlingException(ErrorCode.UNKNOWN_ERR, "Hybrid tunnel is not ready ($phase)")
            }
            val activeCrypter = crypter
                ?: throw RequestHandlingException(ErrorCode.UNKNOWN_ERR, "Hybrid crypter unavailable")
            val frame = if (protocolRevision == 0) {
                ctapCommand
            } else {
                ByteArray(1 + ctapCommand.size).apply {
                    this[0] = MSG_TYPE_CTAP
                    System.arraycopy(ctapCommand, 0, this, 1, ctapCommand.size)
                }
            }
            val ct = activeCrypter.encrypt(frame)
                ?: throw RequestHandlingException(ErrorCode.UNKNOWN_ERR, "Hybrid encryption failed")
            pendingCtapResponse = deferred
            ct
        }
        try {
            sendRaw(encrypted)
            deferred.await()
        } finally {
            synchronized(lock) {
                if (pendingCtapResponse === deferred) {
                    pendingCtapResponse = null
                }
            }
        }
    }

    override fun sendShutdown() {
        val encrypted = synchronized(lock) {
            if (phase == Phase.CLOSED) return
            val shouldSend = protocolRevision > 0 && (phase == Phase.READY || phase == Phase.AWAITING_POST_HANDSHAKE)
            phase = Phase.CLOSED
            val ct = if (shouldSend) crypter?.encrypt(byteArrayOf(MSG_TYPE_SHUTDOWN)) else null
            val pending = pendingCtapResponse
            pendingCtapResponse = null
            if (pending != null && !pending.isCompleted) {
                pending.cancel()
            }
            ct
        }
        if (encrypted != null) {
            runCatching { sendRaw(encrypted) }
        }
    }

    private fun handleServerHelloLocked(msg: ByteArray): () -> Unit {
        if (msg.size <= 65) {
            return failLocked(RequestHandlingException(ErrorCode.UNKNOWN_ERR, "Handshake response too short"))
        }
        val nh = noise ?: return failLocked(RequestHandlingException(ErrorCode.UNKNOWN_ERR, "Noise state missing"))
        val eph = ephemeralKeyPair ?: return failLocked(RequestHandlingException(ErrorCode.UNKNOWN_ERR, "Ephemeral key missing"))

        val serverPub = msg.copyOfRange(0, 65)
        val ciphertext = msg.copyOfRange(65, msg.size)
        return try {
            nh.mixHash(serverPub)
            nh.mixKey(serverPub)
            nh.mixKey(CryptoHelper.recd(eph.second, serverPub))
            nh.mixKey(CryptoHelper.recd(staticKey.second, serverPub))

            // Verify authenticator ServerHello GCM tag (matches GMS ClientTunnelTransport.p / Chromium).
            val plaintext = nh.decryptAndHash(ciphertext)
            if (plaintext.isNotEmpty()) {
                return failLocked(RequestHandlingException(ErrorCode.UNKNOWN_ERR, "Unexpected ServerHello payload"))
            }

            val (sendKey, recvKey) = nh.splitSessionKeys()
            crypter = NoiseCrypter(recvKey, sendKey)
            noise = null
            ephemeralKeyPair = null
            phase = Phase.AWAITING_POST_HANDSHAKE
            ({ log("Handshake verified; waiting for post-handshake getInfo") })
        } catch (e: Throwable) {
            failLocked(RequestHandlingException(ErrorCode.UNKNOWN_ERR, "Handshake verification failed"))
        }
    }

    private fun handlePostHandshakeLocked(raw: ByteArray): () -> Unit {
        val plain = crypter?.decrypt(raw)
            ?: return failLocked(RequestHandlingException(ErrorCode.UNKNOWN_ERR, "Failed to decrypt post-handshake message"))
        if (plain.isEmpty()) {
            return failLocked(RequestHandlingException(ErrorCode.UNKNOWN_ERR, "Empty post-handshake message"))
        }

        val decodedPostHandshake = decodePostHandshakeCbor(plain)
            ?: return failLocked(RequestHandlingException(ErrorCode.DATA_ERR, "Invalid post-handshake CBOR"))
        val (cbor, revision) = decodedPostHandshake
        val getInfoBytes = cbor[1]?.takeIf { it.type == CBORType.ByteString }?.GetByteString()
            ?: return failLocked(RequestHandlingException(ErrorCode.DATA_ERR, "Post-handshake message missing getInfo"))
        val getInfo = runCatching {
            AuthenticatorGetInfoResponse.decodeFromCbor(CBORObject.DecodeFromBytes(getInfoBytes))
        }.getOrElse {
            return failLocked(RequestHandlingException(ErrorCode.DATA_ERR, "Failed to decode peer getInfo"))
        }

        protocolRevision = revision
        cachedGetInfo = getInfo
        phase = Phase.READY
        return {
            log("Post-handshake getInfo decoded (rev=$revision): extensions=${getInfo.extensions}, options=${getInfo.options}")
            readyDeferred.complete(getInfo)
        }
    }

    private fun handleTunnelMessageLocked(raw: ByteArray): () -> Unit {
        val plain = crypter?.decrypt(raw)
            ?: return failLocked(RequestHandlingException(ErrorCode.UNKNOWN_ERR, "Failed to decrypt tunnel message"))
        if (plain.isEmpty()) {
            return failLocked(RequestHandlingException(ErrorCode.UNKNOWN_ERR, "Empty tunnel message"))
        }
        if (protocolRevision == 0) {
            // caBLE v2 revision-0 carries raw untyped CTAP responses (a leading 0x00 is CTAP2_OK, not SHUTDOWN).
            val target = pendingCtapResponse
            pendingCtapResponse = null
            return {
                if (target != null && !target.isCompleted) {
                    target.complete(plain)
                } else {
                    log("Received unexpected rev-0 CTAP response with no pending request")
                }
            }
        }
        val type = plain[0]
        val payload = plain.copyOfRange(1, plain.size)
        return when (type) {
            MSG_TYPE_SHUTDOWN -> {
                log("Received caBLE v2 SHUTDOWN")
                failLocked(RequestHandlingException(ErrorCode.NOT_ALLOWED_ERR, "Authenticator closed connection"))
            }
            MSG_TYPE_CTAP -> {
                val target = pendingCtapResponse
                pendingCtapResponse = null
                ({
                    if (target != null && !target.isCompleted) {
                        target.complete(payload)
                    } else {
                        log("Received unexpected CTAP response with no pending request")
                    }
                })
            }
            MSG_TYPE_UPDATE -> {
                // Out-of-band link-data update sent by iOS/Android authenticators; do not interrupt CTAP.
                ({ log("Ignoring caBLE v2 UPDATE frame (${payload.size} bytes)") })
            }
            else -> {
                ({ log("Ignoring unrecognized caBLE v2 frame type=0x${(type.toInt() and 0xFF).toString(16)}") })
            }
        }
    }

    private fun failLocked(cause: Throwable): () -> Unit {
        phase = Phase.CLOSED
        val pending = pendingCtapResponse
        pendingCtapResponse = null
        return {
            if (!readyDeferred.isCompleted) {
                readyDeferred.completeExceptionally(cause)
            }
            if (pending != null && !pending.isCompleted) {
                pending.completeExceptionally(cause)
            }
        }
    }

    companion object {
        internal const val MSG_TYPE_SHUTDOWN: Byte = 0x00
        internal const val MSG_TYPE_CTAP: Byte = 0x01
        internal const val MSG_TYPE_UPDATE: Byte = 0x02

        internal fun decodePostHandshakeCbor(plain: ByteArray): Pair<CBORObject, Int>? {
            runCatching { CBORObject.DecodeFromBytes(plain) }
                .getOrNull()
                ?.takeIf { it.type == CBORType.Map }
                ?.let { return it to 1 }
            // Fallback for caBLE v2 revision-0 padded post-handshake CBOR map: validate that every
            // trailing byte after the CBOR map is zero padding.
            return runCatching {
                val stream = ByteArrayInputStream(plain)
                val obj = CBORObject.Read(stream)
                if (obj.type != CBORType.Map || stream.available() <= 0) return null
                while (stream.available() > 0) {
                    if (stream.read() != 0) return null
                }
                obj to 0
            }.getOrNull()
        }
    }
}

@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
class HybridClientController(context: Context, val staticKey: Pair<ECPublicKey, ECPrivateKey>) {
    private val appContext = context.applicationContext
    private val adapter = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private var scan: HybridClientScan? = null
    @Volatile
    private var transport: ClientTunnelTransport? = null
    @Volatile
    private var tunnelState: HybridClientTunnelState? = null

    @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
    fun release() {
        runCatching { scan?.stopScanning() }.onFailure {
            Log.w(TAG, "release: stopScanning failed")
        }
        scan = null

        runCatching { tunnelState?.sendShutdown() }.onFailure {
            Log.w(TAG, "release: shutdown frame send failed")
        }
        tunnelState = null

        runCatching { transport?.stopConnecting() }.onFailure {
            Log.w(TAG, "release: websocket close failed")
        }
        transport = null
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
    suspend fun <T> connectClientTunnel(
        eid: ByteArray,
        seed: ByteArray,
        timeoutMs: Long = DEFAULT_CEREMONY_TIMEOUT_MS,
        block: suspend (HybridClientSession) -> T,
    ): T {
        val activeWs = AtomicReference<TunnelWebsocket?>()
        val state = HybridClientTunnelState(
            staticKey = staticKey,
            sendRaw = { bytes ->
                activeWs.get()?.send(bytes)
                    ?: throw RequestHandlingException(ErrorCode.UNKNOWN_ERR, "Tunnel websocket unavailable")
            }
        )
        tunnelState = state

        val clientTransport = ClientTunnelTransport(eid, seed, object : TunnelCallback {
            override fun onSocketConnect(websocket: TunnelWebsocket?, bytes: ByteArray) {
                activeWs.set(websocket)
                runCatching { state.onSocketConnected(bytes) }
                    .onFailure { state.onSocketError(it) }
            }

            override fun onSocketError(error: TunnelException) {
                state.onSocketError(error)
            }

            override fun onSocketClose() {
                state.onSocketClosed()
            }

            override fun onMessage(websocket: TunnelWebsocket?, data: ByteArray) {
                activeWs.set(websocket)
                runCatching { state.onMessage(data) }
                    .onFailure { state.onSocketError(it) }
            }
        })
        transport = clientTransport
        clientTransport.startConnecting()

        return try {
            withTimeout(timeoutMs) {
                state.awaitReady()
                block(state)
            }
        } catch (_: TimeoutCancellationException) {
            throw RequestHandlingException(ErrorCode.TIMEOUT_ERR, "Hybrid tunnel timed out")
        } finally {
            runCatching { state.sendShutdown() }
            runCatching { clientTransport.stopConnecting() }
            if (tunnelState === state) tunnelState = null
            if (transport === clientTransport) transport = null
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun ensureBluetoothReady(): BluetoothAdapter {
        val btAdapter = adapter
            ?: throw RequestHandlingException(ErrorCode.NOT_SUPPORTED_ERR, "BluetoothAdapter null")
        if (!btAdapter.isEnabled) {
            val turnedOn = awaitBluetoothStateOn(btAdapter)
            if (!turnedOn) {
                throw RequestHandlingException(ErrorCode.NOT_SUPPORTED_ERR, "Bluetooth is off")
            }
        }
        // bluetoothLeScanner can become non-null a moment after STATE_ON is broadcast.
        val deadlineMs = System.currentTimeMillis() + SCANNER_READY_TIMEOUT_MS
        while (btAdapter.bluetoothLeScanner == null && System.currentTimeMillis() < deadlineMs) {
            delay(50)
        }
        if (btAdapter.bluetoothLeScanner == null) {
            throw RequestHandlingException(ErrorCode.NOT_SUPPORTED_ERR, "BluetoothLeScanner null")
        }
        return btAdapter
    }

    @VisibleForTesting
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    suspend fun awaitBluetoothStateOn(
        btAdapter: BluetoothAdapter,
        enableAdapter: () -> Boolean = { btAdapter.enable() },
    ): Boolean {
        return withTimeoutOrNull(BLUETOOTH_ENABLE_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                var sawTurningOn = btAdapter.state == BluetoothAdapter.STATE_TURNING_ON
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context?, intent: Intent?) {
                        if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                        val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                        val previousState = intent.getIntExtra(BluetoothAdapter.EXTRA_PREVIOUS_STATE, BluetoothAdapter.ERROR)
                        when (state) {
                            BluetoothAdapter.STATE_ON -> {
                                runCatching { appContext.unregisterReceiver(this) }
                                if (cont.isActive) cont.resumeWith(Result.success(true))
                            }
                            BluetoothAdapter.STATE_TURNING_ON -> {
                                sawTurningOn = true
                            }
                            BluetoothAdapter.STATE_OFF -> {
                                // Only abort when an enable attempt itself fell back to OFF. When the adapter was
                                // turning off as enable() was queued, Android broadcasts an intermediate STATE_OFF
                                // (previousState == STATE_TURNING_OFF) before transitioning to STATE_TURNING_ON -> STATE_ON.
                                if (previousState == BluetoothAdapter.STATE_TURNING_ON ||
                                    (sawTurningOn && previousState != BluetoothAdapter.STATE_TURNING_OFF)
                                ) {
                                    runCatching { appContext.unregisterReceiver(this) }
                                    if (cont.isActive) cont.resumeWith(Result.success(false))
                                }
                            }
                        }
                    }
                }
                val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
                if (Build.VERSION.SDK_INT >= 33) {
                    appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    appContext.registerReceiver(receiver, filter)
                }
                cont.invokeOnCancellation { runCatching { appContext.unregisterReceiver(receiver) } }

                if (btAdapter.isEnabled || btAdapter.state == BluetoothAdapter.STATE_ON) {
                    runCatching { appContext.unregisterReceiver(receiver) }
                    if (cont.isActive) cont.resumeWith(Result.success(true))
                    return@suspendCancellableCoroutine
                }
                val state = btAdapter.state
                if (state == BluetoothAdapter.STATE_TURNING_ON) {
                    sawTurningOn = true
                    return@suspendCancellableCoroutine
                }
                if (!enableAdapter()) {
                    runCatching { appContext.unregisterReceiver(receiver) }
                    if (cont.isActive) cont.resumeWith(Result.success(btAdapter.isEnabled))
                }
            }
        } == true
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
    suspend fun startBluetoothScan(seed: ByteArray): ByteArray {
        val readyAdapter = ensureBluetoothReady()
        return suspendCancellableCoroutine { cont ->
            scan = HybridClientScan(readyAdapter, seed, onScanSuccess = { eid ->
                cont.tryResumeData(eid)
            }, onScanFailed = { cont.tryResumeWithError(it) })
            scan!!.startScanning()
            cont.invokeOnCancellation { runCatching { scan?.stopScanning() } }
        }
    }

    companion object {
        private const val BLUETOOTH_ENABLE_TIMEOUT_MS = 5_000L
        private const val SCANNER_READY_TIMEOUT_MS = 1_500L
        internal const val DEFAULT_CEREMONY_TIMEOUT_MS = 120_000L
    }
}
