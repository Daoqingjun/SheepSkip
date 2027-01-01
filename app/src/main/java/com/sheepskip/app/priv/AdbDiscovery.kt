package com.sheepskip.app.priv

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.DiscoveryRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.net.NetworkInterface
import java.util.ArrayDeque

/** 仅发现本机的无线调试服务；所有状态和回调都在主线程。 */
class AdbDiscovery(
    context: Context,
    private val onError: (String) -> Unit = {},
    private val onStage: (String) -> Unit = {},
    private val hotspot: Boolean = false,
    private val onFound: (List<Found>) -> Unit
) {
    data class Found(val type: String, val host: String, val port: Int) {
        val label: String get() = if (type == TYPE_PAIRING) "配对" else "连接"
    }

    private data class ServiceKey(val name: String, val type: String, val scope: Network?)
    private data class ResolveRequest(
        val owner: AdbDiscovery,
        val generation: Long,
        val key: ServiceKey,
        val info: NsdServiceInfo
    )

    companion object {
        const val TYPE_PAIRING = "pairing"
        const val TYPE_CONNECT = "connect"
        internal const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
        internal const val LOCAL_NETWORK_REQUIRED = "ADB 需要本地网络权限，请在系统应用权限中允许后重试"

        /** 兼容提供此权限的旧固件；没有该权限定义的系统不额外索取。 */
        internal fun hasLocalNetworkPermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < 36) return true
            val declared = try {
                context.packageManager.getPermissionInfo(LOCAL_NETWORK_PERMISSION, 0)
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
            return !declared || context.checkSelfPermission(LOCAL_NETWORK_PERMISSION) == PackageManager.PERMISSION_GRANTED
        }

        private const val SUFFIX_PAIRING = "_adb-tls-pairing._tcp."
        private const val SUFFIX_CONNECT = "_adb-tls-connect._tcp."

        // legacy resolveService 同时只能有一个请求，页面与服务也共用这条队列。
        private val resolverMain = Handler(Looper.getMainLooper())
        private val resolveQueue = ArrayDeque<ResolveRequest>()
        private var resolving: ResolveRequest? = null

        @Suppress("DEPRECATION")
        private fun resolveNext() {
            if (resolving != null) return
            while (resolveQueue.isNotEmpty()) {
                val request = resolveQueue.removeFirst()
                if (!request.owner.isCurrent(request)) continue
                if (!hasLocalNetworkPermission(request.owner.app)) {
                    request.owner.stop()
                    request.owner.report(LOCAL_NETWORK_REQUIRED)
                    continue
                }
                resolving = request
                try {
                    request.owner.nsd!!.resolveService(request.info, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                            finishResolve(request, null, "解析服务失败（$errorCode）")
                        }

                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                            finishResolve(request, serviceInfo, null)
                        }
                    })
                    return
                } catch (e: RuntimeException) {
                    resolving = null
                    request.owner.report("启动服务解析失败（${e.javaClass.simpleName}）")
                }
            }
        }

        private fun finishResolve(request: ResolveRequest, info: NsdServiceInfo?, error: String?) {
            resolverMain.post {
                if (resolving !== request) return@post
                resolving = null
                if (request.owner.isCurrent(request)) {
                    if (error != null) request.owner.report(error)
                    if (info != null) request.owner.acceptResolved(request, info)
                }
                resolveNext()
            }
        }
    }

    private val app = context.applicationContext
    private val nsd: NsdManager? = try {
        app.getSystemService(Context.NSD_SERVICE) as? NsdManager
    } catch (_: RuntimeException) {
        null
    }
    private val main = Handler(Looper.getMainLooper())
    private val found = linkedMapOf<ServiceKey, Found>()
    private val announced = mutableMapOf<ServiceKey, NsdServiceInfo>()
    private val listeners = mutableMapOf<NsdManager.DiscoveryListener, Network?>()
    private var hotspotCallback: ConnectivityManager.NetworkCallback? = null
    private var hotspotNetwork: Network? = null
    private val reported = mutableSetOf<String>()
    private var running = false
    private var generation = 0L

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }

    private fun report(message: String) {
        if (reported.add(message)) {
            Log.w("AdbDiscovery", message)
            onError(message)
        }
    }

    private fun isCurrent(request: ResolveRequest): Boolean =
        running && generation == request.generation && announced[request.key] === request.info

    private fun acceptResolved(request: ResolveRequest, info: NsdServiceInfo) {
        @Suppress("DEPRECATION")
        val addresses = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses.ifEmpty { listOfNotNull(info.host) }
            else listOfNotNull(info.host)
        if (addresses.isEmpty() || info.port !in 1..65535) {
            report("服务解析未返回有效地址或端口")
            return
        }
        // 绝不能把同一 Wi-Fi 下另一台设备的配对服务当成本机。
        val address = addresses.sortedBy { it !is java.net.Inet4Address }.firstOrNull { address ->
            !address.isAnyLocalAddress && !address.isMulticastAddress &&
                (address.isLoopbackAddress || runCatching {
                    NetworkInterface.getByInetAddress(address) != null
                }.getOrDefault(false))
        }
        if (address == null) {
            report("已忽略非本机的无线调试服务")
            return
        }
        val host = address.hostAddress ?: return
        found[request.key] = Found(request.key.type, host, info.port)
        publish()
    }

    private fun listener(type: String, session: Long, scope: Network?) = object : NsdManager.DiscoveryListener {
        private fun deliver(block: () -> Unit) = onMain {
            if (running && generation == session && this in listeners) block()
        }

        override fun onDiscoveryStarted(serviceType: String?) = deliver {
            if (type == TYPE_CONNECT) onStage("mDNS 已开始发现 ADB 连接服务")
        }
        override fun onDiscoveryStopped(serviceType: String?) {}
        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) = deliver {
            report("启动${if (type == TYPE_PAIRING) "配对" else "连接"}服务发现失败（$errorCode）")
        }
        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = deliver {
            report("停止服务发现失败（$errorCode）")
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) = deliver {
            val key = ServiceKey(serviceInfo.serviceName, type, scope)
            if (!announced.containsKey(key)) {
                if (type == TYPE_CONNECT && announced.keys.none { it.type == TYPE_CONNECT })
                    onStage("mDNS 收到连接服务，正在核验本机地址")
                announced[key] = serviceInfo
                resolveQueue.addLast(ResolveRequest(this@AdbDiscovery, session, key, serviceInfo))
                resolveNext()
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) = deliver {
            val key = ServiceKey(serviceInfo.serviceName, type, scope)
            announced.remove(key)
            resolveQueue.removeAll { it.owner === this@AdbDiscovery && it.key == key }
            if (found.remove(key) != null) publish()
        }
    }

    private fun publish() {
        onFound(found.values.distinct().sortedBy { it.type })
    }

    fun start() = onMain {
        if (!hasLocalNetworkPermission(app)) {
            stop()
            report(LOCAL_NETWORK_REQUIRED)
            return@onMain
        }
        if (running) return@onMain
        reported.clear()
        val manager = nsd
        if (manager == null) {
            report("系统网络服务发现不可用，请检查网络权限")
            return@onMain
        }
        running = true
        generation++
        found.clear()
        announced.clear()
        publish()
        if (!running) return@onMain
        discoverOn(manager, null)
        if (hotspot && Build.VERSION.SDK_INT >= 35 && running) observeHotspot(manager, generation)
    }

    private fun discoverOn(manager: NsdManager, scope: Network?) {
        listOf(TYPE_PAIRING to SUFFIX_PAIRING, TYPE_CONNECT to SUFFIX_CONNECT).forEach { (type, suffix) ->
            val listener = listener(type, generation, scope)
            listeners[listener] = scope
            try {
                if (Build.VERSION.SDK_INT >= 37) {
                    val request = DiscoveryRequest.Builder(suffix)
                        .setFlags(DiscoveryRequest.FLAG_NO_PICKER)
                        .apply { if (scope != null) setNetwork(scope) }.build()
                    manager.discoverServices(request, app.mainExecutor, listener)
                } else if (scope != null && Build.VERSION.SDK_INT >= 35) {
                    manager.discoverServices(suffix, NsdManager.PROTOCOL_DNS_SD, scope, app.mainExecutor, listener)
                } else {
                    manager.discoverServices(suffix, NsdManager.PROTOCOL_DNS_SD, listener)
                }
            } catch (e: RuntimeException) {
                listeners.remove(listener)
                report("启动$type 服务发现失败（${e.javaClass.simpleName}）")
            }
        }
    }

    private fun stopListener(listener: NsdManager.DiscoveryListener) {
        listeners.remove(listener)
        try {
            nsd?.stopServiceDiscovery(listener)
        } catch (e: RuntimeException) {
            report("停止服务发现失败（${e.javaClass.simpleName}）")
        }
    }

    // Android 15+ 的仅本地热点可能不在默认 NSD 网络集合中。仅监听本轮已有网络。
    @android.annotation.TargetApi(35)
    private fun observeHotspot(manager: NsdManager, session: Long) {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                if (!running || generation != session || hotspotNetwork != null || !hasLocalNetworkPermission(app)) return
                val name = properties.interfaceName ?: return
                if (!LocalAdbEndpoint.isWifiInterface(name) || properties.linkAddresses.isEmpty()) return
                hotspotNetwork = network
                onStage("已识别临时热点接口 $name，单独发现本机 ADB 服务")
                discoverOn(manager, network)
            }

            override fun onLost(network: Network) {
                if (!running || generation != session || hotspotNetwork != network) return
                hotspotNetwork = null
                listeners.filterValues { it == network }.keys.forEach(::stopListener)
                resolveQueue.removeAll { it.owner === this@AdbDiscovery && it.key.scope == network }
                announced.keys.removeAll { it.scope == network }
                if (found.keys.removeAll { it.scope == network }) publish()
            }
        }
        try {
            val request = NetworkRequest.Builder().clearCapabilities()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_LOCAL_NETWORK).build()
            cm.registerNetworkCallback(request, callback, main)
            hotspotCallback = callback
        } catch (e: RuntimeException) {
            report("系统未提供临时热点网络（${e.javaClass.simpleName}），继续常规发现")
        }
    }

    fun stop() = onMain {
        if (!running) return@onMain
        running = false
        generation++
        resolveQueue.removeAll { it.owner === this }
        hotspotCallback?.let { callback -> runCatching {
            app.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback)
        } }
        hotspotCallback = null
        hotspotNetwork = null
        listeners.keys.toList().forEach(::stopListener)
        announced.clear()
        found.clear()
        publish()
        // 已进入系统的 legacy 解析不能取消；等它回调后再处理下一项，旧结果由 generation 丢弃。
    }
}
