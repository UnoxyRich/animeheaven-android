package me.animeheaven.android.data.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.animeheaven.android.data.cache.LruCacheMap
import me.animeheaven.android.data.local.AppSettingsStore
import me.animeheaven.android.data.model.PreloadMode
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

class CachedDns(
    private val ttlMs: Long = DEFAULT_DNS_TTL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val delegate: Dns = Dns.SYSTEM
) : Dns {
    private data class Entry(
        val addresses: List<InetAddress>,
        val resolvedAtMs: Long,
        val generation: Long
    )

    @Volatile
    private var networkGeneration: Long = 0L

    private val cache = LruCacheMap<String, Entry>(128)

    override fun lookup(hostname: String): List<InetAddress> {
        val key = hostname.lowercase()
        val now = clockMs()
        val currentGen = networkGeneration
        val cached = cache[key]
        if (cached != null &&
            cached.generation == currentGen &&
            (now - cached.resolvedAtMs) in 0 until ttlMs
        ) {
            return cached.addresses
        }
        return try {
            val fresh = delegate.lookup(hostname)
            if (fresh.isNotEmpty() && networkGeneration == currentGen) {
                cache[key] = Entry(fresh, now, currentGen)
            }
            fresh
        } catch (err: UnknownHostException) {
            cached?.takeIf {
                it.generation == currentGen &&
                    networkGeneration == currentGen &&
                    (now - it.resolvedAtMs) in 0 until (ttlMs + STALE_FALLBACK_GRACE_MS)
            }?.addresses ?: throw err
        }
    }

    fun onNetworkChanged(newGeneration: Long) {
        networkGeneration = newGeneration
        cache.clear()
    }

    fun clear() {
        cache.clear()
    }

    companion object {
        const val DEFAULT_DNS_TTL_MS = 2 * 60_000L
        const val STALE_FALLBACK_GRACE_MS = 60_000L
    }
}

enum class NetworkTransport {
    WIFI,
    CELLULAR,
    ETHERNET,
    VPN_UNMETERED,
    VPN_METERED,
    OTHER,
    NONE
}

data class NetworkSnapshot(
    val isOnline: Boolean,
    val isValidated: Boolean,
    val isMetered: Boolean,
    val isVpn: Boolean,
    val transport: NetworkTransport,
    val networkHandle: Long,
    val dnsFingerprint: Int,
    val generation: Long
)

data class NetworkTransition(
    val snapshot: NetworkSnapshot,
    val routeChanged: Boolean,
    val cameOnline: Boolean,
    val becameUnmetered: Boolean,
    val becameMetered: Boolean
)

