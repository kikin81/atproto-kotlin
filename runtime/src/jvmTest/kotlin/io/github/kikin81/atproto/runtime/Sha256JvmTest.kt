package io.github.kikin81.atproto.runtime

import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals

class Sha256JvmTest {
    @Test
    fun matchesMessageDigestAcrossBlockBoundaries() {
        for (size in listOf(1000, 55, 56, 63, 64, 65, 119, 120, 128)) {
            val input = ByteArray(size) { 0x61 }
            assertContentEquals(MessageDigest.getInstance("SHA-256").digest(input), sha256(input), "size $size")
        }
    }
}
