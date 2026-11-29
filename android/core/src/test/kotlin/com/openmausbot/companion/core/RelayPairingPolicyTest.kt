package com.openmausbot.companion.core

import kotlinx.serialization.json.*
import kotlin.test.*

class RelayPairingPolicyTest {
    private val v=CompanionJson.parseToJsonElement(javaClass.getResource("/relay-v1.json")!!.readText()).jsonObject
    private val cases=v["V7"]!!.jsonObject
    private fun JsonObject.s(k:String)=get(k)!!.jsonPrimitive.content
    private fun valid(name:String)=cases["valid"]!!.jsonArray.map{it.jsonObject}.first{it.s("name")==name}
    private fun invalid(name:String)=cases["invalid"]!!.jsonArray.map{it.jsonObject}.first{it.s("name")==name}
    private val base get()=valid("relay").s("value")
    private val decoded get()=CompanionJson.parseToJsonElement(RelayCrypto.unb64(base).decodeToString()).jsonObject

    @Test fun upstreamDescriptorVectors() {
        for (c in cases["valid"]!!.jsonArray.map{it.jsonObject}) {
            assertIs<RelayPairingPolicy.Parsed.Valid>(RelayPairingPolicy.parse(c.s("value")),c.s("name"))
        }
        for (c in cases["invalid"]!!.jsonArray.map{it.jsonObject}) {
            val actual=RelayPairingPolicy.parse(c.s("value"))
            if(c.s("outcome")=="update")assertEquals(RelayPairingPolicy.Parsed.Update,actual,c.s("name"))
            else assertEquals(RelayPairingPolicy.Parsed.Reject,actual,c.s("name"))
        }
    }

    @Test fun remoteReviewOnlyForAllowedRoutes() {
        assertIs<RelayReview.Confirm>(RelayPairingPolicy.review(base))
        assertEquals(RelayReview.LocalOnly,RelayPairingPolicy.review(valid("routes_local_with_relay").s("value")))
        assertEquals(RelayReview.RelayNotAvailable,RelayPairingPolicy.review(valid("direct_only").s("value")))
        assertEquals(RelayReview.UpdateRequired,RelayPairingPolicy.review(invalid("v2").s("value")))
        assertEquals(RelayReview.Invalid,RelayPairingPolicy.review(invalid("relay_host_other_domain").s("value")))
    }

    @Test fun authenticatedMetadataCannotReplaceIdentity() {
        val different=buildJsonObject { decoded.forEach{(k,x)->put(k,x)};put("k",RelayCrypto.b64(RelayCrypto.generate().second)) }
        assertEquals(RelayReview.IdentityChanged,RelayPairingPolicy.reviewAuthenticatedUpdate(base,different))
        val otherHost=buildJsonObject { decoded.forEach{(k,x)->put(k,x)};put("h",RelayCrypto.b64(ByteArray(16){9})) }
        assertEquals(RelayReview.IdentityChanged,RelayPairingPolicy.reviewAuthenticatedUpdate(base,otherHost))
        val restricted=buildJsonObject { decoded.forEach{(k,x)->put(k,x)};put("routes","local") }
        assertEquals(RelayReview.LocalOnly,RelayPairingPolicy.reviewAuthenticatedUpdate(base,restricted))
        val allowed=buildJsonObject { decoded.forEach{(k,x)->put(k,x)};put("r",buildJsonArray{add("relay2.openmausbot.com")}) }
        val a=assertIs<RelayReview.Confirm>(RelayPairingPolicy.reviewAuthenticatedUpdate(base,allowed))
        val b=assertIs<RelayReview.Confirm>(RelayPairingPolicy.review(base))
        assertEquals(b.identity.fingerprint,a.identity.fingerprint)
        assertEquals(listOf("relay2.openmausbot.com"),a.identity.relayNodes)
    }

    @Test fun malformedTypesAndUtf8Rejected() {
        for(k in listOf("k","v","r","h","routes")){
            val bad=buildJsonObject{decoded.forEach{(name,value)->put(name,value)};put(k,JsonNull)}
            assertEquals(RelayPairingPolicy.Parsed.Reject,RelayPairingPolicy.parse(bad))
        }
        assertEquals(RelayReview.Invalid,RelayPairingPolicy.review(RelayCrypto.b64(byteArrayOf(0xc3.toByte(),0x28))))
    }
}