class NetworkPolicy internal constructor(
    private val connectivityManager: ConnectivityManager?,
    private val preloadModeProvider: () -> PreloadMode,
    private val allowLargeCellularBufferProvider: () -> Boolean,
    private val dns: CachedDns? = null,
    private val offlineDebounceMs: Long = OFFLINE_DEBOUNCE_MS,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    initialSnapshotOverride: NetworkSnapshot? = null,
    registerCallback: Boolean = true
) {
    constructor(
        context: Context,
        settingsStore: AppSettingsStore,
        dns: CachedDns? = null
    ) : this(
        connectivityManager = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager,
        preloadModeProvider = { settingsStore.settings.value.preloadMode },
        allowLargeCellularBufferProvider = { settingsStore.settings.value.allowLargeCellularBuffer },
        dns = dns,
        registerCallback = true
    )

    private val stateLock = Any()

    @Volatile
    private var activeNetwork: Network? = null

    @Volatile
    private var activeNetworkId: Long = NO_NETWORK_HANDLE

    @Volatile
    private var isTransitioning: Boolean = false

    private var offlineDebounceJob: Job? = null

    private var lastOnlineHandle: Long = NO_NETWORK_HANDLE
    private var lastOnlineVpn: Boolean = false
    private var lastOnlineTransport: NetworkTransport = NetworkTransport.NONE
    private var lastOnlineDnsFingerprint: Int = 0

    private val initialSnap: NetworkSnapshot = initialSnapshotOverride ?: probeInitialSnapshot()

    @Volatile
    private var cachedMetered: Boolean = initialSnap.isMetered

    private val _snapshotFlow = MutableStateFlow(initialSnap)
    val snapshotFlow: StateFlow<NetworkSnapshot> = _snapshotFlow.asStateFlow()

    private val _onlineReadyFlow = MutableStateFlow(initialSnap.isOnline)

    private val _initialPathReady = MutableStateFlow(
        connectivityManager == null ||
            initialSnapshotOverride != null ||
            initialSnap.networkHandle != NO_NETWORK_HANDLE
    )

    private val _isUnmeteredFlow = MutableStateFlow(initialSnap.isOnline && !initialSnap.isMetered)
    val isUnmeteredFlow: StateFlow<Boolean> = _isUnmeteredFlow.asStateFlow()

    private val _onlineRecoveryTick = MutableStateFlow(0L)
    val onlineRecoveryTick: StateFlow<Long> = _onlineRecoveryTick.asStateFlow()

    private val _transitions = MutableSharedFlow<NetworkTransition>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val transitions: SharedFlow<NetworkTransition> = _transitions.asSharedFlow()

    val isOnline: Boolean
        get() = _snapshotFlow.value.isOnline

    val isInHandoffOrOffline: Boolean
        get() = isTransitioning || !_snapshotFlow.value.isOnline

    val currentGeneration: Long
        get() = _snapshotFlow.value.generation

    init {
        if (initialSnap.isOnline) {
            activeNetworkId = initialSnap.networkHandle
            lastOnlineHandle = initialSnap.networkHandle
            lastOnlineVpn = initialSnap.isVpn
            lastOnlineTransport = initialSnap.transport
            lastOnlineDnsFingerprint = initialSnap.dnsFingerprint
        }
        if (registerCallback) {
            registerCallbackSafely()
        }
    }

    private fun probeInitialSnapshot(): NetworkSnapshot {
        val cm = connectivityManager ?: return NetworkSnapshot(
            isOnline = true,
            isValidated = true,
            isMetered = false,
            isVpn = false,
            transport = NetworkTransport.WIFI,
            networkHandle = NO_NETWORK_HANDLE,
            dnsFingerprint = 0,
            generation = 0L
        )
        return runCatching {
            val active = cm.activeNetwork
            if (active == null) {
                return@runCatching NetworkSnapshot(
                    isOnline = false,
                    isValidated = false,
                    isMetered = true,
                    isVpn = false,
                    transport = NetworkTransport.NONE,
                    networkHandle = NO_NETWORK_HANDLE,
                    dnsFingerprint = 0,
                    generation = 0L
                )
            }
            activeNetwork = active
            val id = networkIdOf(active)
            val caps = cm.getNetworkCapabilities(active)
            val lp = cm.getLinkProperties(active)
            val dnsFp = computeLinkFingerprint(lp)
            if (caps == null) {
                val metered = runCatching { cm.isActiveNetworkMetered }.getOrDefault(false)
                NetworkSnapshot(
                    isOnline = true,
                    isValidated = true,
                    isMetered = metered,
                    isVpn = false,
                    transport = if (metered) NetworkTransport.CELLULAR else NetworkTransport.WIFI,
                    networkHandle = id,
                    dnsFingerprint = dnsFp,
                    generation = 0L
                )
            } else {
                buildSnapshotFromCapabilities(
                    cm = cm,
                    networkId = id,
                    caps = caps,
                    dnsFingerprint = dnsFp,
                    generation = 0L
                )
            }
        }.getOrElse {
            val metered = runCatching { cm.isActiveNetworkMetered }.getOrDefault(false)
            NetworkSnapshot(
                isOnline = true,
                isValidated = true,
                isMetered = metered,
                isVpn = false,
                transport = if (metered) NetworkTransport.CELLULAR else NetworkTransport.WIFI,
                networkHandle = NO_NETWORK_HANDLE,
                dnsFingerprint = 0,
                generation = 0L
            )
        }
    }

    private fun registerCallbackSafely() {
        val cm = connectivityManager ?: return
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val id = networkIdOf(network)
                    val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
                    val lp = runCatching { cm.getLinkProperties(network) }.getOrNull()
                    val dnsFp = computeLinkFingerprint(lp)
                    synchronized(stateLock) {
                        activeNetwork = network
                    }
                    if (caps != null) {
                        val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                        val hasNotMetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                        val hasWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        val hasEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                        val hasCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        val metered = resolveMetered(
                            isVpn = isVpn,
                            hasNotMetered = hasNotMetered,
                            hasWifi = hasWifi,
                            hasEthernet = hasEthernet,
                            hasCellular = hasCellular,
                            fallbackActiveNetworkMetered = { cm.isActiveNetworkMetered }
                        )
                        onNetworkUpdatedInternal(
                            networkId = id,
                            isValidated = validated,
                            isMetered = metered,
                            isVpn = isVpn,
                            hasWifi = hasWifi,
                            hasEthernet = hasEthernet,
                            hasCellular = hasCellular,
                            dnsFingerprint = dnsFp
                        )
                    } else {
                        onNetworkAvailableWithoutCapsInternal(id, dnsFp)
                    }
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
                ) {
                    val currentActive = activeNetwork
                    if (currentActive != null && currentActive != network) {
                        val systemActive = runCatching { cm.activeNetwork }.getOrNull()
                        if (systemActive != null && systemActive != network) return
                    }
                    synchronized(stateLock) {
                        activeNetwork = network
                    }
                    val id = networkIdOf(network)
                    val lp = runCatching { cm.getLinkProperties(network) }.getOrNull()
                    val dnsFp = computeLinkFingerprint(lp)
                    val isVpn = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    val hasNotMetered = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    val hasWifi = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    val hasEthernet = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    val hasCellular = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    val validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    val metered = resolveMetered(
                        isVpn = isVpn,
                        hasNotMetered = hasNotMetered,
                        hasWifi = hasWifi,
                        hasEthernet = hasEthernet,
                        hasCellular = hasCellular,
                        fallbackActiveNetworkMetered = { cm.isActiveNetworkMetered }
                    )
                    onNetworkUpdatedInternal(
                        networkId = id,
                        isValidated = validated,
                        isMetered = metered,
                        isVpn = isVpn,
                        hasWifi = hasWifi,
                        hasEthernet = hasEthernet,
                        hasCellular = hasCellular,
                        dnsFingerprint = dnsFp
                    )
                }

                override fun onLinkPropertiesChanged(
                    network: Network,
                    linkProperties: LinkProperties
                ) {
                    val currentActive = activeNetwork
                    if (currentActive != null && currentActive != network) return
                    val id = networkIdOf(network)
                    onLinkPropertiesChangedInternal(id, computeLinkFingerprint(linkProperties))
                }

                override fun onLost(network: Network) {
                    val currentActive = activeNetwork
                    if (currentActive != null && currentActive != network) return
                    onNetworkLostInternal(networkIdOf(network))
                }
            })
        }
    }

    internal fun onNetworkAvailableWithoutCapsInternal(networkId: Long, dnsFingerprint: Int = 0) {
        var transitionToEmit: NetworkTransition? = null
        var newGenerationForDns: Long? = null
        synchronized(stateLock) {
            offlineDebounceJob?.cancel()
            offlineDebounceJob = null
            val wasTransitioning = isTransitioning
            isTransitioning = false
            activeNetworkId = networkId

            val prev = _snapshotFlow.value
            val cameOnline = !prev.isOnline
            val routeChanged = wasTransitioning || hasRouteChangedLocked(
                prev = prev,
                newHandle = networkId,
                newIsVpn = prev.isVpn,
                newTransport = prev.transport,
                newDnsFp = dnsFingerprint
            )
            val nextGen = if (cameOnline || routeChanged || wasTransitioning) prev.generation + 1L else prev.generation
            if (nextGen != prev.generation) newGenerationForDns = nextGen

            val resolvedFp = if (dnsFingerprint != 0) dnsFingerprint else prev.dnsFingerprint
            val nextSnap = prev.copy(
                isOnline = true,
                networkHandle = networkId,
                dnsFingerprint = resolvedFp,
                generation = nextGen
            )
            lastOnlineHandle = networkId
            if (resolvedFp != 0) lastOnlineDnsFingerprint = resolvedFp

            _snapshotFlow.value = nextSnap
            _onlineReadyFlow.value = true
            _initialPathReady.value = true
            _isUnmeteredFlow.value = !nextSnap.isMetered
            if (cameOnline || routeChanged) {
                _onlineRecoveryTick.value = _onlineRecoveryTick.value + 1L
                transitionToEmit = NetworkTransition(
                    snapshot = nextSnap,
                    routeChanged = routeChanged,
                    cameOnline = cameOnline,
                    becameUnmetered = false,
                    becameMetered = false
                )
            }
        }
        newGenerationForDns?.let { dns?.onNetworkChanged(it) }
        transitionToEmit?.let { _transitions.tryEmit(it) }
    }

    internal fun onNetworkUpdatedInternal(
        networkId: Long,
        isValidated: Boolean,
        isMetered: Boolean,
        isVpn: Boolean,
        hasWifi: Boolean,
        hasEthernet: Boolean,
        hasCellular: Boolean,
        dnsFingerprint: Int = 0
    ) {
        var transitionToEmit: NetworkTransition? = null
        var newGenerationForDns: Long? = null
        synchronized(stateLock) {
            offlineDebounceJob?.cancel()
            offlineDebounceJob = null
            val wasTransitioning = isTransitioning
            isTransitioning = false
            activeNetworkId = networkId

            val prev = _snapshotFlow.value
            val transport = resolveTransport(
                isOnline = true,
                isVpn = isVpn,
                isMetered = isMetered,
                hasWifi = hasWifi,
                hasEthernet = hasEthernet,
                hasCellular = hasCellular
            )
            val resolvedFp = if (dnsFingerprint != 0) dnsFingerprint else {
                if (prev.networkHandle == networkId) prev.dnsFingerprint else 0
            }
            val cameOnline = !prev.isOnline
            val routeChanged = wasTransitioning || hasRouteChangedLocked(
                prev = prev,
                newHandle = networkId,
                newIsVpn = isVpn,
                newTransport = transport,
                newDnsFp = resolvedFp
            )
            val becameUnmetered = !isMetered && (!prev.isOnline || prev.isMetered)
            val becameMetered = isMetered && (prev.isOnline && !prev.isMetered)
            val nextGen = if (cameOnline || routeChanged || wasTransitioning) {
                prev.generation + 1L
            } else {
                prev.generation
            }
            if (nextGen != prev.generation) newGenerationForDns = nextGen

            val nextSnap = NetworkSnapshot(
                isOnline = true,
                isValidated = isValidated,
                isMetered = isMetered,
                isVpn = isVpn,
                transport = transport,
                networkHandle = networkId,
                dnsFingerprint = resolvedFp,
                generation = nextGen
            )

            lastOnlineHandle = networkId
            lastOnlineVpn = isVpn
            lastOnlineTransport = transport
            if (resolvedFp != 0) lastOnlineDnsFingerprint = resolvedFp

            cachedMetered = isMetered
            _snapshotFlow.value = nextSnap
            _onlineReadyFlow.value = true
            _initialPathReady.value = true
            _isUnmeteredFlow.value = !isMetered

            if (cameOnline || routeChanged) {
                _onlineRecoveryTick.value = _onlineRecoveryTick.value + 1L
            }

            if (cameOnline || routeChanged || becameUnmetered || becameMetered) {
                transitionToEmit = NetworkTransition(
                    snapshot = nextSnap,
                    routeChanged = routeChanged,
                    cameOnline = cameOnline,
                    becameUnmetered = becameUnmetered,
                    becameMetered = becameMetered
                )
            }
        }
        newGenerationForDns?.let { dns?.onNetworkChanged(it) }
        transitionToEmit?.let { _transitions.tryEmit(it) }
    }

    internal fun onLinkPropertiesChangedInternal(networkId: Long, dnsFingerprint: Int) {
        if (dnsFingerprint == 0) return
        var transitionToEmit: NetworkTransition? = null
        var newGenerationForDns: Long? = null
        synchronized(stateLock) {
            _initialPathReady.value = true
            if (activeNetworkId != NO_NETWORK_HANDLE && activeNetworkId != networkId) return
            val prev = _snapshotFlow.value
            if (!prev.isOnline) return
            if (prev.dnsFingerprint == 0) {
                // First LinkProperties callback for the current active network: record baseline without spurious switch
                val updated = prev.copy(dnsFingerprint = dnsFingerprint)
                lastOnlineDnsFingerprint = dnsFingerprint
                _snapshotFlow.value = updated
                return
            }
            if (prev.dnsFingerprint == dnsFingerprint) return

            val nextGen = prev.generation + 1L
            newGenerationForDns = nextGen
            val updated = prev.copy(
                dnsFingerprint = dnsFingerprint,
                generation = nextGen
            )
            lastOnlineDnsFingerprint = dnsFingerprint
            _snapshotFlow.value = updated
            _onlineRecoveryTick.value = _onlineRecoveryTick.value + 1L
            transitionToEmit = NetworkTransition(
                snapshot = updated,
                routeChanged = true,
                cameOnline = false,
                becameUnmetered = false,
                becameMetered = false
            )
        }
        newGenerationForDns?.let { dns?.onNetworkChanged(it) }
        transitionToEmit?.let { _transitions.tryEmit(it) }
    }

    internal fun onNetworkLostInternal(networkId: Long) {
        synchronized(stateLock) {
            _initialPathReady.value = true
            if (activeNetworkId != NO_NETWORK_HANDLE && activeNetworkId != networkId) return
            isTransitioning = true
            _onlineReadyFlow.value = false
            offlineDebounceJob?.cancel()
            offlineDebounceJob = scope.launch {
                if (offlineDebounceMs > 0L) {
                    delay(offlineDebounceMs)
                }
                commitOfflineIfStillTransitioning(networkId)
            }
        }
    }

    private fun commitOfflineIfStillTransitioning(lostNetworkId: Long) {
        var transitionToEmit: NetworkTransition? = null
        var newGenerationForDns: Long? = null
        synchronized(stateLock) {
            if (!isTransitioning) return
            if (activeNetworkId != NO_NETWORK_HANDLE && activeNetworkId != lostNetworkId) return
            isTransitioning = false
            activeNetwork = null
            activeNetworkId = NO_NETWORK_HANDLE
            offlineDebounceJob = null

            val prev = _snapshotFlow.value
            if (!prev.isOnline) return
            val nextGen = prev.generation + 1L
            newGenerationForDns = nextGen
            val offlineSnap = NetworkSnapshot(
                isOnline = false,
                isValidated = false,
                isMetered = true,
                isVpn = false,
                transport = NetworkTransport.NONE,
                networkHandle = NO_NETWORK_HANDLE,
                dnsFingerprint = 0,
                generation = nextGen
            )
            cachedMetered = true
            _snapshotFlow.value = offlineSnap
            _onlineReadyFlow.value = false
            _isUnmeteredFlow.value = false
            transitionToEmit = NetworkTransition(
                snapshot = offlineSnap,
                routeChanged = false,
                cameOnline = false,
                becameUnmetered = false,
                becameMetered = !prev.isMetered
            )
        }
        newGenerationForDns?.let { dns?.onNetworkChanged(it) }
        transitionToEmit?.let { _transitions.tryEmit(it) }
    }

    private fun hasRouteChangedLocked(
        prev: NetworkSnapshot,
        newHandle: Long,
        newIsVpn: Boolean,
        newTransport: NetworkTransport,
        newDnsFp: Int
    ): Boolean {
        val refHandle = if (prev.isOnline) prev.networkHandle else lastOnlineHandle
        val refVpn = if (prev.isOnline) prev.isVpn else lastOnlineVpn
        val refTransport = if (prev.isOnline) prev.transport else lastOnlineTransport
        val refDnsFp = if (prev.isOnline) prev.dnsFingerprint else lastOnlineDnsFingerprint

        if (refHandle != NO_NETWORK_HANDLE && newHandle != NO_NETWORK_HANDLE && newHandle != refHandle) {
            return true
        }
        if (refTransport != NetworkTransport.NONE && newTransport != NetworkTransport.NONE) {
            if (refVpn != newIsVpn) return true
            if (refTransport != newTransport) return true
        }
        if (refDnsFp != 0 && newDnsFp != 0 && refDnsFp != newDnsFp) {
            return true
        }
        return false
    }

    private fun buildSnapshotFromCapabilities(
        cm: ConnectivityManager,
        networkId: Long,
        caps: NetworkCapabilities,
        dnsFingerprint: Int,
        generation: Long
    ): NetworkSnapshot {
        val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val hasNotMetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val hasWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val hasEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        val hasCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val metered = resolveMetered(
            isVpn = isVpn,
            hasNotMetered = hasNotMetered,
            hasWifi = hasWifi,
            hasEthernet = hasEthernet,
            hasCellular = hasCellular,
            fallbackActiveNetworkMetered = { cm.isActiveNetworkMetered }
        )
        val transport = resolveTransport(
            isOnline = true,
            isVpn = isVpn,
            isMetered = metered,
            hasWifi = hasWifi,
            hasEthernet = hasEthernet,
            hasCellular = hasCellular
        )
        return NetworkSnapshot(
            isOnline = true,
            isValidated = validated,
            isMetered = metered,
            isVpn = isVpn,
            transport = transport,
            networkHandle = networkId,
            dnsFingerprint = dnsFingerprint,
            generation = generation
        )
    }

    private fun networkIdOf(network: Network): Long {
        val handle = runCatching { network.networkHandle }.getOrDefault(0L)
        return if (handle != 0L) handle else System.identityHashCode(network).toLong()
    }

    private fun computeLinkFingerprint(lp: LinkProperties?): Int {
        if (lp == null) return 0
        return lp.dnsServers.hashCode() * 31 + (lp.interfaceName?.hashCode() ?: 0)
    }

    suspend fun awaitInitialPath(timeoutMs: Long = 1_500L): NetworkSnapshot {
        if (_initialPathReady.value || timeoutMs <= 0L) return _snapshotFlow.value
        withTimeoutOrNull(timeoutMs) {
            _initialPathReady.first { it }
        }
        return _snapshotFlow.value
    }

    suspend fun awaitOnline(timeoutMs: Long): Boolean {
        if (_onlineReadyFlow.value && _snapshotFlow.value.isOnline) return true
        if (timeoutMs <= 0L) return _onlineReadyFlow.value && _snapshotFlow.value.isOnline
        return withTimeoutOrNull(timeoutMs) {
            _onlineReadyFlow.first { it && _snapshotFlow.value.isOnline }
        } != null
    }

    fun isMeteredNetwork(): Boolean = cachedMetered

    fun allowLargeCellularBuffer(): Boolean = allowLargeCellularBufferProvider()

    fun activeStreamingAheadWindowBytes(lowRamDevice: Boolean): Long {
        val useLarge = !isMeteredNetwork() || allowLargeCellularBufferProvider()
        return if (useLarge) {
            if (lowRamDevice) 256L * MB else 512L * MB
        } else {
            if (lowRamDevice) 32L * MB else 64L * MB
        }
    }

    fun activeStreamingPinAheadBytes(lowRamDevice: Boolean): Long {
        val useLarge = !isMeteredNetwork() || allowLargeCellularBufferProvider()
        return when {
            !useLarge -> 32L * MB
            lowRamDevice -> 64L * MB
            else -> 128L * MB
        }
    }

    fun activeStreamingWorkers(distinctHosts: Int): Int {
        val useLarge = !isMeteredNetwork() || allowLargeCellularBufferProvider()
        return when {
            !useLarge -> 2
            distinctHosts >= 2 -> 4
            else -> 3
        }
    }

    fun effectivePreloadMode(): PreloadMode =
        resolvePreloadMode(preloadModeProvider(), isMeteredNetwork() && !allowLargeCellularBufferProvider())

    private fun effectiveNextEpisodeMode(): PreloadMode {
        val configured = preloadModeProvider()
        if (configured == PreloadMode.DATA_SAVER) return PreloadMode.DATA_SAVER
        if (!isMeteredNetwork() || allowLargeCellularBufferProvider()) return configured
        return PreloadMode.DATA_SAVER
    }

    fun shouldPreloadNextEpisode(): Boolean = effectiveNextEpisodeMode() != PreloadMode.DATA_SAVER

    fun shouldPreloadVideo(): Boolean = effectivePreloadMode() != PreloadMode.DATA_SAVER

    fun shouldPreloadHomeDetails(): Boolean = effectivePreloadMode() != PreloadMode.DATA_SAVER

    fun maxContinueWatchingPreloadCount(): Int = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 15
        PreloadMode.BALANCED -> 5
        PreloadMode.DATA_SAVER -> 0
    }

    fun continueVideoBytes(index: Int): Long = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> when {
            index == 0 -> 8L * MB
            index in 1..2 -> 6L * MB
            index in 3..14 -> 5L * MB
            else -> 0L
        }
        PreloadMode.BALANCED -> when {
            index == 0 -> 4L * MB
            index in 1..2 -> 3L * MB
            else -> 0L
        }
        PreloadMode.DATA_SAVER -> 0L
    }

    fun continuePrimaryVideoBytes(): Long = continueVideoBytes(0)

    fun bannerVideoCount(): Int = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 5
        PreloadMode.BALANCED -> 1
        PreloadMode.DATA_SAVER -> 0
    }

    fun bannerVideoBytes(index: Int): Long = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> if (index == 0) 6L * MB else 5L * MB
        PreloadMode.BALANCED -> if (index == 0) 3L * MB else 0L
        PreloadMode.DATA_SAVER -> 0L
    }

    fun bookmarkDetailCount(): Int = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 15
        PreloadMode.BALANCED -> 3
        PreloadMode.DATA_SAVER -> 0
    }

    fun bookmarkVideoCount(): Int = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 15
        PreloadMode.BALANCED -> 0
        PreloadMode.DATA_SAVER -> 0
    }

    fun bookmarkVideoBytes(): Long = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 4608L * 1024L
        PreloadMode.BALANCED -> 0L
        PreloadMode.DATA_SAVER -> 0L
    }

    fun homePopularDetailCount(): Int = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 12
        PreloadMode.BALANCED -> 4
        PreloadMode.DATA_SAVER -> 0
    }

    fun homeScheduleDetailCount(): Int = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 24
        PreloadMode.BALANCED -> 4
        PreloadMode.DATA_SAVER -> 0
    }

    fun homeShowVideoBytes(): Long = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 4L * MB
        PreloadMode.BALANCED -> 0L
        PreloadMode.DATA_SAVER -> 0L
    }

    fun catalogDetailCount(): Int = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 10
        PreloadMode.BALANCED -> 3
        PreloadMode.DATA_SAVER -> 0
    }

    fun catalogVideoCount(): Int = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 8
        PreloadMode.BALANCED -> 0
        PreloadMode.DATA_SAVER -> 0
    }

    fun detailPrimaryVideoBytes(): Long = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 8L * MB
        PreloadMode.BALANCED -> 4L * MB
        PreloadMode.DATA_SAVER -> 0L
    }

    fun detailFollowupVideoBytes(): Long = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 4L * MB
        PreloadMode.BALANCED -> 0L
        PreloadMode.DATA_SAVER -> 0L
    }

    fun focusHoverVideoBytes(): Long = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 5L * MB
        PreloadMode.BALANCED -> 0L
        PreloadMode.DATA_SAVER -> 0L
    }

    fun nextEpisodeInitialBytes(): Long = when (effectiveNextEpisodeMode()) {
        PreloadMode.AGGRESSIVE -> 6L * MB
        PreloadMode.BALANCED -> 4L * MB
        PreloadMode.DATA_SAVER -> 0L
    }

    fun nextEpisodeEscalatedBytes(): Long = when (effectiveNextEpisodeMode()) {
        PreloadMode.AGGRESSIVE -> 64L * MB
        PreloadMode.BALANCED -> 24L * MB
        PreloadMode.DATA_SAVER -> 0L
    }

    fun backgroundContinuousBufferBytes(): Long {
        if (!shouldPreloadVideo()) return 0L
        return when (effectivePreloadMode()) {
            PreloadMode.AGGRESSIVE -> 128L * MB
            PreloadMode.BALANCED -> 32L * MB
            PreloadMode.DATA_SAVER -> 0L
        }
    }

    fun backgroundWatchNextContinuousBufferBytes(): Long {
        if (!shouldPreloadNextEpisode()) return 0L
        return when (effectiveNextEpisodeMode()) {
            PreloadMode.AGGRESSIVE -> 64L * MB
            PreloadMode.BALANCED -> 24L * MB
            PreloadMode.DATA_SAVER -> 0L
        }
    }

    companion object {
        private const val MB = 1024L * 1024L
        const val OFFLINE_DEBOUNCE_MS = 1_200L
        const val NO_NETWORK_HANDLE = -1L

        internal fun resolveMetered(
            isVpn: Boolean,
            hasNotMetered: Boolean,
            hasWifi: Boolean,
            hasEthernet: Boolean,
            hasCellular: Boolean,
            fallbackActiveNetworkMetered: () -> Boolean = { false }
        ): Boolean {
            if (!isVpn) {
                return !hasNotMetered
            }
            // Many Android VPNs omit NET_CAPABILITY_NOT_METERED even over Wi-Fi/Ethernet.
            if (hasNotMetered) return false
            if (hasEthernet || hasWifi) return false
            if (hasCellular) return true
            return runCatching { fallbackActiveNetworkMetered() }.getOrDefault(false)
        }

        internal fun resolveTransport(
            isOnline: Boolean,
            isVpn: Boolean,
            isMetered: Boolean,
            hasWifi: Boolean,
            hasEthernet: Boolean,
            hasCellular: Boolean
        ): NetworkTransport = when {
            !isOnline -> NetworkTransport.NONE
            isVpn -> if (isMetered) NetworkTransport.VPN_METERED else NetworkTransport.VPN_UNMETERED
            hasEthernet -> NetworkTransport.ETHERNET
            hasWifi -> NetworkTransport.WIFI
            hasCellular -> NetworkTransport.CELLULAR
            else -> NetworkTransport.OTHER
        }
    }
}

