package nl.pdsync.sync

/**
 * The key format version of an unarmored OpenPGP key, read from the header of its first packet (RFC 9580,
 * 4.2 and 5.5.2); null if this does not look like a packet. Accounts with post-quantum protection hold version 6
 * keys next to the version 4 ones, and Drive refuses what a version 6 key signs.
 */
fun openPgpKeyVersion(key: ByteArray): Int? {
    fun at(index: Int) = key.getOrNull(index)?.toInt()?.and(0xFF)
    val tag = at(0) ?: return null
    if (tag and 0x80 == 0) return null
    val lengthOctets = if (tag and 0x40 != 0) {
        when (val first = at(1) ?: return null) {
            in 0..191 -> 1
            in 192..223 -> 2
            255 -> 5
            else -> return null // partial lengths are not allowed for keys
        }
    } else {
        when (tag and 0x03) {
            0 -> 1
            1 -> 2
            2 -> 4
            else -> 0
        }
    }
    return at(1 + lengthOctets)
}
