package nl.pdsync.sync

import kotlinx.serialization.Serializable
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** When a sync may run, looking at the network and the charger. The default is Wi-Fi only. */
@Serializable
data class Conditions(
    val anyNetwork: Boolean = false,
    val wifi: Boolean = true,
    val cellular: Boolean = false,
    val ethernet: Boolean = false,
    val requireVpn: Boolean = false,
    val roaming: Boolean = false,
    val metered: Boolean = false,
    val charging: Boolean = false,
) {
    /** Why a sync may not run now, or null when it may. [network] is null without a connection. */
    fun blockedBy(network: Network?, isCharging: Boolean): String? = when {
        charging && !isCharging -> "the phone is not charging"
        network == null -> "there is no connection"
        !anyNetwork && !(wifi && network.wifi || cellular && network.cellular || ethernet && network.ethernet) ->
            "this type of connection is not allowed"
        requireVpn && !network.vpn -> "no VPN is active"
        network.roaming && !roaming -> "the phone is roaming"
        network.metered && !metered -> "the connection is metered"
        else -> null
    }

    companion object {
        /** A sync started by hand runs on anything, unless the pair says otherwise. */
        val ANY = Conditions(anyNetwork = true, roaming = true, metered = true)
    }
}

data class Network(
    val wifi: Boolean = false,
    val cellular: Boolean = false,
    val ethernet: Boolean = false,
    val vpn: Boolean = false,
    val roaming: Boolean = false,
    val metered: Boolean = false,
)

@Serializable
enum class Repeat { HOURS, DAYS, WEEKS }

@Serializable
data class Schedule(
    val id: String,
    val name: String = "",
    val enabled: Boolean = true,
    val start: Long,
    val repeat: Repeat = Repeat.DAYS,
    val every: Int = 1,
    val conditions: Conditions = Conditions(),
    val notifyProblems: Boolean = true,
    val notifySuccess: Boolean = false,
)

/**
 * The first moment after [now] in the series that begins at [Schedule.start]. Days and weeks keep the clock
 * time across a daylight saving change; hours are exact durations.
 */
fun Schedule.nextRun(now: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
    if (start > now) return start
    val step = every.coerceAtLeast(1).toLong()
    if (repeat == Repeat.HOURS) {
        val length = Duration.ofHours(step).toMillis()
        return start + ((now - start) / length + 1) * length
    }
    val first = Instant.ofEpochMilli(start).atZone(zone)
    val days = if (repeat == Repeat.WEEKS) step * 7 else step
    var count = ChronoUnit.DAYS.between(first, Instant.ofEpochMilli(now).atZone(zone)) / days
    while (true) {
        val candidate = first.plusDays(count * days).toInstant().toEpochMilli()
        if (candidate > now) return candidate
        count++
    }
}
