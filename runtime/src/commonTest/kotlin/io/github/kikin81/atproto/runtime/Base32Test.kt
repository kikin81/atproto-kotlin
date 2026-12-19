package io.github.kikin81.atproto.runtime

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

class Base32Test {
    @Test
    fun decodeReturnsWhatEncodeProduced() {
        for (size in listOf(0, 1, 5, 36)) {
            val bytes = ByteArray(size) { (it * 37 + 11).toByte() }
            assertContentEquals(bytes, base32Decode(base32Encode(bytes)), "size $size")
        }
    }

    @Test
    fun invalidCharacterThrows() {
        assertFailsWith<IllegalArgumentException> { base32Decode("ab1") }
    }
}
