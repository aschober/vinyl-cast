package tech.schober.vinylcast.sendspin.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import tech.schober.vinylcast.sendspin.protocol.Protocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.Inet6Address
import java.util.ArrayDeque

/** A Sendspin player found via mDNS. [key] is the stable mDNS service instance name. */
data class DiscoveredPlayer(
    val key: String,
    val name: String,
    val host: String,
    val port: Int,
    val path: String,
) {
    val url: String
        get() {
            val h = if (host.contains(':')) "[$host]" else host
            return "ws://$h:$port$path"
        }
}

/**
 * mDNS: browses for players (`_sendspin._tcp`) and advertises this server (`_sendspin-server._tcp`).
 */
class Discovery(context: Context) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var multicastLock: WifiManager.MulticastLock? = null

    private val _players = MutableStateFlow<Map<String, DiscoveredPlayer>>(emptyMap())
    val players: StateFlow<Map<String, DiscoveredPlayer>> = _players

    private var browsing: NsdManager.DiscoveryListener? = null
    private var registration: NsdManager.RegistrationListener? = null

    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    @Synchronized
    fun startBrowsing() {
        if (browsing != null) return
        acquireMulticast()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "browse failed $errorCode"); synchronized(this@Discovery) { browsing = null }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) = enqueueResolve(info)
            override fun onServiceLost(info: NsdServiceInfo) {
                _players.value = _players.value - info.serviceName
            }
        }
        browsing = listener
        nsd.discoverServices(Protocol.CLIENT_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    @Synchronized
    fun stopBrowsing() {
        browsing?.let { try { nsd.stopServiceDiscovery(it) } catch (_: Exception) {} }
        browsing = null
        releaseMulticastIfIdle()
    }

    @Synchronized
    fun advertise(serverName: String, port: Int) {
        if (registration != null) return
        acquireMulticast()
        val info = NsdServiceInfo().apply {
            serviceName = serverName
            serviceType = Protocol.SERVER_SERVICE_TYPE
            setPort(port)
            setAttribute("path", Protocol.DEFAULT_PATH)
            setAttribute("name", serverName)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) { Log.i(TAG, "advertised ${info.serviceName}") }
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "advertise failed $errorCode")
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        registration = listener
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    @Synchronized
    fun stopAdvertising() {
        registration?.let { try { nsd.unregisterService(it) } catch (_: Exception) {} }
        registration = null
        releaseMulticastIfIdle()
    }

    // NsdManager.resolveService only handles one request at a time on older Android versions.
    @Synchronized
    private fun enqueueResolve(info: NsdServiceInfo) {
        resolveQueue.add(info)
        if (!resolving) resolveNext()
    }

    @Synchronized
    private fun resolveNext() {
        val next = resolveQueue.poll()
        if (next == null) { resolving = false; return }
        resolving = true
        @Suppress("DEPRECATION")
        nsd.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.d(TAG, "resolve failed ${info.serviceName}: $errorCode")
                resolveNext()
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                onResolved(info)
                resolveNext()
            }
        })
    }

    private fun onResolved(info: NsdServiceInfo) {
        @Suppress("DEPRECATION")
        val address = info.host ?: return
        if (address.isLoopbackAddress || address.isAnyLocalAddress) return
        val host = if (address is Inet6Address) address.hostAddress!!.substringBefore('%') else address.hostAddress!!
        val attrs = info.attributes.mapValues { (_, v) -> v?.toString(Charsets.UTF_8) }
        var path = attrs["path"] ?: Protocol.DEFAULT_PATH
        if (!path.startsWith("/") || path.startsWith("//")) path = Protocol.DEFAULT_PATH
        val player = DiscoveredPlayer(
            key = info.serviceName,
            name = attrs["name"]?.takeIf { it.isNotBlank() } ?: info.serviceName,
            host = host,
            port = info.port,
            path = path,
        )
        _players.value = _players.value + (player.key to player)
    }

    private fun acquireMulticast() {
        if (multicastLock == null) {
            multicastLock = wifi.createMulticastLock("VinylCast-mDNS").apply {
                setReferenceCounted(false); acquire()
            }
        }
    }

    private fun releaseMulticastIfIdle() {
        if (browsing == null && registration == null) {
            multicastLock?.let { if (it.isHeld) it.release() }
            multicastLock = null
        }
    }

    companion object { private const val TAG = "Discovery" }
}
