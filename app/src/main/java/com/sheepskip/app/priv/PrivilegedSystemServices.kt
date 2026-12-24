package com.sheepskip.app.priv

import android.os.IBinder
import priv.kit.core.binder.PrivilegeBinderWrapper

/** Resolve in the app's current framework, then forward the target with the server's identity. */
internal object PrivilegedSystemServices {
    fun resolve(name: String): IBinder? {
        AutomationConnection.enableHiddenApiAccess()
        val type = Class.forName("android.os.ServiceManager")
        val lookup = type.getMethod("getService", String::class.java)
        return resolveLive({ lookup.invoke(null, name) as? IBinder }) { binder ->
            // AOSP getService returns sCache entries without a liveness check. Remove only the dead
            // entry in this process; never clear live caches or another lookup's replacement.
            val field = type.getDeclaredField("sCache").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val cache = field.get(null) as MutableMap<String, IBinder>
            synchronized(cache) {
                if (cache[name] === binder && !binder.isBinderAlive) cache.remove(name)
            }
        }
    }

    internal fun resolveLive(lookup: () -> IBinder?, removeDead: (IBinder) -> Unit): IBinder? {
        val binder = lookup() ?: return null
        if (binder.isBinderAlive) return binder
        removeDead(binder)
        return lookup()?.takeIf { it.isBinderAlive }
    }

    fun require(name: String): IBinder = PrivilegeBinderWrapper.fromBinder(
        resolve(name) ?: error("系统服务尚未就绪：$name"))
}
