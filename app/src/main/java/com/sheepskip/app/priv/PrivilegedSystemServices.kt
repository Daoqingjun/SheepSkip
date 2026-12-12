package com.sheepskip.app.priv

import android.os.IBinder
import priv.kit.core.binder.PrivilegeBinderWrapper

/** Resolve in the app's current framework, then forward the target with the server's identity. */
internal object PrivilegedSystemServices {
    fun require(name: String): IBinder {
        AutomationConnection.enableHiddenApiAccess()
        // The server can survive zygote/system_server restart; its by-name cache can contain dead binders.
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java).invoke(null, name) as? IBinder
            ?: error("系统服务尚未就绪：$name")
        check(binder.isBinderAlive) { "系统服务连接已失效：$name" }
        return PrivilegeBinderWrapper.fromBinder(binder)
    }
}
