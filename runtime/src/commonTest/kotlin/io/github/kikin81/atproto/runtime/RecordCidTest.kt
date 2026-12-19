package io.github.kikin81.atproto.runtime

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

class RecordCidTest {
    @Test
    fun emptyMap() {
        assertEquals(
            Cid("bafyreigbtj4x7ip5legnfznufuopl4sg4knzc2cof6duas4b3q2fy6swua"),
            computeRecordCid(JsonObject(mapOf())),
        )
    }

    @Test
    fun keyOrderDoesNotMatter() {
        assertEquals(
            Cid("bafyreicxw42edr4omm743u4ki2flxxtouo6dhad2rsbwuyd6ebx42dfptq"),
            computeRecordCid(Json.parseToJsonElement("""{"b":1,"aa":2,"a":3}""").jsonObject),
        )
    }
}
