package dev.daniil.iris

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.PatternMatcher
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.net.Inet4Address

sealed interface WifiState {
    data object Looking : WifiState
    data class Ready(val network: Network) : WifiState
    data object Lost : WifiState
    /** Not in range, a wrong password, or you closed Android's dialog. */
    data object NotFound : WifiState
}

/**
 * Finds the WiFi network the phone is on, so we can send camera traffic through it.
 *
 * Why not just open a connection? The camera's WiFi has no internet, so Android keeps
 * mobile data as the default route and would look for 192.168.54.1 out there. Holding the
 * [Network] object lets us say "this request goes over WiFi, whatever the default is",
 * while the rest of the phone stays online.
 */
class WifiLink(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    /** The current WiFi network, or null while there is none. */
    val network: Flow<Network?> = callbackFlow {
        var current: Network? = null
        trySend(null)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                current = network
                trySend(network)
            }

            override fun onLost(network: Network) {
                // When switching WiFi, the old network can be reported lost after the new one appears.
                if (network == current) {
                    current = null
                    trySend(null)
                }
            }
        }
        val wifi = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        // request, not register: it also asks Android to keep this WiFi up while we need it.
        connectivity.requestNetwork(wifi, callback)
        awaitClose { connectivity.unregisterNetworkCallback(callback) }
    }

    /**
     * Joins the WiFi of a camera, without a trip to the WiFi settings. Android shows a dialog
     * first, because an app may not switch networks behind your back.
     *
     * A network joined this way belongs to this app only: other apps do not see it, and it is
     * gone as soon as we stop asking for it. [ssid] null means any network named like a Lumix.
     */
    fun join(ssid: String?, password: String): Flow<WifiState> = callbackFlow {
        trySend(WifiState.Looking)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(WifiState.Ready(network))
            }

            override fun onLost(network: Network) {
                trySend(WifiState.Lost)
            }

            override fun onUnavailable() {
                trySend(WifiState.NotFound)
            }
        }
        val asked = try {
            val camera = WifiNetworkSpecifier.Builder().apply {
                if (ssid != null) setSsid(ssid)
                else setSsidPattern(PatternMatcher(ANY_LUMIX, PatternMatcher.PATTERN_ADVANCED_GLOB))
                if (password.isNotEmpty()) setWpa2Passphrase(password)
            }.build()
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(camera)
                .build()
            connectivity.requestNetwork(request, callback)
            true
        } catch (e: IllegalArgumentException) {
            trySend(WifiState.NotFound) // For example a password that is too short to be one.
            false
        }
        awaitClose { if (asked) connectivity.unregisterNetworkCallback(callback) }
    }

    /** The phone's own address on [network], e.g. 192.168.54.10. */
    fun addressOn(network: Network): String? = connectivity.getLinkProperties(network)?.linkAddresses
        ?.map { it.address }?.firstOrNull { it is Inet4Address }?.hostAddress

    /**
     * True while this app's traffic goes through a VPN such as Tailscale. Unless the VPN app
     * opted in to bypassing, Android then refuses to let us pick the WiFi network ourselves.
     */
    val vpnActive: Flow<Boolean> = callbackFlow {
        trySend(false)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                trySend(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
            }

            override fun onLost(network: Network) {
                trySend(false)
            }
        }
        connectivity.registerDefaultNetworkCallback(callback)
        awaitClose { connectivity.unregisterNetworkCallback(callback) }
    }

    private companion object {
        /** GX800-A1B2C3, G81-D4E5F6: a model, a dash and six hexadecimal digits. */
        const val ANY_LUMIX = "[A-Z0-9]+-[0-9A-F]{6}"
    }
}
