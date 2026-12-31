// Apple key handling adapted from Ozone OAuth, Copyright (c) 2023 Christian De Angelis (MIT, see LICENSE),
// via https://github.com/tunjid/heron/tree/c65376284ec9f3c9cbaa90a516369ede1c12dfc9.
// Heron provider binding: Copyright 2024 Adetunji Dahunsi, Apache-2.0.
package io.github.kikin81.atproto.oauth

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.EC
import dev.whyoleg.cryptography.algorithms.EC.Curve.Companion.P256
import dev.whyoleg.cryptography.algorithms.ECDSA
import dev.whyoleg.cryptography.algorithms.SHA256
import dev.whyoleg.cryptography.providers.apple.Apple
import dev.whyoleg.cryptography.random.CryptographyRandom

actual typealias DpopPublicKey = ECDSA.PublicKey

internal actual class DpopKeyPair(val publicKey: ECDSA.PublicKey, val privateKey: ECDSA.PrivateKey)

internal actual fun generateKeyPair(): DpopKeyPair {
    val pair = CryptographyProvider.Apple.get(ECDSA).keyPairGenerator(P256).generateKeyBlocking()
    return DpopKeyPair(pair.publicKey, pair.privateKey)
}

internal actual fun importKeyPair(exported: DpopSigner.ExportedKeyPair): DpopKeyPair {
    val ecdsa = CryptographyProvider.Apple.get(ECDSA)
    return DpopKeyPair(
        ecdsa.publicKeyDecoder(P256).decodeFromByteArrayBlocking(EC.PublicKey.Format.DER, exported.publicKeyEncoded),
        ecdsa.privateKeyDecoder(P256).decodeFromByteArrayBlocking(EC.PrivateKey.Format.DER, exported.privateKeyEncoded),
    )
}

internal actual fun DpopKeyPair.export(): DpopSigner.ExportedKeyPair = DpopSigner.ExportedKeyPair(
    privateKey.encodeToByteArrayBlocking(EC.PrivateKey.Format.DER),
    publicKey.encodeToByteArrayBlocking(EC.PublicKey.Format.DER),
)

internal actual fun DpopKeyPair.publicKey(): DpopPublicKey = publicKey

internal actual fun DpopPublicKey.coordinates(): Pair<ByteArray, ByteArray> {
    val point = encodeToByteArrayBlocking(EC.PublicKey.Format.RAW)
    check(point.size == 65 && point[0] == 0x04.toByte()) { "Expected an uncompressed P-256 public key" }
    return point.copyOfRange(1, 33) to point.copyOfRange(33, 65)
}

internal actual fun DpopKeyPair.signEs256(input: ByteArray): ByteArray = privateKey.signatureGenerator(SHA256, ECDSA.SignatureFormat.RAW).generateSignatureBlocking(input)

internal actual fun sha256(input: ByteArray): ByteArray = CryptographyProvider.Apple.get(SHA256).hasher().hashBlocking(input)

internal actual fun randomBytes(size: Int): ByteArray = CryptographyRandom.nextBytes(size)

// Only trust explicit transport and Ktor pre-send failures on Apple platforms.
internal actual fun Throwable.isPlatformPreSendFailure(): Boolean = false
