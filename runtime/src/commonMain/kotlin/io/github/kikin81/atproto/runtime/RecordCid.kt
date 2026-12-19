package io.github.kikin81.atproto.runtime

import kotlinx.serialization.json.JsonObject

/** CIDv1 header: version 1, dag-cbor codec (0x71), sha2-256 (0x12), 32-byte digest (0x20). */
private val CID_V1_DAG_CBOR_SHA256_PREFIX: ByteArray = byteArrayOf(0x01, 0x71, 0x12, 0x20)

/**
 * Computes the CID a PDS assigns to [record]: a CIDv1 with the dag-cbor codec and
 * a sha2-256 digest of the record's canonical DAG-CBOR encoding ([encodeDagCbor]).
 *
 * [record] is the JSON form of the record, including `$type`, as returned by
 * [encodeRecord]. This lets a client reference a record (for example as a reply
 * parent) before the server has seen it.
 *
 * @throws IllegalArgumentException if [record] cannot be encoded as DAG-CBOR.
 */
public fun computeRecordCid(record: JsonObject): Cid {
    val digest = sha256(encodeDagCbor(record))
    return Cid("b" + base32Encode(CID_V1_DAG_CBOR_SHA256_PREFIX + digest))
}
