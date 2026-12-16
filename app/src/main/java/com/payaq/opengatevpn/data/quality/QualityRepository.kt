package com.payaq.opengatevpn.data.quality

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.os.Build
import android.os.CancellationSignal
import android.net.DnsResolver
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import java.net.InetAddress
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import android.util.Base64
import com.payaq.opengatevpn.data.model.VpnServer
import com.payaq.opengatevpn.data.model.VpnServerDisplay
import com.payaq.opengatevpn.data.model.toDisplay
import de.blinkt.openvpn.core.ConfigParser
import java.io.StringReader
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.URL
import java.net.HttpURLConnection
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class NetworkSnapshot(val network: Network?, val type: String, val validated: Boolean)
data class AttemptTicket(val config: String, val startedMs: Long, val wallMs: Long, val network: NetworkSnapshot,
    val generation: String? = null, val selfRouted: Boolean = false, val configKey: String? = null) {
    fun elapsed() = SystemClock.elapsedRealtime() - startedMs
}
data class ProbeResult(val result: String, val reason: String, val dnsMs: Long? = null, val httpsMs: Long? = null)

object NetworkQuality {
    private fun manager(context: Context) = context.getSystemService(ConnectivityManager::class.java)
    fun snapshot(context: Context): NetworkSnapshot {
        val cm = manager(context)
        val active = cm.activeNetwork
        val network = if (cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
            // A single validated physical network is an inference; ambiguity remains unknown.
            cm.allNetworks.filter { candidate ->
                val capabilities = cm.getNetworkCapabilities(candidate)
                capabilities != null && !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }.singleOrNull()
        } else active
        val caps = cm.getNetworkCapabilities(network)
        if (network == null || caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
            return NetworkSnapshot(null, "UNKNOWN", false)
        val type = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELL"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
            else -> "OTHER"
        }
        val links = cm.getLinkProperties(network)
        val addresses = links?.linkAddresses.orEmpty().map { it.address }
        val defaults = links?.routes.orEmpty().filter { it.isDefaultRoute }
        val hasV4 = addresses.any { it is Inet4Address && !it.isLinkLocalAddress && !it.isLoopbackAddress } &&
            defaults.any { it.destination.address is Inet4Address }
        val hasV6 = addresses.any { it is Inet6Address && !it.isLinkLocalAddress && !it.isLoopbackAddress } &&
            defaults.any { it.destination.address is Inet6Address }
        val ip = when {
            hasV4 && hasV6 -> "DUAL"
            hasV4 -> "V4"
            hasV6 -> "V6"
            else -> "UNKNOWN"
        }
        return NetworkSnapshot(network, "$type-$ip", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
    }
    fun stillUsable(context: Context, snapshot: NetworkSnapshot): Boolean {
        if (!snapshot.validated || snapshot.network == null) return false
        val cm = manager(context)
        val active = cm.activeNetwork
        val caps = cm.getNetworkCapabilities(snapshot.network) ?: return false
        return (active == snapshot.network || this.snapshot(context).network == snapshot.network) &&
            this.snapshot(context) == snapshot && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
    fun available(context: Context): Boolean {
        val cm = manager(context)
        return cm.allNetworks.any { network ->
            val caps = cm.getNetworkCapabilities(network)
            caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
    }
    // At most one legacy DNS/HTTP worker can be stuck; never queue unbounded probes.
    private val probeWorker = ThreadPoolExecutor(0, 1, 15L, TimeUnit.SECONDS,
        SynchronousQueue<Runnable>())
    private val legacyDnsWorker = ThreadPoolExecutor(0, 1, 15L, TimeUnit.SECONDS,
        SynchronousQueue<Runnable>())
    private val cleanupWorker = ThreadPoolExecutor(0, 1, 15L, TimeUnit.SECONDS,
        SynchronousQueue<Runnable>())
    private val directExecutor = java.util.concurrent.Executor { it.run() }

    private suspend fun resolveDns(network: Network, host: String): Boolean =
        if (Build.VERSION.SDK_INT >= 29) {
            suspendCancellableCoroutine { cont ->
                val cancellation = CancellationSignal()
                cont.invokeOnCancellation { cancellation.cancel() }
                try {
                    DnsResolver.getInstance().query(network, host, DnsResolver.FLAG_EMPTY,
                        directExecutor, cancellation, object : DnsResolver.Callback<List<InetAddress>> {
                            override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                                if (cont.isActive) cont.resume(rcode == 0 && answer.isNotEmpty())
                            }
                            override fun onError(error: DnsResolver.DnsException) {
                                if (cont.isActive) cont.resume(false)
                            }
                        })
                } catch (_: Exception) { if (cont.isActive) cont.resume(false) }
            }
        } else {
            suspendCancellableCoroutine { cont ->
                try {
                    val task = legacyDnsWorker.submit {
                        val ok = try { network.getAllByName(host).isNotEmpty() }
                        catch (_: Exception) { false }
                        if (cont.isActive) cont.resume(ok)
                    }
                    cont.invokeOnCancellation { task.cancel(true) }
                } catch (_: RejectedExecutionException) {
                    if (cont.isActive) cont.resume(false)
                }
            }
        }

    private suspend fun request204(network: Network, host: String, started: Long): Int? =
        suspendCancellableCoroutine { cont ->
            val connectionRef = AtomicReference<HttpURLConnection?>()
            try {
                val task = probeWorker.submit {
                    var code: Int? = null
                    try {
                        val remaining = VerificationPolicy.remaining(started, SystemClock.elapsedRealtime())
                        if (remaining > 0 && cont.isActive) {
                            val connection = network.openConnection(URL("https://$host/generate_204")) as HttpURLConnection
                            connectionRef.set(connection)
                            connection.connectTimeout = VerificationPolicy.httpTimeout(remaining)
                            connection.readTimeout = VerificationPolicy.httpTimeout(remaining)
                            connection.instanceFollowRedirects = false
                            if (cont.isActive) code = connection.responseCode
                        }
                    } catch (_: Exception) {
                        // A failed probe is UNKNOWN, not a server rejection.
                    } finally {
                        try { connectionRef.getAndSet(null)?.disconnect() } catch (_: Exception) {}
                    }
                    if (cont.isActive) cont.resume(code)
                }
                cont.invokeOnCancellation {
                    task.cancel(true)
                    connectionRef.get()?.let { connection ->
                        try { cleanupWorker.execute { try { connection.disconnect() } catch (_: Exception) {} } }
                        catch (_: RejectedExecutionException) { }
                    }
                }
            } catch (_: RejectedExecutionException) {
                if (cont.isActive) cont.resume(null)
            }
        }

    /** Deadline covers visibility, DNS and HTTPS. Cancellation discards late results. */
    suspend fun verify(context: Context): ProbeResult {
        val started = SystemClock.elapsedRealtime()
        return withTimeoutOrNull(VerificationPolicy.BUDGET_MS) {
            val cm = manager(context)
            var network = cm.activeNetwork
            if (network == null || cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) {
                delay(500)
                network = cm.activeNetwork
            }
            val vpn = network ?: return@withTimeoutOrNull ProbeResult("UNKNOWN", "No active network")
            if (cm.getNetworkCapabilities(vpn)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true)
                return@withTimeoutOrNull ProbeResult("UNKNOWN", "App outside VPN or tunnel not yet visible")
            val host = "connectivitycheck.gstatic.com"
            val dnsStarted = SystemClock.elapsedRealtime()
            val dnsOk = resolveDns(vpn, host)
            val dnsMs = SystemClock.elapsedRealtime() - dnsStarted
            if (!dnsOk) return@withTimeoutOrNull ProbeResult("UNKNOWN", "Tunnel DNS unavailable", dnsMs)
            if (cm.activeNetwork != vpn)
                return@withTimeoutOrNull ProbeResult("UNKNOWN", "VPN network changed during DNS", dnsMs)
            val httpsStarted = SystemClock.elapsedRealtime()
            val code = request204(vpn, host, started)
            val httpsMs = SystemClock.elapsedRealtime() - httpsStarted
            val sameNetwork = cm.activeNetwork == vpn &&
                cm.getNetworkCapabilities(vpn)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            when {
                !sameNetwork -> ProbeResult("UNKNOWN", "VPN network changed during probe", dnsMs, httpsMs)
                VerificationPolicy.remaining(started, SystemClock.elapsedRealtime()) == 0L ->
                    ProbeResult("UNKNOWN", "Verification deadline exceeded", dnsMs, httpsMs)
                code == 204 -> ProbeResult("SUCCESS", "VPN DNS and HTTPS verified", dnsMs, httpsMs)
                else -> ProbeResult("UNKNOWN", "HTTPS verification unavailable", dnsMs, httpsMs)
            }
        } ?: ProbeResult("UNKNOWN", "Verification deadline exceeded")
    }

}

object ConfigIdentity {
    fun hash(config: String): String {
        val bytes = try { Base64.decode(config, Base64.DEFAULT) } catch (_: Exception) { config.toByteArray() }
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            "%02x".format(it.toInt() and 255)
        }
    }
    fun key(server: VpnServer) = server.hostName + "|" + server.ip + "|" + hash(server.openVpnConfigDataBase64)
    fun valid(config: String): Boolean = try {
        if (config.length > 500_000) false else {
            val text = String(Base64.decode(config, Base64.DEFAULT), Charsets.UTF_8)
            val forbidden = setOf("up", "down", "route-up", "route-pre-down", "ipchange", "plugin",
                "script-security", "management", "management-client", "management-external-key",
                "tls-verify", "auth-user-pass-verify", "client-connect", "client-disconnect",
                "learn-address", "config", "cd", "chroot", "daemon", "log", "log-append",
                "status", "writepid", "setenv", "setenv-safe")
            val directives = text.lineSequence().map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith(";") }
                .map { it.substringBefore(' ').substringBefore('\t').lowercase().removePrefix("--") }
                .toSet()
            if (directives.any { it in forbidden } || "remote" !in directives || "<ca>" !in directives) false
            else {
                val parser = ConfigParser()
                parser.parseConfig(StringReader(text))
                parser.convertProfile()
                true
            }
        }
    } catch (_: Exception) { false }
}

