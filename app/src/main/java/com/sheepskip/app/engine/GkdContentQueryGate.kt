package com.sheepskip.app.engine

/**
 * Coalesces the root and source follow-up of one content event into one query request.
 * State events keep their original immediate root request path.
 */
internal class GkdContentQueryGate {
    private var active = false
    private var sourceRequested = false
    private var rootDeferred = false

    @Synchronized
    fun begin() {
        active = true
        sourceRequested = false
        rootDeferred = false
    }

    /** Returns whether an accepted event-triggered root should request matching immediately. */
    @Synchronized
    fun rootAccepted(byEvent: Boolean): Boolean {
        if (!byEvent) return true
        if (sourceRequested) return false
        if (active) {
            rootDeferred = true
            return false
        }
        return true
    }

    @Synchronized
    fun sourceRequested() {
        sourceRequested = true
    }

    /** Ends the content cycle; true when no source requested and the accepted root must request now. */
    @Synchronized
    fun finish(): Boolean {
        val deliver = active && rootDeferred && !sourceRequested
        if (deliver) sourceRequested = true
        active = false
        rootDeferred = false
        return deliver
    }
}
