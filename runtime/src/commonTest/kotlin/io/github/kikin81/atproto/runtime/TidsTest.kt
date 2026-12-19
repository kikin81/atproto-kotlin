package io.github.kikin81.atproto.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TidsTest {
    private val alphabet = "234567abcdefghijklmnopqrstuvwxyz"

    @Test
    fun shapeIsThirteenCharsFromSortableAlphabet() {
        val raw = Tids.next().raw
        assertEquals(13, raw.length)
        assertTrue(raw.all { it in alphabet }, raw)
        assertTrue(raw[0] in "234567abcdefghij", raw)
    }

    @Test
    fun roundTripsTimestamp() {
        val tid = Tids.next(nowMicros = 1_700_000_000_000_000, clockId = 0)
        assertEquals(1_700_000_000_000_000, Tids.timestampMicros(tid))
    }

    @Test
    fun clockIdOccupiesLowTenBits() {
        val a = Tids.next(nowMicros = 1_700_000_000_000_000, clockId = 0)
        val b = Tids.next(nowMicros = 1_700_000_000_000_000, clockId = 1023)
        assertEquals(1_700_000_000_000_000, Tids.timestampMicros(b))
        assertTrue(a.raw < b.raw)
    }

    @Test
    fun clockGoingBackwardsStillAdvancesPastPrevious() {
        val t = Tids.next(nowMicros = 1_700_000_000_000_000, clockId = 5)
        val next = Tids.next(previous = t, nowMicros = 1_699_999_999_000_000)
        assertEquals(Tids.timestampMicros(t) + 1, Tids.timestampMicros(next))
        assertTrue(next.raw > t.raw)
    }

    @Test
    fun chainedCallsWithFrozenClockAreStrictlyIncreasing() {
        var previous: Tid? = null
        repeat(100) {
            val tid = Tids.next(previous = previous, nowMicros = 1_700_000_000_000_000)
            previous?.let { assertTrue(tid.raw > it.raw, "${tid.raw} !> ${it.raw}") }
            previous = tid
        }
    }

    @Test
    fun clockOutsideValidRangeThrows() {
        assertFailsWith<IllegalArgumentException> { Tids.next(nowMicros = -1) }
        assertFailsWith<IllegalArgumentException> { Tids.next(nowMicros = 1L shl 53) }
    }
}