data class CachedDirectory(val servers: List<VpnServer>, val fetchedAt: Long)

class QualityRepository(private val context: Context) {
    private val store get() = QualityDb.get(context).store()
    private val validatedKeys = mutableSetOf<String>()
    suspend fun record(key: String, ticket: AttemptTicket, result: String, reason: String, elapsed: Long, occurredAt: Long) =
        withContext(Dispatchers.IO) {
            store.add(QualityDb.Attempt().apply {
                configKey = key; network = ticket.network.type; this.result = result
                this.reason = reason; timeMs = occurredAt; startedAt = ticket.wallMs; elapsedMs = elapsed
                attemptId = ticket.generation.orEmpty()
            })
            store.prune(System.currentTimeMillis() - 14 * QualityRanker.DAY)
        }
    suspend fun prune() = withContext(Dispatchers.IO) {
        store.prune(System.currentTimeMillis() - 14 * QualityRanker.DAY)
    }
    suspend fun clearHistory() = withContext(Dispatchers.IO) { store.clearAttempts() }
    suspend fun rank(servers: List<VpnServer>, network: String): List<VpnServerDisplay> =
        withContext(Dispatchers.Default) {
            val now = System.currentTimeMillis()
            val history = withContext(Dispatchers.IO) { store.recent(now - 14 * QualityRanker.DAY) }
                .groupBy { it.configKey }
            servers.map { server ->
                val display = server.toDisplay()
                val api = ((if (server.ping > 0) 30.0 / (1.0 + server.ping / 100.0) else 10.0)
                    + 30.0 * server.speed.coerceAtLeast(0) / (server.speed.coerceAtLeast(0) + 50_000_000.0)
                    + 20.0 * server.uptime.coerceAtLeast(0) / (server.uptime.coerceAtLeast(0) + QualityRanker.DAY.toDouble())
                    + 20.0 * server.score.coerceAtLeast(0) / (server.score.coerceAtLeast(0) + 1_000_000.0))
                val observations = history[ConfigIdentity.key(server)].orEmpty().map {
                    QualityRanker.Observation(it.result, it.network, it.timeMs, it.elapsedMs)
                }
                val rating = QualityRanker.rate(observations, network, now, api)
                display.copy(overallRankScore = rating.points, qualityScore = (rating.points / 100).toFloat(),
                    verificationState = rating.state, successfulAttempts = rating.successes,
                    failedAttempts = rating.failures, lastVerifiedAt = rating.lastMs, failedUntil = rating.failedUntil)
            }.sortedByDescending { it.overallRankScore }
        }
    suspend fun validate(servers: List<VpnServer>): List<VpnServer> = withContext(Dispatchers.IO) {
        // Config identity includes the exact decoded configuration hash. Cache only
        // positive validation for configs already accepted in this process.
        DirectoryPolicy.validPerIp(servers.distinctBy { ConfigIdentity.key(it) }, valid = { server ->
            val key = ConfigIdentity.key(server)
            synchronized(validatedKeys) { key in validatedKeys } ||
                ConfigIdentity.valid(server.openVpnConfigDataBase64).also { valid ->
                    if (valid) synchronized(validatedKeys) {
                        if (validatedKeys.size >= 1024) validatedKeys.clear()
                        validatedKeys.add(key)
                    }
                }
        }, ip = { it.ip }, score = { it.score })
    }
    suspend fun cache(servers: List<VpnServer>) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val rows = servers.map { s ->
            QualityDb.ServerRow().apply {
                key = ConfigIdentity.key(s); fetchedAt = now
                metadata = JSONObject().apply {
                    put("host", s.hostName); put("ip", s.ip); put("score", s.score)
                    put("ping", s.ping); put("speed", s.speed); put("country", s.countryLong)
                    put("code", s.countryShort); put("sessions", s.numVpnSessions); put("uptime", s.uptime)
                    put("users", s.totalUsers); put("traffic", s.totalTraffic); put("log", s.logType)
                    put("operator", s.operator); put("message", s.message)
                }.toString()
            }
        }
        val configs = servers.map { s -> QualityDb.ConfigRow().apply {
            key = ConfigIdentity.key(s); data = s.openVpnConfigDataBase64
        } }
        if (rows.isNotEmpty()) store.replace(rows, configs)
        now
    }
    suspend fun cached(): CachedDirectory = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val rows = store.cachedRows().filter { DirectoryPolicy.usable(it.fetchedAt, now) }
        val servers = rows.mapNotNull { row ->
            try {
                val j = JSONObject(row.metadata)
                val config = row.data
                VpnServer(j.getString("host"), j.getString("ip"), j.getLong("score"),
                    j.getInt("ping"), j.getLong("speed"), j.getString("country"), j.getString("code"),
                    j.getLong("sessions"), j.getLong("uptime"), j.getLong("users"), j.getLong("traffic"),
                    j.getString("log"), j.getString("operator"), j.getString("message"), config)
            } catch (_: Exception) { null }
        }
        CachedDirectory(servers, rows.minOfOrNull { it.fetchedAt } ?: 0L)
    }
}
