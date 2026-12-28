/*
 * SPDX-FileCopyrightText: 2026 KDE Connect contributors
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.tailscale

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.kde.kdeconnect.BackgroundService
import org.kde.kdeconnect.helpers.isCGNAT
import org.kde.kdeconnect.helpers.isUniqueLocal
import org.kde.kdeconnect.helpers.normalizedMappedIpv4Address
import tailnetbridge.Bridge
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory as JavaxSocketFactory

/**
 * Owns the in-process Tailscale node used by KDE Connect's LAN transport.
 *
 * The node is deliberately not an Android VpnService: only KDE Connect's
 * sockets are routed through it. The auth key is passed to the Go bridge for a
 * single login attempt and is never written to SharedPreferences or logs.
 */
object TailscaleManager {
    private const val TAG = "KDE/Tailscale"
    private const val PREFS_NAME = "tailscale_preferences"
    private const val KEY_HOSTNAME = "hostname"
    private const val KEY_CONFIGURED = "configured"
    private const val MIN_NATIVE_SDK = Build.VERSION_CODES.O
    private const val TAILNET_UDP_PORT = 1716
    private const val RELAY_LOOPBACK_ADDRESS = "127.77.0.1"
    private const val STATUS_POLL_MS = 600L
    private const val UDP_POLL_MS = 1000

    private val AUTH_KEY_REGEX = Regex("^tskey-auth-[A-Za-z0-9_-]+$")
    private val HOSTNAME_REGEX = Regex("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$")

    enum class Phase {
        NotConfigured,
        Connecting,
        Connected,
        NeedsLogin,
        NeedsMachineAuth,
        Error,
        Disconnected
    }

    data class TailscaleUiState(
        val phase: Phase = Phase.NotConfigured,
        val hostname: String = "",
        val tailnetIp: String = "",
        val selfHostname: String = "",
        val detail: String = "",
        val configured: Boolean = false
    )

    enum class SaveError {
        InvalidHostname,
        InvalidAuthKey,
        AuthKeyRequired,
        NotInitialized
    }

    private val _state = MutableStateFlow(TailscaleUiState())
    val state: StateFlow<TailscaleUiState> = _state.asStateFlow()

    private val stateLock = Any()
    private val generation = AtomicLong(0)
    private val forwardLock = Any()

    private val operationsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val pollingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var bridge: Bridge? = null

    @Volatile
    private var pollJob: Job? = null

    @Volatile
    private var udpJob: Job? = null

    @Volatile
    private var udpReceiver: ((InetAddress, ByteArray) -> Unit)? = null

    @Volatile
    private var localTcpPort: Int? = null

    @Volatile
    private var failedForwardGeneration: Long = -1

    @Volatile
    private var failedForwardPort: Int? = null

    @Volatile
    private var failedForwardDetail: String = ""

    private var lastForwardGeneration: Long = -1
    private var lastForwardPort: Int? = null

    /**
     * Loads saved configuration and resumes a previously configured node.
     * Safe to call more than once; only the first call does any work.
     */
    fun initialize(context: Context) {
        synchronized(stateLock) {
            if (appContext != null) return
            val app = context.applicationContext
            appContext = app
            val prefs = preferences(app)
            val hostname = prefs.getString(KEY_HOSTNAME, "").orEmpty()
            val configured = prefs.getBoolean(KEY_CONFIGURED, false) && hostname.isNotEmpty()
            _state.value = TailscaleUiState(
                phase = if (configured) Phase.Connecting else Phase.NotConfigured,
                hostname = hostname,
                configured = configured
            )
            if (configured) {
                startNode(hostname, "")
            }
        }
    }

    /**
     * Persists the device name, starts/reconfigures the node and (re)connects.
     * The auth key is intentionally not persisted.
     */
    fun saveSettings(hostname: String, authKey: String): SaveError? {
        val context = appContext ?: return SaveError.NotInitialized
        val trimmedHostname = hostname.trim()
        val trimmedKey = authKey.trim()
        if (!HOSTNAME_REGEX.matches(trimmedHostname)) return SaveError.InvalidHostname
        if (trimmedKey.isNotEmpty() && !AUTH_KEY_REGEX.matches(trimmedKey)) return SaveError.InvalidAuthKey

        val current = _state.value
        if (trimmedKey.isEmpty() && (!current.configured || current.phase == Phase.NeedsLogin || current.phase == Phase.NeedsMachineAuth)) {
            return SaveError.AuthKeyRequired
        }

        preferences(context).edit {
            putString(KEY_HOSTNAME, trimmedHostname)
            putBoolean(KEY_CONFIGURED, true)
        }
        synchronized(stateLock) {
            _state.update {
                it.copy(
                    phase = Phase.Connecting,
                    hostname = trimmedHostname,
                    tailnetIp = "",
                    selfHostname = "",
                    detail = "",
                    configured = true
                )
            }
            startNode(trimmedHostname, trimmedKey)
        }
        return null
    }

