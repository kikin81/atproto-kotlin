package io.github.kikin81.atproto.runtime

/** RFC 4648 base32 alphabet, lower case, as used by multibase `b`. */
internal const val BASE32_ALPHABET: String = "abcdefghijklmnopqrstuvwxyz234567"

/** Encodes [bytes] as unpadded base32 using [alphabet]. */
internal fun base32Encode(bytes: ByteArray, alphabet: String = BASE32_ALPHABET): String {
    val out = StringBuilder((bytes.size * 8 + 4) / 5)
    var buffer = 0
    var bits = 0
    for (b in bytes) {
        buffer = (buffer shl 8) or (b.toInt() and 0xff)
        bits += 8
        while (bits >= 5) {
            out.append(alphabet[(buffer shr (bits - 5)) and 0x1f])
            bits -= 5
        }
        buffer = buffer and ((1 shl bits) - 1)
    }
    if (bits > 0) out.append(alphabet[(buffer shl (5 - bits)) and 0x1f])
    return out.toString()
}

/**
 * Decodes unpadded base32 [text] using [alphabet].
 *
 * @throws IllegalArgumentException on a character outside the alphabet.
 */
internal fun base32Decode(text: String, alphabet: String = BASE32_ALPHABET): ByteArray {
    val maxBytes = text.length * 5 / 8
    val out = ByteArray(maxBytes)
    var outSize = 0
    var buffer = 0
    var bits = 0
    for (c in text) {
        val v = alphabet.indexOf(c)
        require(v >= 0) { "Invalid base32 character '$c'" }
        buffer = (buffer shl 5) or v
        bits += 5
        if (bits >= 8) {
            out[outSize++] = ((buffer shr (bits - 8)) and 0xff).toByte()
            bits -= 8
            buffer = buffer and ((1 shl bits) - 1)
        }
    }
    return if (outSize == maxBytes) out else out.copyOf(outSize)
}
