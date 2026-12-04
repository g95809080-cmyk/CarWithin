package com.example.carwithin

import android.os.Handler
import java.net.Inet4Address
import java.net.Socket
import java.util.concurrent.Executors

internal data class HotspotCandidate(
    val route: P2pController.Route,
    val carIp: String,
    val mask: String,
)

/** Probes dashboard 0x53 hotspot candidates over TCP 10930 off the main thread. */
internal class HotspotPxcProber(private val main: Handler) {
    private val executor = Executors.newSingleThreadExecutor()
    private val lock = Any()
    @Volatile private var token = 0
    private var socketToken = 0
    private var running = false
    private var activeSocket: Socket? = null
    private var candidates = LinkedHashMap<String, HotspotCandidate>()

    fun submit(
        incoming: List<HotspotCandidate>,
        hotspot: PhoneHotspotController,
        isSessionCurrent: () -> Boolean,
        onSuccess: (HotspotCandidate, Inet4Address) -> Unit,
        onFailure: (String) -> Unit,
    ) {
        val merged = LinkedHashMap<String, HotspotCandidate>()
        incoming.forEach { merged[it.route.remote().hostAddress.orEmpty()] = it }
        val previous: LinkedHashMap<String, HotspotCandidate>?
        synchronized(lock) {
            candidates.values.forEach {
                merged.putIfAbsent(it.route.remote().hostAddress.orEmpty(), it)
            }
            previous = if (running) LinkedHashMap(candidates) else null
            candidates = merged
        }
        val unchanged = previous != null && merged.size == previous.size && merged.all { (key, item) ->
            previous[key]?.let { it.carIp == item.carIp && it.mask == item.mask } == true
        }
        if (unchanged) return

        val runToken = ++token
        closeSocket()
        running = true
        executor.execute {
            val cancellation = object : EasyConnPxcConnection.ProbeCancellation {
                override fun isCancelled(): Boolean =
                    runToken != token || !isSessionCurrent()

                override fun onSocket(socket: Socket?) {
                    synchronized(lock) {
                        if (socket == null) {
                            if (socketToken == runToken) {
                                activeSocket = null
                                socketToken = 0
                            }
                        } else if (isCancelled()) {
                            runCatching { socket.close() }
                        } else {
                            activeSocket = socket
                            socketToken = runToken
                        }
                    }
                }
            }
            var accepted: HotspotCandidate? = null
            var acceptedLocal: Inet4Address? = null
            var lastError = ""
            val attempted = HashSet<String>()
            while (true) {
                if (cancellation.isCancelled()) break
                val candidate = nextCandidate(attempted) ?: break
                attempted.add(candidate.route.remote().hostAddress.orEmpty())
                val local = runCatching {
                    EasyConnPxcConnection.probePxcLocal(candidate.route, 10930, cancellation)
                }.onFailure { lastError = it.message.orEmpty() }
                    .getOrNull()
                if (local != null && hotspot.isConfirmedProbeAddress(candidate.carIp, candidate.mask, local)) {
                    accepted = candidate
                    acceptedLocal = local
                    break
                }
                if (local != null) {
                    lastError = "候选 ${candidate.carIp} 的 PXC 应答来自非热点接口 $local"
                }
            }
            val selected = accepted
            val selectedLocal = acceptedLocal
            val error = lastError
            main.post {
                if (runToken != token || !isSessionCurrent()) return@post
                running = false
                synchronized(lock) { candidates.clear() }
                if (selected == null || selectedLocal == null) {
                    onFailure(error)
                } else {
                    onSuccess(selected, selectedLocal)
                }
            }
        }
    }

    fun cancel() {
        token++
        running = false
        synchronized(lock) { candidates.clear() }
        closeSocket()
    }

    fun shutdown() {
        cancel()
        executor.shutdownNow()
    }

    private fun nextCandidate(attempted: Set<String>): HotspotCandidate? =
        synchronized(lock) {
            candidates.values.firstOrNull {
                it.route.remote().hostAddress.orEmpty() !in attempted
            }
        }

    private fun closeSocket() {
        val socket = synchronized(lock) {
            val current = activeSocket
            activeSocket = null
            socketToken = 0
            current
        }
        runCatching { socket?.close() }
    }
}
