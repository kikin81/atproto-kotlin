package io.github.kikin81.atproto.oauth

import java.net.ConnectException
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

actual typealias DpopPublicKey = ECPublicKey
internal actual typealias DpopKeyPair = KeyPair

internal actual fun generateKeyPair(): DpopKeyPair {
    val generator = KeyPairGenerator.getInstance("EC")
    generator.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
    return generator.generateKeyPair()
}

internal actual fun importKeyPair(exported: DpopSigner.ExportedKeyPair): DpopKeyPair {
    val factory = KeyFactory.getInstance("EC")
    val privateKey = factory.generatePrivate(PKCS8EncodedKeySpec(exported.privateKeyEncoded))
    val publicKey = factory.generatePublic(X509EncodedKeySpec(exported.publicKeyEncoded))
    return KeyPair(publicKey, privateKey)
}

internal actual fun DpopKeyPair.export(): DpopSigner.ExportedKeyPair = DpopSigner.ExportedKeyPair(private.encoded, public.encoded)

internal actual fun DpopKeyPair.publicKey(): DpopPublicKey = public as ECPublicKey

internal actual fun DpopPublicKey.coordinates(): Pair<ByteArray, ByteArray> = w.affineX.toByteArray().padOrTrimTo32() to w.affineY.toByteArray().padOrTrimTo32()

internal actual fun sha256(input: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(input)

internal actual fun randomBytes(size: Int): ByteArray = ByteArray(size).also(SecureRandom()::nextBytes)

internal actual fun Throwable.isPlatformPreSendFailure(): Boolean = this is UnknownHostException || this is ConnectException || this is UnresolvedAddressException

internal actual fun DpopKeyPair.signEs256(input: ByteArray): ByteArray {
    // Android doesn't have SHA256withECDSAinP1363Format — use the
    // standard DER-encoded signature and convert to the fixed-length
    // IEEE P1363 format (64 bytes: 32-byte r || 32-byte s) that
    // JWS/JWT ES256 requires.
    val sig = Signature.getInstance("SHA256withECDSA")
    sig.initSign(private)
    sig.update(input)
    val derSig = sig.sign()
    return derToP1363(derSig)
}

/**
 * Converts a DER-encoded ECDSA signature to the fixed-length IEEE
 * P1363 format used by JWS. DER structure:
 * ```
 * SEQUENCE { INTEGER r, INTEGER s }
 * ```
 * P1363 output: exactly 64 bytes (32-byte r || 32-byte s), each
 * zero-padded or trimmed from BigInteger's two's-complement encoding.
 */
private fun derToP1363(der: ByteArray): ByteArray {
    // Parse DER: 0x30 <len> 0x02 <rLen> <r...> 0x02 <sLen> <s...>
    var offset = 0
    check(der[offset++].toInt() == 0x30) { "Expected SEQUENCE tag" }
    // skip sequence length (may be 1 or 2 bytes)
    if (der[offset].toInt() and 0x80 != 0) offset += (der[offset].toInt() and 0x7F) + 1 else offset++

    check(der[offset++].toInt() == 0x02) { "Expected INTEGER tag for r" }
    val rLen = der[offset++].toInt() and 0xFF
    val rBytes = der.copyOfRange(offset, offset + rLen)
    offset += rLen

    check(der[offset++].toInt() == 0x02) { "Expected INTEGER tag for s" }
    val sLen = der[offset++].toInt() and 0xFF
    val sBytes = der.copyOfRange(offset, offset + sLen)

    val result = ByteArray(64)
    rBytes.padOrTrimTo32().copyInto(result, 0)
    sBytes.padOrTrimTo32().copyInto(result, 32)
    return result
}

/**
 * Trims or zero-pads a BigInteger byte array to exactly 32 bytes.
 * BigInteger.toByteArray() can return 33 bytes (leading sign byte)
 * or fewer than 32 bytes for small values.
 */
private fun ByteArray.padOrTrimTo32(): ByteArray = when {
    size == 32 -> this
    size > 32 -> copyOfRange(size - 32, size)
    else -> ByteArray(32 - size) + this
}
