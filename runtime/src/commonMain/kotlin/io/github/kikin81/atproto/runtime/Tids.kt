package io.github.kikin81.atproto.runtime

import kotlin.random.Random
import kotlin.time.Clock

private const val TID_ALPHABET = "234567abcdefghijklmnopqrstuvwxyz"
private const val TID_LENGTH = 13
private const val CLOCK_ID_BITS = 10
private const val CLOCK_ID_MASK = (1 shl CLOCK_ID_BITS) - 1

/**
 * Generates and reads TIDs, the timestamp-based record keys of the AT Protocol.
 *
 * A TID is a 64-bit value (a zero top bit, a 53-bit microsecond timestamp, a
 * 10-bit clock id) written as 13 characters of big-endian, sortable base32, so
 * TIDs sort lexicographically in creation order.
 */
public object Tids {
    /**
     * Returns a new TID.
     *
     * When [previous] is given the result is strictly greater than it, even if
     * [nowMicros] is not (a frozen or backwards clock): the timestamp becomes
     * `previous` + 1 microsecond. Pass the last TID you issued to keep a batch
     * ordered.
     *
     * @param previous the last TID issued by the caller, if any.
     * @param nowMicros the current time in microseconds since the Unix epoch.
     * @param clockId a value in `0..1023` distinguishing writers; random by default.
     * @throws IllegalArgumentException if [clockId] is outside `0..1023`, if the
     *   timestamp used (after the [previous] adjustment) is negative or not below
     *   2^53 microseconds, or if [previous] is not a well-formed TID.
     */
    public fun next(
        previous: Tid? = null,
        nowMicros: Long = currentMicros(),
        clockId: Int = Random.nextInt(CLOCK_ID_MASK + 1),
    ): Tid {
        require(clockId in 0..CLOCK_ID_MASK) { "clockId must be in 0..$CLOCK_ID_MASK, got $clockId" }
        val micros = if (previous != null) maxOf(nowMicros, timestampMicros(previous) + 1) else nowMicros
        require(micros in 0 until (1L shl 53)) { "TID timestamp must be in 0 until 2^53 microseconds, got $micros" }
        var value = (micros shl CLOCK_ID_BITS) or clockId.toLong()
        val chars = CharArray(TID_LENGTH)
        for (i in TID_LENGTH - 1 downTo 0) {
            chars[i] = TID_ALPHABET[(value and 0x1f).toInt()]
            value = value ushr 5
        }
        return Tid(chars.concatToString())
    }

    /**
     * Returns the timestamp of [tid] in microseconds since the Unix epoch.
     *
     * @throws IllegalArgumentException if [tid] is not a well-formed TID.
     */
    public fun timestampMicros(tid: Tid): Long {
        val raw = tid.raw
        require(raw.length == TID_LENGTH) { "A TID is $TID_LENGTH characters, got '$raw'" }
        require(TID_ALPHABET.indexOf(raw[0]) in 0..15) { "TID first character must be one of '234567abcdefghij': '$raw'" }
        var value = 0L
        for (c in raw) {
            val v = TID_ALPHABET.indexOf(c)
            require(v >= 0) { "Invalid TID character '$c' in '$raw'" }
            value = (value shl 5) or v.toLong()
        }
        return value ushr CLOCK_ID_BITS
    }

    private fun currentMicros(): Long {
        val now = Clock.System.now()
        return now.epochSeconds * 1_000_000 + now.nanosecondsOfSecond / 1_000
    }
}