    private fun startNode(hostname: String, authKey: String) {
        val context = appContext ?: return
        val gen = generation.incrementAndGet()
        clearForwardFailure()
        synchronized(forwardLock) {
            lastForwardGeneration = -1
            lastForwardPort = null
        }
        pollJob?.cancel()
        udpJob?.cancel()
        pollJob = null
        udpJob = null

        operationsScope.launch {
            if (generation.get() != gen) return@launch
            try {
                if (Build.VERSION.SDK_INT < MIN_NATIVE_SDK) {
                    throw UnsupportedOperationException("built-in Tailscale requires Android 8.0 or newer")
                }
                val nativeBridge = ensureBridge()
                nativeBridge.start(context.filesDir.absolutePath, hostname, authKey)
                if (generation.get() != gen) return@launch
                launchPollers(nativeBridge, gen)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (generation.get() == gen) {
                    setFailure(redact(t.message ?: t.javaClass.simpleName, authKey))
                }
            }
        }
    }

    private fun ensureBridge(): Bridge {
        bridge?.let { return it }
        synchronized(stateLock) {
            bridge?.let { return it }
            val created = Bridge()
            bridge = created
            return created
        }
    }

    private fun launchPollers(nativeBridge: Bridge, gen: Long) {
        if (generation.get() != gen) return
        pollJob = pollingScope.launch {
            var lastConnected = false
            while (isActive && generation.get() == gen) {
                val json = runCatching { nativeBridge.statusJSON() }.getOrNull()
                if (json != null) {
                    applyStatus(json, gen)
                    val connected = _state.value.phase == Phase.Connected
                    if (connected) ensureForward(nativeBridge, gen)
                    if (connected && !lastConnected) {
                        runCatching { BackgroundService.ForceRefreshConnections(appContext ?: error("no context")) }
                            .onFailure { Log.w(TAG, "Could not refresh KDE Connect links after connecting", it) }
                    }
                    lastConnected = connected
                }
                delay(STATUS_POLL_MS)
            }
        }
        udpJob = pollingScope.launch {
            while (isActive && generation.get() == gen) {
                val packet = runCatching { nativeBridge.pollUDP(UDP_POLL_MS.toLong()) }.getOrNull()
                if (packet != null) dispatchUdpPacket(packet)
            }
        }
    }

    private fun applyStatus(json: String, gen: Long) {
        if (generation.get() != gen) return
        val status = runCatching { JSONObject(json) }.getOrNull() ?: return
        val nativeState = status.optString("state")
        val ip = status.optString("ip")
        var phase = when (nativeState) {
            "connected" -> if (ip.isEmpty()) Phase.Connecting else Phase.Connected
            "connecting", "starting" -> Phase.Connecting
            "needs_login" -> Phase.NeedsLogin
            "needs_machine_auth" -> Phase.NeedsMachineAuth
            "error" -> Phase.Error
            "stopped", "disconnected" -> Phase.Disconnected
            else -> Phase.Connecting
        }
        var detail = status.optString("message")
        if (phase == Phase.Connected && failedForwardGeneration == gen) {
            phase = Phase.Error
            detail = "Tailnet is connected, but KDE Connect's tailnet listener could not be opened: $failedForwardDetail"
        }
        _state.update { old ->
            old.copy(
                phase = phase,
                hostname = old.hostname,
                tailnetIp = ip,
                selfHostname = status.optString("selfHostname"),
                detail = detail,
                configured = old.configured
            )
        }
    }

    private fun ensureForward(nativeBridge: Bridge, gen: Long) {
        if (generation.get() != gen) return
        val port = localTcpPort ?: return
        synchronized(forwardLock) {
            if (generation.get() != gen) return
            if (lastForwardGeneration == gen && lastForwardPort == port) return
            if (failedForwardGeneration == gen && failedForwardPort == port) return
            try {
                nativeBridge.forwardTCP(port.toLong())
                lastForwardGeneration = gen
                lastForwardPort = port
                clearForwardFailure()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                failedForwardGeneration = gen
                failedForwardPort = port
                failedForwardDetail = t.message ?: t.javaClass.simpleName
                lastForwardGeneration = -1
                lastForwardPort = null
                Log.e(TAG, "Could not open the tailnet listener on port $port", t)
            }
        }
    }