internal fun resolvePreloadMode(configured: PreloadMode, metered: Boolean): PreloadMode =
    if (metered) PreloadMode.DATA_SAVER else configured

object NetworkPreconnector {
    private val SKIP_API_URLS = listOf(
        "https://graphql.anilist.co",
        "https://api.aniskip.com"
    )
    private val COOLDOWN_MS = TimeUnit.MINUTES.toMillis(4)
    private val lastWarmedAtMs = LruCacheMap<String, Long>(64)

    @Synchronized
    private fun claimWarmup(url: String, now: Long): Boolean {
        val prev = lastWarmedAtMs[url]
        if (prev != null && now - prev in 0 until COOLDOWN_MS) return false
        lastWarmedAtMs[url] = now
        return true
    }

    @Synchronized
    fun resetCooldowns() {
        lastWarmedAtMs.clear()
    }

    fun preconnectAsync(okHttpClient: OkHttpClient) {
        preconnectUrls(okHttpClient, listOf("${AnimeHeavenClient.BASE_URL}/"))
    }

    fun preconnectSkipApisAsync(okHttpClient: OkHttpClient) {
        preconnectUrls(okHttpClient, SKIP_API_URLS)
    }

    fun preconnectCdnHostsAsync(okHttpClient: OkHttpClient, hosts: List<String>) {
        if (hosts.isEmpty()) return
        val urls = hosts.asSequence()
            .map { it.trim().lowercase() }
            .filter { it.matches(Regex("""[a-z0-9.-]+""")) }
            .distinct()
            .take(3)
            .map { "https://$it/" }
            .toList()
        preconnectUrls(okHttpClient, urls)
    }

    private fun preconnectUrls(okHttpClient: OkHttpClient, urls: List<String>) {
        val now = System.currentTimeMillis()
        for (url in urls) {
            val parsed = url.toHttpUrlOrNull() ?: continue
            if (!claimWarmup(parsed.toString(), now)) continue
            val req = Request.Builder()
                .url(parsed)
                .head()
                .header("User-Agent", AnimeHeavenClient.USER_AGENT)
                .build()
            okHttpClient.newCall(req).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = Unit

                override fun onResponse(call: Call, response: Response) {
                    response.close()
                }
            })
        }
    }
}
