package nl.pdsync.sync

import kotlinx.serialization.json.Json
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ScheduleTest {
    private val zone = ZoneId.of("Europe/Amsterdam")
    private fun at(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()
    private fun schedule(repeat: Repeat, every: Int) =
        Schedule("s", start = at("2026-03-27T12:00"), repeat = repeat, every = every)

    @Test fun aStartInTheFutureIsTheFirstRun() =
        assertEquals(at("2026-03-27T12:00"), schedule(Repeat.DAYS, 1).nextRun(at("2026-03-01T00:00"), zone))

    @Test fun daysKeepTheClockTimeAcrossDaylightSaving() {
        assertEquals(at("2026-03-29T12:00"), schedule(Repeat.DAYS, 1).nextRun(at("2026-03-28T12:00"), zone))
        assertEquals(at("2026-04-03T12:00"), schedule(Repeat.WEEKS, 1).nextRun(at("2026-03-27T12:00"), zone))
    }

    @Test fun hoursAreExact() =
        assertEquals(at("2026-03-28T00:00"), schedule(Repeat.HOURS, 12).nextRun(at("2026-03-27T23:59"), zone))

    @Test fun conditions() {
        val wifi = Network(wifi = true)
        assertNull(Conditions().blockedBy(wifi, false))
        assertEquals("this type of connection is not allowed", Conditions().blockedBy(Network(cellular = true), false))
        assertEquals("the connection is metered", Conditions().blockedBy(wifi.copy(metered = true), false))
        assertEquals("no VPN is active", Conditions(requireVpn = true).blockedBy(wifi, false))
        assertEquals("the phone is not charging", Conditions(charging = true).blockedBy(wifi, false))
        assertNull(Conditions.ANY.blockedBy(Network(cellular = true, metered = true, roaming = true), false))
    }

    @Test fun pairsSavedBeforeTheseSettingsStillLoad() {
        val pair = Json.decodeFromString<FolderPair>("""{"localPath":"/a","remoteUid":"u","remoteName":"My files/a"}""")
        assertEquals(emptyList(), pair.filters)
        assertEquals(Conditions.ANY, pair.manual)
        assertEquals(true, pair.emptyFolders)
    }
}