    private fun clearForwardFailure() {
        failedForwardGeneration = -1
        failedForwardPort = null
        failedForwardDetail = ""
    }

    /**
     * Called by LanLinkProvider whenever its TCP listener is created (or torn
     * down). The Go bridge exposes exactly this port on the tailnet.
     */
    fun setLocalTcpPort(port: Int?) {
        val previous = localTcpPort
        localTcpPort = port
        if (port != previous) {
            synchronized(forwardLock) {
                if (failedForwardPort != null && failedForwardPort != port) {
                    clearForwardFailure()
                }
            }
        }
        if (port != null && _state.value.phase == Phase.Connected) {
            val gen = generation.get()
            val nativeBridge = bridge ?: return
            pollingScope.launch { ensureForward(nativeBridge, gen) }
        }
    }

    /**
     * Registers the LAN provider callback for UDP identity packets arriving
     * over the tailnet. The provider must dispatch them onto its own worker.
     */
    fun setUdpReceiver(receiver: ((InetAddress, ByteArray) -> Unit)?) {
        udpReceiver = receiver
    }

    private fun dispatchUdpPacket(packet: ByteArray) {
        val newline = packet.indexOf('\n'.code.toByte())
        if (newline <= 0) return
        val header = String(packet, 0, newline, Charsets.UTF_8).split(' ')
        if (header.size != 2) return
        val sender = runCatching { InetAddress.getByName(header[0]) }.getOrNull() ?: return
        val payload = packet.copyOfRange(newline + 1, packet.size)
        if (payload.isEmpty()) return
        runCatching { udpReceiver?.invoke(sender, payload) }
            .onFailure { Log.w(TAG, "Dropping a tailnet UDP identity packet", it) }
    }

    /** True only for addresses assigned by Tailscale (CGNAT IPv4 or ULA IPv6). */
    fun isTailnetAddress(address: InetAddress): Boolean {
        val normalized = address.normalizedMappedIpv4Address()
        return normalized.isCGNAT || normalized.isUniqueLocal
    }

    /** True for the loopback source used by the Go bridge's TCP relay. */
    fun isTailnetRelayAddress(address: InetAddress): Boolean {
        return address.normalizedMappedIpv4Address().hostAddress == RELAY_LOOPBACK_ADDRESS
    }

    /**
     * Whether a socket to this address should go through the in-process node.
     * Only connect when the node is up so local CGNAT/ULA devices keep using
     * the system network in every other case.
     */
    fun shouldRelay(address: InetAddress): Boolean {
        return _state.value.phase == Phase.Connected && isTailnetAddress(address)
    }

    /** Opens a normal KDE Connect socket through the tailnet relay. */
    @Throws(IOException::class)
    fun openTcpSocket(address: InetAddress, port: Int): Socket {
        val nativeBridge = bridge ?: throw IOException("Tailscale is not available")
        if (_state.value.phase != Phase.Connected) {
            throw IOException("Tailscale is not connected")
        }
        val localPort = try {
            nativeBridge.openLocalProxy(address.hostAddress ?: "", port.toLong(), 15_000L).toInt()
        } catch (e: Exception) {
            throw IOException("Could not connect to ${address.hostAddress} over the tailnet", e)
        }
        return JavaxSocketFactory.getDefault().createSocket(InetAddress.getByName("127.0.0.1"), localPort)
    }

    /** Sends one KDE Connect UDP identity packet over the tailnet. */
    fun sendUdp(host: String, port: Int, data: ByteArray): Boolean {
        val nativeBridge = bridge ?: return false
        if (_state.value.phase != Phase.Connected) return false
        return try {
            nativeBridge.sendUDP(host, port.toLong(), data)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not send a tailnet UDP identity packet to $host", e)
            false
        }
    }

    /** TCP reachability probe for the custom-device UI. */
    fun probe(host: String, port: Int = TAILNET_UDP_PORT): Boolean {
        val nativeBridge = bridge ?: return false
        if (_state.value.phase != Phase.Connected) return false
        return runCatching { nativeBridge.probe(host, port.toLong(), 3_000L) }.getOrDefault(false)
    }

    private fun setFailure(message: String) {
        _state.update {
            it.copy(
                phase = Phase.Error,
                detail = message,
                tailnetIp = "",
                selfHostname = "",
                configured = true
            )
        }
    }

    private fun preferences(context: Context): SharedPreferences {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private fun redact(message: String, authKey: String): String {
        var result = message
        if (authKey.isNotEmpty()) result = result.replace(authKey, "[redacted]")
        return result.replace(Regex("tskey-[A-Za-z0-9_-]+"), "[redacted]")
    }
}
