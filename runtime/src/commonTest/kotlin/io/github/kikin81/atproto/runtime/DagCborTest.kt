package io.github.kikin81.atproto.runtime

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DagCborTest {
    private fun hex(json: String): String = encodeDagCbor(Json.parseToJsonElement(json)).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    @Test
    fun mapKeysAreSortedByLengthThenBytewise() {
        assertEquals("a361610361620162616102", hex("""{"b":1,"aa":2,"a":3}"""))
    }

    @Test
    fun integersUseShortestEncoding() {
        assertEquals("17", hex("23"))
        assertEquals("1818", hex("24"))
        assertEquals("18ff", hex("255"))
        assertEquals("190100", hex("256"))
        assertEquals("19ffff", hex("65535"))
        assertEquals("1a00010000", hex("65536"))
        assertEquals("1b0000000100000000", hex("4294967296"))
        assertEquals("20", hex("-1"))
        assertEquals("3818", hex("-25"))
    }

    @Test
    fun simpleValuesStringsAndEmptyContainers() {
        assertEquals("f6", hex("null"))
        assertEquals("f5", hex("true"))
        assertEquals("f4", hex("false"))
        assertEquals("62c3a9", hex("\"é\""))
        assertEquals("80", hex("[]"))
        assertEquals("a0", hex("{}"))
    }

    @Test
    fun nonIntegerNumbersThrow() {
        assertFailsWith<IllegalArgumentException> { hex("1.5") }
        assertFailsWith<IllegalArgumentException> { hex("1e3") }
    }

    @Test
    fun integerOutsideLongThrows() {
        assertFailsWith<IllegalArgumentException> { hex("9223372036854775808") }
    }

    @Test
    fun bytesObjectBecomesByteString() {
        assertEquals("43010203", hex("""{"${'$'}bytes":"AQID"}"""))
    }

    @Test
    fun malformedBytesObjectThrows() {
        assertFailsWith<IllegalArgumentException> { hex("""{"${'$'}bytes":1}""") }
    }

    @Test
    fun linkObjectBecomesTag42() {
        val out = encodeDagCbor(Json.parseToJsonElement("""{"${'$'}link":"bafyreigbtj4x7ip5legnfznufuopl4sg4knzc2cof6duas4b3q2fy6swua"}"""))
        val h = out.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        assertTrue(h.startsWith("d82a58250001711220"), h)
        assertEquals(41, out.size)
    }

    @Test
    fun nonCidV1LinksThrow() {
        assertFailsWith<IllegalArgumentException> { hex("""{"${'$'}link":"QmYwAPJzv5CZsnA625s3Xf2nemtYgPpHdWEz79ojWnPbdG"}""") }
        assertFailsWith<IllegalArgumentException> { hex("""{"${'$'}link":"zb2rhe5P4gXftAwvA4eXQ5HJwsER2owDyS9sKaQRRVQPn93bA"}""") }
        assertFailsWith<IllegalArgumentException> { hex("""{"${'$'}link":5}""") }
    }

    @Test
    fun truncatedCidLinksThrow() {
        assertFailsWith<IllegalArgumentException> { hex("""{"${'$'}link":"bafy"}""") }
        assertFailsWith<IllegalArgumentException> {
            hex("""{"${'$'}link":"bafyreigbtj4x7ip5legnfznufuopl4sg4knzc2cof6duas4b3q2fy6swu"}""")
        }
    }
}
