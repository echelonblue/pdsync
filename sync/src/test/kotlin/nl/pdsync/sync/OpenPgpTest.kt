package nl.pdsync.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OpenPgpTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun readsTheVersionAfterEveryLengthForm() {
        assertEquals(4, openPgpKeyVersion(bytes(0xC6, 51, 4)))
        assertEquals(4, openPgpKeyVersion(bytes(0xC6, 192, 77, 4)))
        assertEquals(6, openPgpKeyVersion(bytes(0xC6, 199, 10, 6)))
        assertEquals(6, openPgpKeyVersion(bytes(0xC6, 255, 0, 0, 8, 0, 6)))
        assertEquals(4, openPgpKeyVersion(bytes(0x98, 51, 4)))
        assertEquals(4, openPgpKeyVersion(bytes(0x99, 1, 13, 4)))
    }

    @Test
    fun givesNothingForWhatIsNotAKey() {
        assertNull(openPgpKeyVersion(bytes()))
        assertNull(openPgpKeyVersion(bytes(0x2D, 0x2D)))
        assertNull(openPgpKeyVersion(bytes(0xC6)))
        assertNull(openPgpKeyVersion(bytes(0xC6, 230, 4)))
        assertNull(openPgpKeyVersion(bytes(0xC6, 199, 10)))
    }
}
