package com.payaq.opengatevpn.ui.main

import android.app.Application
import android.os.Handler
import android.os.SystemClock
import android.net.VpnService
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Looper
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.payaq.opengatevpn.data.model.VpnServer
import com.payaq.opengatevpn.data.model.VpnServerDisplay
import com.payaq.opengatevpn.data.model.toDisplay
import com.payaq.opengatevpn.data.remote.VpnGateResult
import com.payaq.opengatevpn.data.repository.VpnRepository
import com.payaq.opengatevpn.data.vpn.VpnManager
import de.blinkt.openvpn.core.ConnectionStatus
import de.blinkt.openvpn.core.VpnStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.payaq.opengatevpn.data.quality.QualityRepository
import com.payaq.opengatevpn.data.quality.NetworkQuality
import com.payaq.opengatevpn.data.quality.ConfigIdentity
import com.payaq.opengatevpn.data.quality.AttemptTicket
import com.payaq.opengatevpn.data.quality.Diagnostics
import com.payaq.opengatevpn.data.quality.DirectoryPolicy
import com.payaq.opengatevpn.data.quality.RetryPolicy
import com.payaq.opengatevpn.data.quality.VerificationPolicy
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Connection states the UI renders. */
enum class ConnectionState {
    SEARCHING_NODES, // Initial app open / gateway search state
    IDLE,            // Optimal gateway ready
    CONNECTING,      // Initial connection attempt
    RECONNECTING,    // Resuming from pause or auto-retrying a dropped tunnel
    CONNECTED,       // Secure encrypted tunnel active
    PAUSED,          // Tunnel paused / suspended
    DISCONNECTED,    // Explicitly disconnected
    ERROR            // Connection failed or server unreachable
}

/** What the user last asked the state machine to do. */
private enum class ConnectionIntent { NONE, CONNECT, SWITCH, RESUME_FROM_PAUSE, AUTO_RETRY, PAUSE, STOP }

/** Classified form of an OpenVPN status callback. */
private enum class VpnEvent { CONNECTED, PROGRESS, AUTH_FAILED, TEARDOWN, OTHER }

enum class SortCriteria {
    SCORE,
    PING,
    SPEED,
    SESSIONS, // Most verified active sessions (reliable nodes)
    OVERALL   // Composite: low ping + high speed + verified active sessions vitality
}

/**
 * A timestamped log entry for the Logs tab.
 */
data class LogEntry(
    val timestamp: Long = System.currentTimeMillis(),
    val event: String,
    val detail: String,
    val id: String = java.util.UUID.randomUUID().toString()
)

class VpnViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = VpnRepository()
    val vpnManager = VpnManager(application)
    private val quality = QualityRepository(application)
    private val appContext = application
    private var verificationJob: Job? = null
    private var verifyingTicket: AttemptTicket? = null
    private var verificationNetwork: com.payaq.opengatevpn.data.quality.NetworkSnapshot? = null
    private var verifiedNetwork: com.payaq.opengatevpn.data.quality.NetworkSnapshot? = null
    private var attemptStartedMs = 0L
    private var sessionTicket: AttemptTicket? = null
    private var sessionStartedMs = 0L
    private var sequenceStartedMs = 0L
    private var sequenceCountry = ""
    private var launchPending = false
    private val tried = mutableSetOf<String>()
    private val cooldown = mutableMapOf<String, Long>()
    private val historyLock = Mutex()
    private val rankLock = Mutex()
    private var directoryFetchedAt = 0L
    private var rankExpiryJob: Job? = null

    private fun startSequence() {
        tried.clear()
        sequenceStartedMs = SystemClock.elapsedRealtime()
        sequenceCountry = selectedServer?.countryShort.orEmpty()
        selectedServer?.let { tried.add(ConfigIdentity.key(it)) }
    }

    private fun cooldownKey(server: VpnServer, network: String) = network + "|" + ConfigIdentity.key(server)

    private fun nextCandidate(): VpnServer? {
        val now = SystemClock.elapsedRealtime()
        cooldown.entries.removeAll { it.value <= now }
        val network = NetworkQuality.snapshot(appContext).type
        val rows = displayServers.mapNotNull { row ->
            val server = serverLookup[row.ip] ?: return@mapNotNull null
            RetryPolicy.Candidate(ConfigIdentity.key(server), server.countryShort, row.overallRankScore,
                row.verificationState == "FAILED" && row.failedUntil > System.currentTimeMillis())
        }
        val cooling = fullServers.filter { cooldown.containsKey(cooldownKey(it, network)) }
            .map { ConfigIdentity.key(it) }.toSet()
        val next = RetryPolicy.next(rows, sequenceCountry, tried, cooling) ?: return null
        return fullServers.firstOrNull { ConfigIdentity.key(it) == next.id }
    }

    private fun finishVerification(reason: String) {
        val ticket = verifyingTicket
        verifyingTicket = null
        verificationNetwork = null
        verificationJob?.cancel()
        if (ticket != null) {
            if (connectionState == ConnectionState.CONNECTED) statusLabel = "VPN CONNECTED · INTERNET UNVERIFIED"
            addLog("VERIFY", "$reason · UNKNOWN")
            recordResult(ticket, "UNKNOWN", reason, ticket.elapsed())
        }
    }

    private fun endSession(reason: String, dropped: Boolean) {
        finishVerification(reason)
        verifiedNetwork = null
        val ticket = sessionTicket ?: return
        sessionTicket = null
        val duration = (SystemClock.elapsedRealtime() - sessionStartedMs).coerceAtLeast(0L)
        val result = if (dropped && NetworkQuality.stillUsable(appContext, ticket.network)) "SESSION_DROP" else "SESSION_END"
        addLog("SESSION", "$result · ${duration}ms · $reason")
        recordResult(ticket, result, reason, duration)
    }

    /** Permission grant or a retry starts exactly one pending connection. */
    fun launchVpn(config: String): Boolean {
        if (connectionState !in listOf(ConnectionState.CONNECTING, ConnectionState.RECONNECTING) ||
            launchPending || config != bestServerConfig) return false
        if (VpnService.prepare(appContext) != null) {
            onPermissionDenied()
            return false
        }
        if (connectAttempts == 0 && activeIntent in listOf(ConnectionIntent.CONNECT, ConnectionIntent.SWITCH))
            sequenceStartedMs = SystemClock.elapsedRealtime()
        if (RetryPolicy.remaining(sequenceStartedMs, SystemClock.elapsedRealtime()) <= 0L) {
            failConnection("Retry budget exceeded", "Connection time budget expired.", "No further attempt launched.")
            return false
        }
        launchPending = true
        attemptStartedMs = SystemClock.elapsedRealtime()
        beginAttempt()
        if (!DirectoryPolicy.usable(directoryFetchedAt, System.currentTimeMillis())) {
            launchPending = false
            failConnection("Server list expired", "Refresh the directory before connecting.", "No expired config launched.")
            return false
        }
        if (!vpnManager.startVpn(config, selectedServer?.let(ConfigIdentity::key), directoryFetchedAt)) {
            launchPending = false
            onLaunchFailed()
            return false
        }
        startConnectionWatchdog()
        return true
    }
    var showFailedServers by mutableStateOf(false)

    private fun recordResult(ticket: AttemptTicket, result: String, reason: String, elapsed: Long) {
        val key = ticket.configKey ?: (listOfNotNull(selectedServer) + fullServers)
            .firstOrNull { it.openVpnConfigDataBase64 == ticket.config }?.let(ConfigIdentity::key) ?: return
        val occurredAt = System.currentTimeMillis()
        viewModelScope.launch {
            try {
                historyLock.withLock {
                    quality.record(key, ticket, result, reason, elapsed, occurredAt)
                }
                rerankCurrent()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { addLog("QUALITY", "History unavailable: " + e.javaClass.simpleName) }
        }
    }

    private fun scheduleRankExpiry() {
        rankExpiryJob?.cancel()
        val now = System.currentTimeMillis()
        val next = displayServers.filter { it.verificationState == "FAILED" && it.failedUntil > now }
            .minOfOrNull { it.failedUntil } ?: return
        rankExpiryJob = viewModelScope.launch {
            delay((next - now).coerceAtLeast(1L) + 50L)
            rankExpiryJob = null
            rerankCurrent()
        }
    }

    private suspend fun rerankCurrent() = rankLock.withLock {
        val snapshot = fullServers
        if (snapshot.isEmpty()) return@withLock
        val network = NetworkQuality.snapshot(appContext)
        val ranked = rankedServers(snapshot, network.type)
        if (snapshot !== fullServers || network != NetworkQuality.snapshot(appContext)) return@withLock
        displayServers = ranked
        scheduleRankExpiry()
        if (isAutoSelectedBest && connectionState in listOf(ConnectionState.IDLE, ConnectionState.DISCONNECTED)) {
            val best = topCandidate()
            selectedServer = best
            bestServerConfig = best?.openVpnConfigDataBase64
        }
    }

    private fun logAttemptStages(ticket: AttemptTicket) {
        val generation = ticket.generation ?: return
        val stages = VpnStatus.getStageTimes(generation)
        if (stages.isEmpty()) return
        val phases = stages.entries.sortedBy { it.value }.joinToString(" · ") {
            "${it.key}=+${(it.value - ticket.startedMs).coerceAtLeast(0L)}ms"
        }
        addLog("PHASES", phases)
    }

    private fun finishFailed(reason: String, attributable: Boolean) {
        val ticket = vpnManager.takeAttempt() ?: return
        val result = if (attributable && NetworkQuality.stillUsable(appContext, ticket.network))
            "FAILURE" else "UNKNOWN"
        val elapsed = ticket.elapsed()
        if (result == "FAILURE") {
            val server = selectedServer
            if (server != null && server.openVpnConfigDataBase64 == ticket.config) {
                cooldown[cooldownKey(server, ticket.network.type)] = SystemClock.elapsedRealtime() + RetryPolicy.COOLDOWN_MS
            }
        }
        logAttemptStages(ticket)
        addLog("TIMING", "Attempt ended after ${elapsed}ms: $reason ($result)")
        recordResult(ticket, result, reason, elapsed)
    }

    private fun verifyConnectedAttempt() {
        val ticket = vpnManager.takeAttempt() ?: return
        sessionTicket = ticket
        sessionStartedMs = SystemClock.elapsedRealtime()
        val elapsed = ticket.elapsed()
        logAttemptStages(ticket)
        addLog("TIMING", "Tunnel established in ${elapsed}ms · sequence=${(sessionStartedMs - sequenceStartedMs).coerceAtLeast(0L)}ms (checking internet)")
        recordResult(ticket, "TUNNEL_ONLY", "Handshake complete", elapsed)
        if (!ticket.selfRouted) {
            statusLabel = "VPN CONNECTED · INTERNET UNVERIFIED"
            addLog("VERIFY", "App excluded by applied split tunneling · UNKNOWN")
            recordResult(ticket, "UNKNOWN", "App excluded by applied split tunneling", elapsed)
            return
        }
        finishVerification("New connection")
        verifyingTicket = ticket
        statusLabel = "VPN CONNECTED · CHECKING INTERNET"
        val probeNetwork = NetworkQuality.snapshot(appContext)
        verificationNetwork = probeNetwork
        val probeStarted = SystemClock.elapsedRealtime()
        verificationJob = viewModelScope.launch {
            val result = NetworkQuality.verify(appContext)
            if (connectionState != ConnectionState.CONNECTED || verifyingTicket !== ticket ||
                sessionTicket !== ticket) return@launch
            val currentNetwork = NetworkQuality.snapshot(appContext)
            val sameNetwork = probeNetwork == currentNetwork
            val valid = VerificationPolicy.acceptsResult(ticket.generation,
                VpnStatus.getSmartGateGeneration(), sameNetwork,
                VerificationPolicy.remaining(probeStarted, SystemClock.elapsedRealtime()))
            verifyingTicket = null
            verificationNetwork = null
            val total = ticket.elapsed()
            val success = valid && result.result == "SUCCESS"
            val reason = if (!valid) "Verification expired or connection changed" else result.reason
            val timing = "DNS=${result.dnsMs ?: "?"}ms HTTPS=${result.httpsMs ?: "?"}ms"
            verifiedNetwork = if (success) currentNetwork else null
            statusLabel = if (success) "VPN INTERNET VERIFIED" else "VPN CONNECTED · INTERNET UNVERIFIED"
            val outcome = if (success) "SUCCESS" else "UNKNOWN"
            addLog("VERIFY", "$reason · ${total}ms · $outcome · $timing · sequence=${(SystemClock.elapsedRealtime() - sequenceStartedMs).coerceAtLeast(0L)}ms")
            // Internet reachability and network-specific learning are distinct. Do not
            // attribute a successful probe to a different or unknown starting network.
            val attributable = ticket.network.validated && ticket.network == currentNetwork
            val recorded = if (success && attributable) "SUCCESS" else "UNKNOWN"
            recordResult(ticket, recorded,
                if (success && !attributable) "Internet verified; starting network uncertain" else reason, total)
        }
    }

    private suspend fun rankedServers(servers: List<VpnServer>, network: String): List<VpnServerDisplay> = try {
        quality.rank(servers, network)
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) {
        addLog("QUALITY", "Ranking unavailable: " + e.javaClass.simpleName)
        servers.map { it.toDisplay() }.sortedByDescending { it.overallRankScore }
    }

    private fun topCandidate(): VpnServer? =
        displayServers.firstOrNull { row ->
            val server = serverLookup[row.ip]
            val network = NetworkQuality.snapshot(appContext).type
            server != null && (row.verificationState != "FAILED" || row.failedUntil <= System.currentTimeMillis()) &&
                (cooldown[cooldownKey(server, network)] ?: 0L) <= SystemClock.elapsedRealtime()
        }?.let { serverLookup[it.ip] }

    // ── UI State ────────────────────────────────────────────────────────────────
    var vpnStatus by mutableStateOf("Searching best servers...")
    var bestServerConfig by mutableStateOf<String?>(null)
    var pendingConfig: String? = null

    /** User-facing detailed error diagnostics for the main screen. */
    var lastErrorHeadline by mutableStateOf<String?>(null)
        private set
    var lastErrorDetail by mutableStateOf<String?>(null)
        private set

    /** Structured connection state for the UI. */
    var connectionState by mutableStateOf(ConnectionState.SEARCHING_NODES)
        private set

    /** Status shown on the badge above the connect button. */
    var statusLabel by mutableStateOf("SCANNING NODES...")
        private set

    /** Label for the current attempt; survives intermediate progress events. */
    private var attemptLabel: String? = null

    /** True while the attempt came from the error banner's RETRY button: single-shot. */
    private var manualSingleShotRetry = false

    /** Full server objects (heavy Base64 configs); never exposed to Compose. */
    private var fullServers: List<VpnServer> = emptyList()

    /** IP → full VpnServer, used when the user taps a server. */
    private var serverLookup: Map<String, VpnServer> = emptyMap()

    /** Lightweight display list safe for LazyColumn diffing. */
    var displayServers by mutableStateOf<List<VpnServerDisplay>>(emptyList())
        private set

    /** The selected active server for connection and display. */
    var selectedServer by mutableStateOf<VpnServer?>(null)
        private set

    /** True if the active server is the top scored auto-selected default gateway. */
    var isAutoSelectedBest by mutableStateOf(true)
        private set

    /** True if background refresh is active. */
    var isRefreshing by mutableStateOf(false)
        private set

    /** Non-null when the last directory fetch failed (or returned nothing usable). */
    var lastLoadError by mutableStateOf<String?>(null)
        private set

    /** Active sort criteria. */
    var activeSort by mutableStateOf(SortCriteria.OVERALL)
        private set

    /** Search query filter. */
    var searchQuery by mutableStateOf("")

    /** Selected country filter. */
    var selectedCountryFilter by mutableStateOf<String?>(null)

    /**
     * Residential-only view: show just the hosts most likely to be a volunteer's
     * home connection (home IPs dodge bot-checks that datacenter IPs attract).
     * When active, entries are ordered most-likely-residential first, best-ranked
     * among equals second.
     */
    var residentialOnly by mutableStateOf(false)

    /** How many of the current nodes are classified as likely-residential. */
    val residentialCount by derivedStateOf {
        displayServers.count { it.isResidential }
    }

    /** Connection logs for the Terminal tab. */
    var connectionLogs by mutableStateOf<List<LogEntry>>(Diagnostics.load(appContext))
        private set

    /** Cached filter+sort so scrolling stays smooth. */
    val filteredServers by derivedStateOf {
        val query = searchQuery.trim()
        val list = displayServers.filter { server ->
            val matchesQuery = if (query.isEmpty()) {
                true
            } else {
                server.countryLong.contains(query, ignoreCase = true) ||
                        server.countryShort.contains(query, ignoreCase = true) ||
                        server.ip.contains(query, ignoreCase = true)
            }
            val matchesCountry = selectedCountryFilter?.let { it == server.countryLong } ?: true
            (showFailedServers || server.verificationState != "FAILED") && (!residentialOnly || server.isResidential) && matchesQuery && matchesCountry
        }
        if (residentialOnly) {
            return@derivedStateOf list.sortedWith(
                compareByDescending<VpnServerDisplay> { it.residentialScore }
                    .thenByDescending { it.overallRankScore }
            )
        }
        when (activeSort) {
            SortCriteria.SCORE -> list.sortedByDescending { it.score }
            SortCriteria.PING -> list.sortedBy { if (it.ping > 0) it.ping else Int.MAX_VALUE }
            SortCriteria.SPEED -> list.sortedByDescending { it.speed }
            SortCriteria.SESSIONS -> list.sortedByDescending { it.numVpnSessions }
            SortCriteria.OVERALL -> list.sortedByDescending { it.overallRankScore }
        }
    }

    /** List of all unique available countries for filtering. */
    val availableCountries by derivedStateOf {
        displayServers.map { it.countryLong }.distinct().sorted()
    }

    /** Country → server count for display badges. */
    val countryServerCounts by derivedStateOf {
        displayServers.groupingBy { it.countryLong }.eachCount()
    }

    /**
     * Search query for the quick-switch sheet, independent from the Servers-tab
     * filters so a leftover filter can't narrow the quick-change list.
     */
    var quickSearchQuery by mutableStateOf("")

    /** Unfiltered-by-tab server list for the quick switch sheet, best-ranked first. */
    val quickChangeServers by derivedStateOf {
        val q = quickSearchQuery.trim()
        val list = if (q.isEmpty()) {
            displayServers
        } else {
            displayServers.filter { server ->
                server.countryLong.contains(q, ignoreCase = true) ||
                        server.countryShort.contains(q, ignoreCase = true) ||
                        server.ip.contains(q, ignoreCase = true) ||
                        server.hostName.contains(q, ignoreCase = true)
            }
        }
        val ranked = list.filter { it.verificationState != "FAILED" }.sortedByDescending { it.overallRankScore }
        // Keep the top-ranked node first so it stays tagged BEST SERVER.
        val bestIp = displayServers.filter { it.verificationState != "FAILED" }.maxByOrNull { it.overallRankScore }?.ip
        if (bestIp == null || ranked.firstOrNull()?.ip == bestIp) {
            ranked
        } else {
            ranked.sortedBy { if (it.ip == bestIp) 0 else 1 } // stable sort keeps rank order
        }
    }

    /** IP of the top-ranked node in the directory. */
    val bestServerIp: String?
        get() = displayServers.filter { it.verificationState != "FAILED" }.maxByOrNull { it.overallRankScore }?.ip

    /** System timestamp (ms) when the current connection was established. 0 if not connected. */
    var connectionStartTime by mutableLongStateOf(0L)
        private set

    // Real telemetry readouts from the tunnel's byte counters.
    var uploadSpeed by mutableStateOf("— Mbps")
        private set
    var downloadSpeed by mutableStateOf("— Mbps")
        private set
    var totalSessionMb by mutableFloatStateOf(0f)
        private set

    // Must exist before any startup coroutine can call transitionTo/stopTelemetry.
    private val trafficMeter = com.payaq.opengatevpn.data.quality.TrafficMeter()
    private var trafficEpoch = 0L
    private var liveTrafficListener: VpnStatus.LiveTrafficListener? = null
    private var visibleActivityCount = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    private var connectionWatchdogJob: Job? = null
    private var retryJob: Job? = null
    private var loadJob: Job? = null
    private var loadGeneration = 0

    // All state transitions funnel through [transitionTo].
    private var activeIntent = ConnectionIntent.NONE
    private var connectAttempts = 0

    /** True once the current attempt produced its first OpenVPN progress event;
     *  lets us tell a dying previous session's teardown from a real failure. */
    private var attemptSawProgress = false

    /** Delayed launch of a switched-to gateway; cancelled if the user acts first. */
    private var switchLaunchJob: Job? = null
    private var reconciledWithRunningService = false
    private var notificationPaused = false
    private var notificationResuming = false

    var pausedElapsedSeconds by mutableLongStateOf(0L)
        private set

    private val networkManager = appContext.getSystemService(ConnectivityManager::class.java)
    private var networkRefreshJob: Job? = null
    private var lastNetwork = NetworkQuality.snapshot(appContext)
    private var networkRegistered = false
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refreshNetwork()
        override fun onLost(network: Network) = refreshNetwork()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = refreshNetwork()
        override fun onLinkPropertiesChanged(network: Network, properties: android.net.LinkProperties) = refreshNetwork()
    }
    private fun refreshNetwork() {
        mainHandler.post {
            val immediate = NetworkQuality.snapshot(appContext)
            if (verifiedNetwork?.let { it != immediate } == true) {
                verifiedNetwork = null
                if (connectionState == ConnectionState.CONNECTED) statusLabel = "VPN CONNECTED · INTERNET UNVERIFIED"
                addLog("VERIFY", "Network changed since last verification · UNKNOWN")
            }
            if (verificationNetwork?.let { it != immediate } == true)
                finishVerification("Underlying network changed")
            networkRefreshJob?.cancel()
            networkRefreshJob = viewModelScope.launch {
                delay(750L)
                val current = NetworkQuality.snapshot(appContext)
                if (current == lastNetwork) return@launch
                val previous = lastNetwork
                lastNetwork = current
                addLog("NETWORK", "${previous.type} → ${current.type}; validated=${current.validated}")
                if (verificationNetwork?.let { it != current } == true)
                    finishVerification("Underlying network changed")
                rerankCurrent()
            }
        }
    }

    private val vpnStateListener = object : VpnStatus.StateListener {
        override fun updateState(state: String?, logmessage: String?, localizedResId: Int,
                                 level: ConnectionStatus?, intent: android.content.Intent?) {
            val origin = VpnStatus.getLastEventGeneration()
            mainHandler.post {
                if (origin == VpnStatus.getSmartGateGeneration())
                    updateVpnStatus(state, logmessage, level)
            }
        }
        override fun setConnectedVPN(uuid: String?) {}
    }


    override fun onCleared() {
        VpnStatus.removeStateListener(vpnStateListener)
        stopTelemetry()
        if (networkRegistered) {
            try { networkManager.unregisterNetworkCallback(networkCallback) } catch (_: Exception) { }
        }
        networkRefreshJob?.cancel()
        rankExpiryJob?.cancel()
        super.onCleared()
    }

    // ── Logging ─────────────────────────────────────────────────────────────────

    /** Add a timestamped log entry, capped at Diagnostics.LIMIT. */
    fun addLog(event: String, detail: String) {
        connectionLogs = (connectionLogs + LogEntry(event = event, detail = detail.take(1000))).takeLast(Diagnostics.LIMIT)
        Diagnostics.save(appContext, connectionLogs)
    }

    /** Clears all terminal logs. */
    fun clearLogs() {
        connectionLogs = emptyList()
        Diagnostics.clearCrash(appContext)
        addLog("SYSTEM", "Terminal console cleared")
    }

    fun exportDiagnostics(): String = buildString {
        appendLine("SmartGate VPN · local diagnostics")
        val format = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.ROOT)
        connectionLogs.forEach { log ->
            appendLine("[${format.format(java.util.Date(log.timestamp))}] [${log.event}] ${log.detail}")
        }
        Diagnostics.lastCrash(appContext)?.let {
            appendLine()
            appendLine("LAST APP CRASH (stack only)")
            appendLine(it)
        }
    }

    // ── State machine core ──────────────────────────────────────────────────────

    /** Single choke point for every state write; owns per-state side effects. */
    private fun transitionTo(newState: ConnectionState, reason: String) {
        val changed = connectionState != newState
        if (newState != ConnectionState.CONNECTED) finishVerification("Connection changed before verification completed")
        connectionState = newState
        when (newState) {
            ConnectionState.CONNECTED -> {
                connectionWatchdogJob?.cancel()
                retryJob?.cancel()
                connectAttempts = 0
                activeIntent = ConnectionIntent.NONE
                lastErrorHeadline = null
                lastErrorDetail = null
                if (connectionStartTime <= 0L) {
                    connectionStartTime =
                        System.currentTimeMillis() - (pausedElapsedSeconds * 1000)
                }
                pausedElapsedSeconds = 0L
                startTelemetry()
            }
            ConnectionState.CONNECTING, ConnectionState.RECONNECTING -> {
                // Watchdog starts only after an actual VPN launch, not during permission or cleanup.
            }
            else -> {
                connectionWatchdogJob?.cancel()
                stopTelemetry()
            }
        }
        // The badge always reflects reality. During an attempt, the specific context
        // label (changing server / retrying n/m) survives progress events; terminal
        // states clear it and show the canonical text for the new state.
        if (newState == ConnectionState.CONNECTING || newState == ConnectionState.RECONNECTING) {
            statusLabel = attemptLabel ?: defaultStatusLabel(newState)
        } else {
            attemptLabel = null
            manualSingleShotRetry = false
            statusLabel = when (newState) {
                // "Optimal gateway ready" is only honest when the card actually shows
                // the auto-picked best node — not after a manual selection.
                ConnectionState.IDLE ->
                    if (isAutoSelectedBest) "OPTIMAL GATEWAY READY" else "GATEWAY READY"
                else -> defaultStatusLabel(newState)
            }
        }
        if (changed) addLog("STATE", "$newState ← $reason")
    }

    /** Canonical badge text for each coarse state; call sites may refine it. */
    private fun defaultStatusLabel(state: ConnectionState): String = when (state) {
        ConnectionState.SEARCHING_NODES -> "SCANNING NODES..."
        ConnectionState.IDLE -> "GATEWAY READY"
        ConnectionState.CONNECTING -> "CONNECTING..."
        ConnectionState.RECONNECTING -> "RECONNECTING..."
        ConnectionState.CONNECTED -> "VPN CONNECTED · INTERNET UNVERIFIED"
        ConnectionState.PAUSED -> "PAUSED · TAP TO RESUME"
        ConnectionState.DISCONNECTED -> "DISCONNECTED"
        ConnectionState.ERROR -> "SERVER UNREACHABLE · TAP TO RETRY"
    }

    private fun logIgnored(action: String) {
        addLog("IGNORED", "$action ignored while $connectionState")
    }

    /** Terminal failure: kill the process, surface honest diagnostics, stop everything. */
    private fun failConnection(headline: String, detail: String, logLine: String) {
        notificationPaused = false
        notificationResuming = false
        finishFailed(headline, false)
        launchPending = false
        pendingConfig = null
        endSession(headline, false)
        connectionWatchdogJob?.cancel()
        retryJob?.cancel()
        switchLaunchJob?.cancel()
        connectAttempts = 0
        activeIntent = ConnectionIntent.NONE
        vpnManager.stopVpn()
        stopTelemetry()
        lastErrorHeadline = headline
        lastErrorDetail = detail
        vpnStatus = headline
        transitionTo(ConnectionState.ERROR, headline)
        addLog("ERROR", logLine)
    }

    private fun beginAttempt() {
        attemptSawProgress = false
    }

    /**
     * Fail over to an untried eligible gateway in the same country, with bounded
     * time and attempt limits. Never weaken authentication or run parallel tunnels.
     */
    private fun scheduleConnectRetry(headline: String, detail: String, dropLogLine: String, attributable: Boolean = false) {
        if (!launchPending && connectionState != ConnectionState.CONNECTED) return
        if (connectionState == ConnectionState.CONNECTED && sessionTicket == null) {
            failConnection(headline, detail, "Untracked recovered session ended; reconnect manually.")
            return
        }
        val wasConnected = connectionState == ConnectionState.CONNECTED
        if (wasConnected) {
            startSequence()
            endSession(headline, true)
        }
        finishFailed(headline, attributable)
        launchPending = false
        connectionWatchdogJob?.cancel()
        if (!NetworkQuality.available(appContext)) {
            failConnection("Network unavailable", "No validated internet connection.", "Retry stopped: network unavailable.")
            return
        }
        if (connectAttempts >= MAX_CONNECT_ATTEMPTS ||
            RetryPolicy.remaining(sequenceStartedMs, SystemClock.elapsedRealtime()) < 2_000L) {
            failConnection(headline, detail, "$dropLogLine Retry budget exhausted.")
            return
        }
        val next = nextCandidate()
        if (next == null) {
            failConnection(headline, detail, "$dropLogLine No more eligible gateways in the selected country.")
            return
        }
        connectAttempts++
        val previous = selectedServer?.ip
        tried.add(ConfigIdentity.key(next))
        activeIntent = ConnectionIntent.AUTO_RETRY
        stopTelemetry()
        connectionStartTime = 0L
        selectedServer = next
        bestServerConfig = next.openVpnConfigDataBase64
        isAutoSelectedBest = next.ip == topCandidate()?.ip
        attemptLabel = "TRYING ANOTHER GATEWAY (${connectAttempts + 1}/${MAX_CONNECT_ATTEMPTS + 1})..."
        vpnStatus = "Switching to ${next.countryLong}..."
        addLog("RETRY", "$dropLogLine Switching $previous → ${next.ip} (attempt ${connectAttempts + 1}/${MAX_CONNECT_ATTEMPTS + 1})")
        transitionTo(ConnectionState.RECONNECTING, "next eligible gateway")
        retryJob?.cancel()
        switchLaunchJob?.cancel()
        vpnManager.stopVpn()
        retryJob = viewModelScope.launch {
            delay(RETRY_BACKOFF_MS)
            if (connectionState != ConnectionState.RECONNECTING || activeIntent != ConnectionIntent.AUTO_RETRY) return@launch
            if (!NetworkQuality.available(appContext) || RetryPolicy.remaining(sequenceStartedMs, SystemClock.elapsedRealtime()) < 1000L) {
                failConnection("Retry stopped", "Network unavailable or time budget exceeded.", "Retry cancelled.")
                return@launch
            }
            addLog("CONNECT", "Launching alternative gateway ${next.ip}")
            launchVpn(next.openVpnConfigDataBase64)
        }
    }

    private fun startConnectionWatchdog() {
        connectionWatchdogJob?.cancel()
        val limit = RetryPolicy.attemptRemaining(attemptStartedMs, sequenceStartedMs, SystemClock.elapsedRealtime())
        connectionWatchdogJob = viewModelScope.launch {
            delay(limit.coerceAtLeast(1L))
            if (launchPending && connectionState in listOf(ConnectionState.CONNECTING, ConnectionState.RECONNECTING)) {
                scheduleConnectRetry("Node Unresponsive (Timeout)",
                    "The selected gateway did not establish a tunnel in time.", "Connection attempt timed out.")
            }
        }
    }

    // ── OpenVPN status callbacks ────────────────────────────────────────────────

    /**
     * Called by the state listener in MainActivity. Decides the next state from the
     * library's typed [ConnectionStatus] level plus the user's current intent — raw
     * string matching is used only to classify which error message to display.
     */
    fun updateVpnStatus(state: String?, logMessage: String?, level: ConnectionStatus?) {
        if (state == "RESUME_EXPIRED") {
            failConnection("Resume expired", "Refresh the directory and connect again.", "Expired engine profile was not resumed.")
            return
        }
        if (state == "SERVICE_DESTROYED") {
            stopRequested("VPN service ended; reconnect manually", false)
            return
        }
        if (state == "RECOVERY_REQUIRED") {
            stopRequested("Previous process ended; reconnect with a fresh directory", false)
            return
        }
        if (state == "USERPAUSE") {
            if (notificationPaused || connectionState !in listOf(ConnectionState.CONNECTED, ConnectionState.SEARCHING_NODES, ConnectionState.RECONNECTING)) return
            notificationPaused = true
            notificationResuming = false
            connectionWatchdogJob?.cancel()
            retryJob?.cancel()
            switchLaunchJob?.cancel()
            launchPending = false
            endSession("Notification pause", false)
            activeIntent = ConnectionIntent.PAUSE
            pausedElapsedSeconds = if (connectionStartTime > 0) ((System.currentTimeMillis() - connectionStartTime) / 1000).coerceAtLeast(0L) else 0L
            transitionTo(ConnectionState.PAUSED, "engine paused by notification")
            statusLabel = "VPN PAUSED · TRAFFIC MAY BE BLOCKED"
            vpnStatus = "Engine paused; normal internet not guaranteed"
            addLog("PAUSED", "Notification paused the engine; no bypass is assumed.")
            return
        }
        if (state == "USER_RESUME") {
            if (!notificationPaused) return
            notificationPaused = false
            notificationResuming = true
            activeIntent = ConnectionIntent.NONE
            launchPending = false
            transitionTo(ConnectionState.RECONNECTING, "engine resume requested")
            vpnStatus = "Resuming existing VPN engine..."
            connectionWatchdogJob?.cancel()
            connectionWatchdogJob = viewModelScope.launch {
                delay(10_000L)
                if (notificationResuming) failConnection("Resume timeout", "VPN engine did not reconnect. Connect again.", "Notification resume expired; no automatic failover.")
            }
            return
        }
        if (notificationPaused || notificationResuming) {
            if (level == ConnectionStatus.LEVEL_NOTCONNECTED && state !in listOf("USER_STOP", "USER_REVOKED")) {
                notificationPaused = false
                notificationResuming = false
                failConnection("Paused VPN ended", "The VPN engine exited. Connect again.", "Paused or resuming engine stopped.")
                return
            }
            if (notificationPaused && state !in listOf("USER_STOP", "USER_REVOKED", "ENGINE_STOP_TIMEOUT")) return
            if (notificationResuming && level == ConnectionStatus.LEVEL_CONNECTED) {
                notificationResuming = false
                transitionTo(ConnectionState.CONNECTED, "existing engine resumed")
                vpnStatus = "VPN resumed · internet unverified"
                addLog("RESUME", "Existing engine resumed; no new attempt success credited.")
                return
            }
            if (notificationResuming && state !in listOf("USER_STOP", "USER_REVOKED", "ENGINE_STOP_TIMEOUT")) return
        }
        // Service-originated user stop/revoke must cancel the retry chain before any
        // following process-exit event. Do not send a second stop command.
        if (state == "USER_STOP" || state == "USER_REVOKED") {
            stopRequested(if (state == "USER_REVOKED") "VPN permission revoked" else "Stopped from notification", false)
            return
        }
        if (state == "ENGINE_STOP_TIMEOUT") {
            stopRequested("Engine termination not confirmed", false)
            lastErrorHeadline = "VPN engine stop timeout"
            lastErrorDetail = "Previous VPN process termination was not confirmed. Check Android VPN status before reconnecting."
            transitionTo(ConnectionState.ERROR, "local engine stop timeout")
            addLog("ERROR", "Engine termination not confirmed; retry cancelled.")
            return
        }
        val event = classifyEvent(state, level)
        if ((launchPending || connectionState == ConnectionState.CONNECTED) && event != VpnEvent.OTHER) {
            addLog("ENGINE", "${state.orEmpty().take(48).filter { it.isLetterOrDigit() || it == '_' }} · ${level?.name ?: event.name}")
        }
        when (event) {
            VpnEvent.CONNECTED -> {
                if (activeIntent == ConnectionIntent.STOP) {
                    // Stray CONNECTED replay from the daemon we just told to die.
                    vpnManager.stopVpn()
                    return
                }
                val reattaching = activeIntent == ConnectionIntent.NONE &&
                    connectionState in listOf(ConnectionState.SEARCHING_NODES, ConnectionState.RECONNECTING)
                if (!launchPending && !reattaching && connectionState != ConnectionState.CONNECTED) return
                if (connectionState == ConnectionState.CONNECTED) return
                if (launchPending && RetryPolicy.attemptRemaining(attemptStartedMs, sequenceStartedMs, SystemClock.elapsedRealtime()) <= 0L) {
                    failConnection("Retry budget exceeded", "Tunnel established after the attempt or sequence deadline.", "Late tunnel result discarded.")
                    return
                }
                launchPending = false
                // Probe only a newly launched attempt; reattached sessions have no ticket.
                val wasRetrying = connectAttempts > 0 || activeIntent == ConnectionIntent.AUTO_RETRY
                transitionTo(ConnectionState.CONNECTED, "handshake complete ($state)")
                verifyConnectedAttempt()
                vpnStatus = "Connected · ${selectedServer?.countryLong ?: "Gateway"}"
                addLog(
                    "CONNECTED",
                    "VPN tunnel established → ${selectedServer?.countryLong ?: "?"} (${selectedServer?.ip ?: "?"})" +
                            if (wasRetrying) " — succeeded on retry." else "."
                )
            }

            VpnEvent.PROGRESS -> {
                // Progress events are only meaningful during an active attempt;
                // stray events while idle/paused/stopped are informational noise.
                val attemptInProgress = activeIntent !in listOf(
                    ConnectionIntent.NONE,
                    ConnectionIntent.PAUSE,
                    ConnectionIntent.STOP
                ) || connectionState == ConnectionState.CONNECTING ||
                        connectionState == ConnectionState.RECONNECTING
                if (!attemptInProgress || !launchPending) return
                // While the switch settle delay is running, NOTHING has been launched
                // yet — any progress event here belongs to the dying previous session
                // and must not mark this attempt as started nor cancel the launch.
                // This attempt is demonstrably alive — a teardown from now on is
                // ITS failure, not a previous session's goodbye.
                attemptSawProgress = true
                val target = when {
                    activeIntent == ConnectionIntent.RESUME_FROM_PAUSE ->
                        ConnectionState.RECONNECTING
                    connectionState == ConnectionState.RECONNECTING ->
                        ConnectionState.RECONNECTING
                    else -> ConnectionState.CONNECTING
                }
                // The restart is demonstrably underway — its own failures must surface.
                if (activeIntent == ConnectionIntent.SWITCH ||
                    activeIntent == ConnectionIntent.RESUME_FROM_PAUSE ||
                    activeIntent == ConnectionIntent.AUTO_RETRY
                ) {
                    activeIntent = ConnectionIntent.NONE
                }
                transitionTo(target, state.orEmpty().take(48))
            }

            VpnEvent.AUTH_FAILED -> {
                if (!launchPending || !attemptSawProgress ||
                    activeIntent == ConnectionIntent.STOP || activeIntent == ConnectionIntent.PAUSE) return
                // Handshake failures are a server fault like any other — they go
                // through the SAME retry chain as timeouts, so every connection
                // gets an identical number of attempts before the banner appears.
                scheduleConnectRetry(
                    "Handshake Rejected by Gateway",
                    "The volunteer host at ${selectedServer?.ip ?: "remote"} rejected authentication or the TLS handshake (${state ?: "AUTH_FAILED"}).",
                    "Authentication failed: ${state ?: "AUTH_FAILED"}.",
                    attributable = true
                )
            }

            VpnEvent.TEARDOWN -> {
                when (activeIntent) {
                    // Expected consequence of a user action or of the restart/retry in flight.
                    ConnectionIntent.STOP,
                    ConnectionIntent.PAUSE,
                    ConnectionIntent.SWITCH,
                    ConnectionIntent.RESUME_FROM_PAUSE,
                    ConnectionIntent.AUTO_RETRY -> return
                    else -> {}
                }
                when (connectionState) {
                    ConnectionState.CONNECTED -> scheduleConnectRetry(
                        "Tunnel Dropped by Gateway",
                        "The remote relay at ${selectedServer?.ip ?: "gateway"} terminated the tunnel unexpectedly.",
                        "Remote server dropped the connection."
                    )
                    ConnectionState.CONNECTING, ConnectionState.RECONNECTING -> {
                        if (!attemptSawProgress) {
                            // The current process has reported NOTHING yet — an OpenVPN
                            // process always emits progress before it can die, so this
                            // teardown belongs to the PREVIOUS session (e.g. the gateway
                            // we just disconnected from during a switch). Not evidence
                            // that the new server is unreachable.
                            addLog("IGNORED", "Teardown ($state) before first progress of this attempt — previous session's exit.")
                            return
                        }
                        scheduleConnectRetry(
                            "Gateway Unreachable",
                            "The volunteer host at ${selectedServer?.ip ?: "gateway"} closed the connection before a tunnel could be established (${state ?: "process exited"}).",
                            "Connection attempt failed: ${state ?: "process exited"}."
                        )
                    }
                    else -> return // Idle noise; nothing to react to.
                }
            }

            VpnEvent.OTHER -> return
        }
    }

    private fun classifyEvent(state: String?, level: ConnectionStatus?): VpnEvent {
        // Prefer the typed level; fall back to string matching only when absent.
        return when (level) {
            ConnectionStatus.LEVEL_CONNECTED -> VpnEvent.CONNECTED
            ConnectionStatus.LEVEL_AUTH_FAILED -> VpnEvent.AUTH_FAILED
            ConnectionStatus.LEVEL_NOTCONNECTED -> VpnEvent.TEARDOWN
            ConnectionStatus.LEVEL_START,
            ConnectionStatus.LEVEL_CONNECTING_SERVER_REPLIED,
            ConnectionStatus.LEVEL_CONNECTING_NO_SERVER_REPLY_YET,
            ConnectionStatus.LEVEL_WAITING_FOR_USER_INPUT,
            ConnectionStatus.LEVEL_NONETWORK -> VpnEvent.PROGRESS
            null -> classifyEventFromString(state)
            else -> VpnEvent.OTHER // LEVEL_VPNPAUSED etc. — library soft-pause, unused here.
        }
    }

    private fun classifyEventFromString(state: String?): VpnEvent {
        if (state == null) return VpnEvent.OTHER
        val upper = state.uppercase()
        return when {
            upper.contains("AUTH_FAILED") -> VpnEvent.AUTH_FAILED
            upper.contains("NOPROCESS") ||
                    upper.contains("EXITING") ||
                    upper.contains("DISCONNECTED") ||
                    upper.contains("NOTCONNECTED") -> VpnEvent.TEARDOWN
            upper == "CONNECTED" -> VpnEvent.CONNECTED
            upper.contains("RECONNECTING") ||
                    upper.contains("CONNECTING") ||
                    upper.contains("WAIT") ||
                    upper.contains("AUTH") ||
                    upper.contains("GET_CONFIG") ||
                    upper.contains("ASSIGN_IP") ||
                    upper.contains("RESOLVE") ||
                    upper.contains("TCP_CONNECT") -> VpnEvent.PROGRESS
            else -> VpnEvent.OTHER
        }
    }

    // ── Server directory loading ────────────────────────────────────────────────

    fun loadServers() {
        val gen = ++loadGeneration
        loadJob?.cancel() // never let two fetches race; stale results are discarded below
        loadJob = viewModelScope.launch {
            val isTunnelActive = (connectionState == ConnectionState.CONNECTED ||
                    connectionState == ConnectionState.CONNECTING ||
                    connectionState == ConnectionState.RECONNECTING ||
                    connectionState == ConnectionState.PAUSED)
            val isColdStart = (selectedServer == null)

            if (!isTunnelActive && connectionState != ConnectionState.ERROR &&
                connectionState != ConnectionState.DISCONNECTED
            ) {
                transitionTo(ConnectionState.SEARCHING_NODES, "refreshing directory")
            }
            addLog("FETCH", "Querying VPN Gate public directory...")

            isRefreshing = true
            try {
                val startTime = System.currentTimeMillis()
                if (isColdStart && !isTunnelActive) {
                    val cached = try { quality.cached() }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                    if (cached != null && cached.servers.isNotEmpty() && gen == loadGeneration) {
                        applyFetchedServers(VpnGateResult.Success(cached.servers), 0, false, cached.fetchedAt, gen)
                        addLog("CACHE", if (DirectoryPolicy.stale(cached.fetchedAt, System.currentTimeMillis()))
                            "Showing stale saved directory while refreshing" else "Showing saved directory while refreshing")
                    }
                }
                val result = repository.getServers()
                val fetchDurationMs = System.currentTimeMillis() - startTime

                if (gen != loadGeneration) return@launch // a newer refresh superseded this one
                isRefreshing = false

                when (result) {
                    is VpnGateResult.Success -> {
                        val valid = quality.validate(result.servers)
                        if (gen != loadGeneration) return@launch
                        if (valid.isNotEmpty()) {
                            val fetchedAt = try { quality.cache(valid) }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) {
                                addLog("CACHE", "Save failed: " + e.javaClass.simpleName)
                                System.currentTimeMillis()
                            }
                            if (gen != loadGeneration) return@launch
                            val tunnelNow = connectionState in listOf(ConnectionState.CONNECTED,
                                ConnectionState.CONNECTING, ConnectionState.RECONNECTING, ConnectionState.PAUSED)
                            applyFetchedServers(VpnGateResult.Success(valid, result.servers.size - valid.size),
                                fetchDurationMs, tunnelNow, fetchedAt, gen)
                        } else {
                            lastLoadError = "No valid configurations in refreshed directory"
                            if (displayServers.isEmpty() && connectionState == ConnectionState.SEARCHING_NODES)
                                transitionTo(ConnectionState.ERROR, "no valid configurations")
                            addLog("ERROR", "Directory has no usable configurations; kept existing cache")
                        }
                    }
                    is VpnGateResult.EmptyFeed -> {
                        lastLoadError = "Directory reachable but contained no usable servers"
                        if (!isTunnelActive && connectionState == ConnectionState.SEARCHING_NODES) {
                            transitionTo(ConnectionState.ERROR, "empty directory feed")
                        }
                        addLog(
                            "ERROR",
                            "Directory answered in ${fetchDurationMs}ms but contained 0 usable OpenVPN nodes. Try refreshing."
                        )
                    }
                    is VpnGateResult.NetworkError -> {
                        lastLoadError = "Could not reach vpngate.net — check internet connectivity"
                        if (!isTunnelActive && connectionState == ConnectionState.SEARCHING_NODES) {
                            transitionTo(ConnectionState.ERROR, "directory fetch failed")
                        }
                        val causeDesc = result.cause?.let { " (${it.javaClass.simpleName})" } ?: ""
                        if (isTunnelActive) {
                            addLog("ERROR", "Refresh failed$causeDesc after ${fetchDurationMs}ms — tunnel unaffected.")
                        } else {
                            addLog(
                                "ERROR",
                                "API request failed$causeDesc after ${fetchDurationMs}ms. Check internet connectivity, then refresh."
                            )
                        }
                    }
                }

                reconcileWithRunningService()
            } finally {
                if (gen == loadGeneration) isRefreshing = false
            }
        }
    }

    private suspend fun applyFetchedServers(
        result: VpnGateResult.Success,
        fetchDurationMs: Long,
        isTunnelActive: Boolean,
        fetchedAt: Long,
        generation: Int
    ) = rankLock.withLock {
        if (generation != loadGeneration) return@withLock
        val fetched = result.servers.distinctBy { it.ip }
        val network = NetworkQuality.snapshot(appContext)
        val ranked = rankedServers(fetched, network.type)
        if (generation != loadGeneration) return@withLock
        lastLoadError = null
        directoryFetchedAt = fetchedAt
        fullServers = fetched
        serverLookup = fetched.associateBy { it.ip }
        displayServers = if (network == NetworkQuality.snapshot(appContext)) ranked else
            fetched.map { it.toDisplay() }.sortedByDescending { it.overallRankScore }
        scheduleRankExpiry()
        if (network != NetworkQuality.snapshot(appContext)) viewModelScope.launch { rerankCurrent() }

        val currentActiveIp = selectedServer?.ip
        val currentInFetched = currentActiveIp?.let { serverLookup[it] }

        if (isTunnelActive || connectionState in listOf(ConnectionState.CONNECTED, ConnectionState.CONNECTING,
                ConnectionState.RECONNECTING, ConnectionState.PAUSED)) {
            // Preserve the running connection's profile exactly: refresh must never
            // swap the config a pause/resume would later reuse mid-tunnel.
            addLog(
                "READY",
                "Directory updated in ${fetchDurationMs}ms — ${fetched.size} nodes " +
                        "(${result.duplicatesRemoved} duplicate rows skipped). Active tunnel preserved."
            )
        } else {
            if (selectedServer == null || currentInFetched == null || isAutoSelectedBest) {
                val best = topCandidate()
                selectedServer = best
                bestServerConfig = best?.openVpnConfigDataBase64
                isAutoSelectedBest = true
            } else {
                selectedServer = currentInFetched
                bestServerConfig = currentInFetched.openVpnConfigDataBase64
                isAutoSelectedBest = (currentInFetched.ip == topCandidate()?.ip)
            }
            // A successful fetch resolves both the initial search and a prior
            // fetch-error state (e.g. the Servers-tab retry path).
            if (connectionState == ConnectionState.SEARCHING_NODES ||
                connectionState == ConnectionState.ERROR
            ) {
                lastErrorHeadline = null
                lastErrorDetail = null
                transitionTo(ConnectionState.IDLE, "directory ready")
            }
            vpnStatus = "Gateway: ${selectedServer?.countryLong} (${selectedServer?.ip})"
        }
        val best = displayServers.maxByOrNull { it.overallRankScore }
        addLog(
            "READY",
            "${fetched.size} usable nodes analyzed in ${fetchDurationMs}ms " +
                    "(top pick: ${best?.countryLong ?: "?"} · ${best?.ping ?: "?"}ms). Directory updated."
        )
    }

    /**
     * If the service was resurrected by START_STICKY while no UI existed, adopt the
     * live tunnel instead of pretending we're idle. Runs once per process.
     */
    private fun reconcileWithRunningService() {
        if (reconciledWithRunningService) return
        reconciledWithRunningService = true
        if (VpnStatus.isSmartGateConnected() &&
            connectionState in listOf(
                ConnectionState.IDLE,
                ConnectionState.SEARCHING_NODES,
                ConnectionState.DISCONNECTED
            )
        ) {
            selectedServer = null
            bestServerConfig = null
            transitionTo(ConnectionState.CONNECTED, "existing tunnel; server identity unknown")
            vpnStatus = "Existing VPN tunnel · internet unverified"
            addLog("SYSTEM", "Existing service connected; no restored attempt history.")
        }
    }

    /** Retrieve the full VpnServer (with config) by IP. Used only on tap. */
    fun getFullServer(ip: String): VpnServer? = serverLookup[ip]

    fun selectServer(server: VpnServer) {
        selectedServer = server
        bestServerConfig = server.openVpnConfigDataBase64
        isAutoSelectedBest = (server.ip == topCandidate()?.ip)

        // Picking a server clears any prior error or paused session bookkeeping.
        if (connectionState == ConnectionState.ERROR) {
            lastErrorHeadline = null
            lastErrorDetail = null
            transitionTo(ConnectionState.IDLE, "error cleared by server selection")
        }

        if (connectionState == ConnectionState.PAUSED) {
            if (notificationPaused) vpnManager.stopVpn()
            notificationPaused = false
            notificationResuming = false
            activeIntent = ConnectionIntent.NONE
            pausedElapsedSeconds = 0L
            connectionStartTime = 0L
            transitionTo(ConnectionState.IDLE, "paused session replaced by selection")
            vpnManager.clearActiveConfig()
        }

        vpnStatus = "Selected: ${server.countryLong} (${server.ip})"
        addLog("SELECT", "${server.countryLong} (${server.ip}) — ${server.ping}ms")
    }

    fun setSortCriteria(sort: SortCriteria) {
        activeSort = sort
    }

    /**
     * Dedicated first-class action to switch servers seamlessly,
     * whether currently CONNECTED, CONNECTING, RECONNECTING, PAUSED, or IDLE.
     */
    fun onServerSwitchRequested(newServer: VpnServer, onStartConnection: (String) -> Unit) {
        val wasActive = (connectionState == ConnectionState.CONNECTED ||
                connectionState == ConnectionState.CONNECTING ||
                connectionState == ConnectionState.RECONNECTING ||
                connectionState == ConnectionState.PAUSED)

        if (wasActive && selectedServer?.ip == newServer.ip) {
            logIgnored("switch to already-active node")
            return
        }

        notificationResuming = false
        val previousIp = selectedServer?.ip ?: "?"
        vpnManager.takeAttempt()?.let { recordResult(it, "UNKNOWN", "User switched servers", it.elapsed()) }
        endSession("User switched servers", false)
        launchPending = false
        pendingConfig = null
        selectServer(newServer)

        if (wasActive) {
            retryJob?.cancel()
            switchLaunchJob?.cancel()
            connectAttempts = 0
            startSequence()
            activeIntent = ConnectionIntent.SWITCH
            lastErrorHeadline = null
            lastErrorDetail = null
            connectionStartTime = 0L
            pausedElapsedSeconds = 0L
            totalSessionMb = 0f
            stopTelemetry()

            // Phase 1 — tear down whatever is running. Its exit events land while the
            // SWITCH intent still owns them, so they can never read as a new failure.
            addLog("SWITCH", "Disconnecting current gateway ($previousIp)...")
            vpnManager.stopVpn()

            attemptLabel = "CHANGING SERVER → ${newServer.countryLong.uppercase()}..."
            transitionTo(ConnectionState.CONNECTING, "user switch → ${newServer.ip}")
            vpnStatus = "Switching to ${newServer.countryLong}..."

            // Phase 2 — launch the new gateway only after the old daemon has died.
            switchLaunchJob = viewModelScope.launch {
                delay(SWITCH_SETTLE_MS)
                if (connectionState != ConnectionState.CONNECTING ||
                    activeIntent != ConnectionIntent.SWITCH
                ) {
                    return@launch // user stopped / switched elsewhere meanwhile
                }
                beginAttempt()
                addLog(
                    "SWITCH",
                    "Connecting new gateway → ${newServer.countryLong} (${newServer.ip}) · ${newServer.ping}ms · ${newServer.numVpnSessions} sessions..."
                )
                onStartConnection(newServer.openVpnConfigDataBase64)
            }
        }
    }

    // ── Button Actions ──────────────────────────────────────────────────────────

    /**
     * Arms the next connect as a single-shot retry (error banner's RETRY button):
     * exactly one attempt, no automatic follow-ups — a failure lands straight back
     * on the error banner with its buttons. The flag survives the permission-dialog
     * continuation call to [onConnectRequested] and is cleared by any terminal state.
     */
    fun prepareManualRetry() {
        if (connectionState != ConnectionState.ERROR || bestServerConfig == null) {
            logIgnored("manual retry")
            return
        }
        manualSingleShotRetry = true
        attemptLabel = "RETRYING CONNECTION..."
    }

    fun onConnectRequested(): Boolean {
        val allowed = connectionState in listOf(
            ConnectionState.IDLE,
            ConnectionState.DISCONNECTED,
            ConnectionState.ERROR,
            ConnectionState.PAUSED
        )

        if (!allowed) {
            logIgnored("connect")
            return false
        }

        if (connectionState == ConnectionState.PAUSED) {
            // A stored pause session is about to be replaced — clear it cleanly.
            vpnManager.stopVpn()
        }
        notificationPaused = false
        notificationResuming = false

        retryJob?.cancel()
        switchLaunchJob?.cancel()
        activeIntent = ConnectionIntent.CONNECT
        lastErrorHeadline = null
        lastErrorDetail = null
        connectionStartTime = 0L
        pausedElapsedSeconds = 0L
        totalSessionMb = 0f
        // A banner-initiated retry is single-shot: preset attempts to the max so the
        // first failure exhausts them immediately instead of auto-retrying again.
        connectAttempts = if (manualSingleShotRetry) MAX_CONNECT_ATTEMPTS else 0
        launchPending = false
        startSequence()
        beginAttempt()
        transitionTo(ConnectionState.CONNECTING, "user connect")
        vpnStatus = "Connecting to ${selectedServer?.countryLong ?: "Gateway"}..."
        addLog(
            "CONNECT",
            "Initiating tunnel → ${selectedServer?.countryLong ?: "?"} (${selectedServer?.ip ?: "?"}) · ${selectedServer?.ping ?: "?"}ms..."
        )
        return true
    }

    /** Config parse/launch failed inside VpnManager — report immediately, don't wait out the watchdog. */
    fun onLaunchFailed() {
        failConnection(
            "Failed to Start Tunnel",
            "OpenGate could not launch the OpenVPN process for ${selectedServer?.ip ?: "the selected gateway"}. The server's configuration may be invalid.",
            "Tunnel launch failed — configuration rejected. Please choose another server."
        )
    }

    /** The user denied (or dismissed) the system VPN permission dialog. */
    fun onPermissionDenied() {
        pendingConfig = null
        if (connectionState in listOf(ConnectionState.CONNECTING, ConnectionState.RECONNECTING)) {
            failConnection(
                "Permission Required",
                "OpenGate needs the Android VPN permission to open an encrypted tunnel. Grant it and try again.",
                "VPN permission denied by user."
            )
            statusLabel = "VPN PERMISSION REQUIRED"
        } else {
            addLog("IGNORED", "VPN permission denied outside a connection attempt.")
        }
    }

    fun onPauseClicked() {
        if (connectionState != ConnectionState.CONNECTED) {
            logIgnored("pause")
            return
        }
        activeIntent = ConnectionIntent.PAUSE
        endSession("User paused", false)
        launchPending = false
        connectionWatchdogJob?.cancel()
        retryJob?.cancel()
        if (connectionStartTime > 0L) {
            pausedElapsedSeconds = (System.currentTimeMillis() - connectionStartTime) / 1000
        }
        if (!vpnManager.pauseVpn()) {
            failConnection("Pause failed", "Unable to request VPN stop.", "Pause command failed.")
            return
        }
        transitionTo(ConnectionState.PAUSED, "user pause")
        vpnStatus = "Pause requested · tunnel stopping"
        addLog("PAUSED", "Tunnel stop requested. Android lockdown or network conditions may block traffic.")
    }

    fun onResumeClicked() {
        if (connectionState != ConnectionState.PAUSED) {
            logIgnored("resume")
            return
        }
        if (notificationPaused) {
            if (!DirectoryPolicy.usable(directoryFetchedAt, System.currentTimeMillis()) || !vpnManager.resumeNotificationPause()) {
                failConnection("Resume unavailable", "Refresh the directory and connect again.", "Notification resume rejected.")
            }
            return
        }
        retryJob?.cancel()
        connectAttempts = 0
        activeIntent = ConnectionIntent.RESUME_FROM_PAUSE
        startSequence()
        launchPending = true
        beginAttempt()
        attemptLabel = null
        transitionTo(ConnectionState.RECONNECTING, "user resume")
        vpnStatus = "Reconnecting to ${selectedServer?.countryLong}..."
        addLog("RESUME", "Resuming tunnel → ${selectedServer?.countryLong ?: "?"} (${selectedServer?.ip ?: "?"}) after ${pausedElapsedSeconds}s pause...")
        if (VpnService.prepare(appContext) != null) {
            onPermissionDenied()
            return
        }
        if (!DirectoryPolicy.usable(directoryFetchedAt, System.currentTimeMillis())) {
            failConnection("Server list expired", "Refresh the directory before resuming.", "Expired cached profile not resumed.")
            return
        }
        attemptStartedMs = SystemClock.elapsedRealtime()
        if (!vpnManager.resumeVpn(bestServerConfig, selectedServer?.let(ConfigIdentity::key), directoryFetchedAt)) {
            // No stored session survived (e.g., process death) — fail honestly now
            // instead of showing RECONNECTING until the watchdog fires.
            failConnection(
                "Paused Session Expired",
                "The paused tunnel session was lost and cannot be resumed. Please connect again.",
                "Resume failed: no stored session. Please connect again."
            )
        } else startConnectionWatchdog()
    }

    fun onStopClicked() {
        if (connectionState !in listOf(
                ConnectionState.CONNECTED,
                ConnectionState.CONNECTING,
                ConnectionState.RECONNECTING,
                ConnectionState.PAUSED,
                ConnectionState.ERROR
            )
        ) {
            logIgnored("stop")
            return
        }
        stopRequested("User stopped", true)
    }

    private fun stopRequested(reason: String, dispatchStop: Boolean) {
        notificationPaused = false
        notificationResuming = false
        retryJob?.cancel()
        switchLaunchJob?.cancel()
        connectionWatchdogJob?.cancel()
        connectAttempts = 0
        activeIntent = ConnectionIntent.STOP
        vpnManager.takeAttempt()?.let { recordResult(it, "UNKNOWN", reason, it.elapsed()) }
        endSession(reason, false)
        launchPending = false
        pendingConfig = null
        connectionStartTime = 0L
        pausedElapsedSeconds = 0L
        totalSessionMb = 0f
        if (dispatchStop) vpnManager.stopVpn() else vpnManager.clearActiveConfig()
        stopTelemetry()
        transitionTo(ConnectionState.DISCONNECTED, reason)
        if (isAutoSelectedBest) {
            val best = topCandidate()
            selectedServer = best
            bestServerConfig = best?.openVpnConfigDataBase64
        }
        vpnStatus = "Disconnected / Stopped"
        addLog("STOP", "$reason · retry cancelled; service termination requested.")
    }

    // ── Telemetry (real tunnel counters — never simulated) ──────────────────────

    /**
     * Receives live timestamped cumulative counters from the library. The first
     * sample sets a baseline; rates require two valid samples of the same generation.
     */

    fun onUiStarted() {
        visibleActivityCount++
        if (visibleActivityCount == 1 && connectionState == ConnectionState.CONNECTED) startTelemetry()
    }

    fun onUiStopped() {
        visibleActivityCount = (visibleActivityCount - 1).coerceAtLeast(0)
        if (visibleActivityCount == 0) stopTelemetry()
    }

    private fun startTelemetry() {
        stopTelemetry()
        if (visibleActivityCount == 0) return
        val epoch = trafficEpoch
        val listener = VpnStatus.LiveTrafficListener { generation, received, sent, timestamp ->
            mainHandler.post {
                if (visibleActivityCount == 0 || epoch != trafficEpoch || connectionState != ConnectionState.CONNECTED ||
                    !VpnStatus.isSmartGateGeneration(generation)) return@post
                val reading = trafficMeter.sample(received, sent, timestamp) ?: return@post
                downloadSpeed = reading.downloadMbps?.let { String.format(java.util.Locale.ROOT, "%.1f Mbps", it) } ?: "— Mbps"
                uploadSpeed = reading.uploadMbps?.let { String.format(java.util.Locale.ROOT, "%.1f Mbps", it) } ?: "— Mbps"
                totalSessionMb = reading.totalMiB.toFloat()
            }
        }
        liveTrafficListener = listener
        VpnStatus.addLiveTrafficListener(listener)
    }

    private fun stopTelemetry() {
        trafficEpoch++
        liveTrafficListener?.let { VpnStatus.removeLiveTrafficListener(it) }
        liveTrafficListener = null
        trafficMeter.reset()
        uploadSpeed = "— Mbps"
        downloadSpeed = "— Mbps"
        totalSessionMb = 0f
    }

    // Keep startup last: Main.immediate may execute loadServers synchronously.
    init {
        Diagnostics.installCrashRecorder(appContext)
        val recovery = appContext.getSharedPreferences("smartgate_recovery", android.content.Context.MODE_PRIVATE)
        if (VpnStatus.getSmartGateGeneration() == null && recovery.getBoolean("in_flight", false)) {
            recovery.edit().remove("in_flight").apply()
            addLog("RECOVERY", "Prior VPN process did not confirm shutdown. No old connection restored; reconnect explicitly.")
        }
        if (Diagnostics.lastCrash(appContext) != null)
            addLog("SYSTEM", "Previous app crash recorded. Export diagnostics to inspect it.")
        try {
            networkManager.registerNetworkCallback(NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), networkCallback)
            networkRegistered = true
        } catch (_: Exception) { }
        VpnStatus.addStateListener(vpnStateListener)
        viewModelScope.launch {
            try { quality.prune() } catch (e: CancellationException) { throw e } catch (_: Exception) { }
        }
        loadServers()
    }

    companion object {
        // Application context only. Survives Activity destruction, not process death.
        // This is an intermediate step toward a service-owned controller.
        private var processController: VpnViewModel? = null
        @Synchronized fun forProcess(application: Application): VpnViewModel =
            processController ?: VpnViewModel(application).also { processController = it }

        /** Extra attempts after the first one before surfacing a hard error banner. */
        private const val MAX_CONNECT_ATTEMPTS = RetryPolicy.MAX_ATTEMPTS - 1

        /** Wait between retry attempts — long enough to let the old process die cleanly. */
        private const val RETRY_BACKOFF_MS = 1_000L

        /**
         * After disconnecting one gateway, wait this long before launching the next so
         * the old daemon's exit events land while SWITCH intent still owns them and can
         * never be misread as the new server failing.
         */
        private const val SWITCH_SETTLE_MS = 2_000L
    }
}
