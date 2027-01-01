package io.github.kikin81.atproto.oauth

import dev.whyoleg.cryptography.algorithms.ECDSA
import dev.whyoleg.cryptography.algorithms.SHA256
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DpopSignerTest {
    @Test
    fun signatureVerifiesWithPublicKey() {
        val signer = DpopSigner.generate()
        assertValidProof(signer, signer.publicKey)
    }

    @Test
    fun restoredSignerSignsWithTheOriginalKey() {
        val original = DpopSigner.generate()
        val restored = DpopSigner.fromExported(original.exportKeyPair())
        assertEquals(DpopSigner.jwkThumbprint(original.publicKey), DpopSigner.jwkThumbprint(restored.publicKey))
        assertValidProof(restored, original.publicKey)
    }

    @Test
    fun restoresPersistedPkcs8AndX509Keys() {
        // Public P-256 example from RFC 6979 A.2.5, encoded by OpenSSL independently of the Apple provider.
        val fixture = DpopSigner.ExportedKeyPair(
            privateKeyEncoded = Base64.decode(
                "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgya+p2EW6dRZrXCFX" +
                    "Z7HWk05Qw9s26JsSe4piKxIPZyGhRANCAARg/tS6JVqdMclh63TGNW1owEm4kjth" +
                    "+mzmaWIuYPKftnkD/hAIuLyZpBrp6VYovGTy8bIMLX6fUXejwpTURiKZ",
            ),
            publicKeyEncoded = Base64.decode(
                "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEYP7UuiVanTHJYet0xjVtaMBJuJI7" +
                    "Yfps5mliLmDyn7Z5A/4QCLi8maQa6elWKLxk8vGyDC1+n1F3o8KU1EYimQ==",
            ),
        )
        val signer = DpopSigner.fromExported(fixture)
        assertContentEquals(fixture.publicKeyEncoded, signer.exportKeyPair().publicKeyEncoded)
        assertValidProof(signer, signer.publicKey)
    }

    private fun assertValidProof(signer: DpopSigner, publicKey: DpopPublicKey) {
        val parts = signer.sign("POST", "https://pds.example.com/oauth/token").split('.')
        assertEquals(3, parts.size)
        val input = "${parts[0]}.${parts[1]}".encodeToByteArray()
        val signature = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).decode(parts[2])
        assertEquals(64, signature.size, "ES256 requires a raw 32-byte r and 32-byte s")
        val verifier = publicKey.signatureVerifier(SHA256, ECDSA.SignatureFormat.RAW)
        assertTrue(verifier.tryVerifySignatureBlocking(input, signature))
    }
}
