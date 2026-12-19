package io.github.kikin81.atproto.runtime

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.io.encoding.Base64

private const val LINK_KEY = "\$link"
private const val BYTES_KEY = "\$bytes"

private const val MAJOR_UNSIGNED = 0
private const val MAJOR_NEGATIVE = 1
private const val MAJOR_BYTES = 2
private const val MAJOR_TEXT = 3
private const val MAJOR_ARRAY = 4
private const val MAJOR_MAP = 5
private const val MAJOR_TAG = 6
private const val MAJOR_SIMPLE = 7

private const val CID_TAG = 42L

/**
 * Encodes an AT Protocol JSON value as canonical DAG-CBOR.
 *
 * This is the encoding PDSes hash to produce a record's CID. It follows the
 * atproto data model: map keys sorted by UTF-8 length then bytewise, integers in
 * their shortest form, no floating point, `{"$link": "<cid>"}` as a CBOR tag 42
 * CID link, and `{"$bytes": "<base64>"}` as a byte string.
 *
 * @throws IllegalArgumentException for a non-integer number, an integer outside
 *   the [Long] range, or a malformed `$link` / `$bytes` object.
 */
public fun encodeDagCbor(value: JsonElement): ByteArray {
    val out = ByteSink()
    writeElement(out, value)
    return out.toByteArray()
}

private class ByteSink {
    private var buf = ByteArray(256)
    private var size = 0

    fun write(b: Int) {
        ensure(1)
        buf[size++] = b.toByte()
    }

    fun write(bytes: ByteArray) {
        ensure(bytes.size)
        bytes.copyInto(buf, size)
        size += bytes.size
    }

    private fun ensure(extra: Int) {
        if (size + extra > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, size + extra))
    }

    fun toByteArray(): ByteArray = buf.copyOf(size)
}

private fun writeHead(out: ByteSink, major: Int, argument: Long) {
    val m = major shl 5
    when {
        argument < 24 -> out.write(m or argument.toInt())

        argument <= 0xff -> {
            out.write(m or 24)
            out.write(argument.toInt())
        }

        argument <= 0xffff -> {
            out.write(m or 25)
            for (shift in intArrayOf(8, 0)) out.write(((argument shr shift) and 0xff).toInt())
        }

        argument <= 0xffffffffL -> {
            out.write(m or 26)
            for (shift in intArrayOf(24, 16, 8, 0)) out.write(((argument shr shift) and 0xff).toInt())
        }

        else -> {
            out.write(m or 27)
            for (shift in intArrayOf(56, 48, 40, 32, 24, 16, 8, 0)) out.write(((argument shr shift) and 0xff).toInt())
        }
    }
}

private fun writeElement(out: ByteSink, element: JsonElement) {
    when (element) {
        is JsonNull -> out.write((MAJOR_SIMPLE shl 5) or 22)
        is JsonPrimitive -> writePrimitive(out, element)
        is JsonArray -> {
            writeHead(out, MAJOR_ARRAY, element.size.toLong())
            element.forEach { writeElement(out, it) }
        }
        is JsonObject -> writeObject(out, element)
    }
}

private fun writePrimitive(out: ByteSink, primitive: JsonPrimitive) {
    if (primitive.isString) {
        val bytes = primitive.content.encodeToByteArray()
        writeHead(out, MAJOR_TEXT, bytes.size.toLong())
        out.write(bytes)
        return
    }
    when (val content = primitive.content) {
        "true" -> out.write((MAJOR_SIMPLE shl 5) or 21)
        "false" -> out.write((MAJOR_SIMPLE shl 5) or 20)
        else -> {
            val n = requireNotNull(content.toLongOrNull()) { "DAG-CBOR allows only integers in the Long range, got $content" }
            if (n >= 0) writeHead(out, MAJOR_UNSIGNED, n) else writeHead(out, MAJOR_NEGATIVE, -1 - n)
        }
    }
}

private fun writeObject(out: ByteSink, obj: JsonObject) {
    if (obj.size == 1) {
        obj[LINK_KEY]?.let {
            val text = requireNotNull((it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content) { "\$link must be a string" }
            val cid = decodeCidV1(text)
            writeHead(out, MAJOR_TAG, CID_TAG)
            writeHead(out, MAJOR_BYTES, (cid.size + 1).toLong())
            out.write(0x00)
            out.write(cid)
            return
        }
        obj[BYTES_KEY]?.let {
            val text = requireNotNull((it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content) { "\$bytes must be a string" }
            val bytes = Base64.Default.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL).decode(text)
            writeHead(out, MAJOR_BYTES, bytes.size.toLong())
            out.write(bytes)
            return
        }
    }
    val keys = obj.keys.map { it to it.encodeToByteArray() }.sortedWith { a, b ->
        if (a.second.size != b.second.size) {
            a.second.size - b.second.size
        } else {
            var cmp = 0
            for (i in a.second.indices) {
                cmp = (a.second[i].toInt() and 0xff) - (b.second[i].toInt() and 0xff)
                if (cmp != 0) break
            }
            cmp
        }
    }
    writeHead(out, MAJOR_MAP, keys.size.toLong())
    for ((key, keyBytes) in keys) {
        writeHead(out, MAJOR_TEXT, keyBytes.size.toLong())
        out.write(keyBytes)
        writeElement(out, obj.getValue(key))
    }
}

/**
 * Decodes a multibase-`b` (lower-case base32) CIDv1 string to its binary form,
 * checking its structure: version, codec, multihash code and length, digest.
 */
private fun decodeCidV1(text: String): ByteArray {
    require(text.startsWith("b")) { "Only base32 (multibase 'b') CIDv1 links are supported: $text" }
    val bytes = base32Decode(text.substring(1))
    require(bytes.isNotEmpty() && bytes[0] == 0x01.toByte()) { "Not a CIDv1: $text" }
    var offset = 1
    // codec, multihash code and multihash length are each an unsigned varint.
    offset = skipVarint(bytes, offset, text) // codec
    offset = skipVarint(bytes, offset, text) // multihash code
    val lengthStart = offset
    offset = skipVarint(bytes, offset, text)
    require(offset - lengthStart == 1) { "Unsupported multihash length in CID: $text" }
    val digestLength = bytes[lengthStart].toInt()
    require(bytes.size - offset == digestLength) { "CID digest length does not match its multihash header: $text" }
    return bytes
}

private fun skipVarint(bytes: ByteArray, start: Int, text: String): Int {
    var i = start
    while (true) {
        require(i < bytes.size) { "Truncated CID: $text" }
        if (bytes[i++].toInt() and 0x80 == 0) return i
    }
}
