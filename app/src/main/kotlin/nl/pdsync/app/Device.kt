package nl.pdsync.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import nl.pdsync.sync.Conditions
import nl.pdsync.sync.Network

/** Why a sync with these [conditions] may not run right now, or null when it may. */
fun Context.blockedBy(conditions: Conditions): String? =
    conditions.blockedBy(currentNetwork(), getSystemService(BatteryManager::class.java).isCharging)

private fun Context.currentNetwork(): Network? {
    val manager = getSystemService(ConnectivityManager::class.java)
    val active = manager.getNetworkCapabilities(manager.activeNetwork ?: return null) ?: return null
    val vpn = active.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    val transports = mutableListOf(active)
    // A VPN does not always say what carries it.
    val carriers = listOf(
        NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_CELLULAR, NetworkCapabilities.TRANSPORT_ETHERNET,
    )
    if (vpn && carriers.none(active::hasTransport)) {
        @Suppress("DEPRECATION")
        transports += manager.allNetworks.mapNotNull(manager::getNetworkCapabilities).filter {
            !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
    }
    fun uses(transport: Int) = transports.any { it.hasTransport(transport) }
    return Network(
        wifi = uses(NetworkCapabilities.TRANSPORT_WIFI),
        cellular = uses(NetworkCapabilities.TRANSPORT_CELLULAR),
        ethernet = uses(NetworkCapabilities.TRANSPORT_ETHERNET),
        vpn = vpn,
        roaming = !active.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING),
        metered = !active.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
    )
}
