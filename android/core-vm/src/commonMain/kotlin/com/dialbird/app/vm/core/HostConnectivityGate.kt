package com.dialbird.app.vm.core

/**
 * Whether the device has a usable network path, for hosts that are told about path changes instead of querying them.
 * Starts online so nothing waits before the first path report arrives.
 */
internal class HostConnectivityGate {
    private val online = VmAtomicBoolean(true)

    val isOnline: Boolean get() = online.get()

    /** Records the latest path. Returns true only when the device has just come back online. */
    fun update(isOnline: Boolean): Boolean = online.compareAndSet(!isOnline, isOnline) && isOnline

    /**
     * The status to blame on the provider. The in-app stream proxy answers 502 when it cannot reach the provider, so
     * while the device is offline a 502 is a network failure, not a server one.
     */
    fun providerHttpStatus(httpStatusCode: Int?): Int? =
        httpStatusCode?.takeUnless { it == LOCAL_PROXY_BAD_GATEWAY && !isOnline }

    private companion object {
        const val LOCAL_PROXY_BAD_GATEWAY = 502
    }
}
