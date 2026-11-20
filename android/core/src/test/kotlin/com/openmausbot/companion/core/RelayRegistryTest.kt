package com.openmausbot.companion.core

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import kotlin.test.*

/** Public metadata fixtures: no real server or device credentials. */
class RelayRegistryTest {
    private fun descriptor(host:Int,key:ByteArray=RelayCrypto.generate().second)=
        buildJsonObject{
            put("v",1)
            put("k",RelayCrypto.b64(key))
            put("h",RelayCrypto.b64(ByteArray(16){host.toByte()}))
            put("r",buildJsonArray{add("relay1.openmausbot.com")})
        }
    private fun encoded(obj:JsonObject)=RelayCrypto.b64(obj.toString().encodeToByteArray())
    private fun saved(id:String,d:JsonObject)=Connection(
        id=id,name=id,host="relay-only.invalid",port=443,relayDescriptor=encoded(d)
    )

    @Test fun sharedPlaceholderNeverMergesDifferentPins(){
        val first=descriptor(1)
        val a=saved("a",first)
        val b=saved("b",descriptor(2))
        val legacy=Connection(id="legacy",name="legacy",host="relay-only.invalid",port=443)
        val registry=ConnectionRegistry(listOf(a,b,legacy),"a")
        assertEquals(a,registry.matchingConnection(saved("new",first)))
        assertNull(registry.matchingConnection(saved("c",descriptor(3))))
        val differentKeySameHost=descriptor(1)
        assertNull(registry.matchingConnection(saved("d",differentKeySameHost)))
        assertEquals(legacy,registry.matchingConnection(legacy.copy(id="new-legacy")))
        assertNull(ConnectionRegistry(listOf(a,b),"a").matchingConnection(legacy))
    }

    @Test fun relayOnlySnapshotMayHaveNoDirectEndpoints(){
        val d=descriptor(1)
        val raw=buildJsonObject{
            put("serverName","VPS");put("endpoints",JsonArray(emptyList()));put("e2e",d)
        }
        val metadata=CompanionJson.decodeFromString<CompanionConnectionMetadata>(raw.toString())
        assertEquals(d,metadata.e2e)
        assertTrue(metadata.endpoints.isEmpty())
        for(bad in listOf(
            buildJsonObject{put("serverName","VPS");put("endpoints",JsonArray(emptyList()))},
            buildJsonObject{put("serverName","VPS");put("endpoints",JsonArray(emptyList()));put("e2e",buildJsonObject{put("v",1)})},
            buildJsonObject{put("serverName","VPS");put("e2e",d)}
        )){
            assertFailsWith<SerializationException>{
                CompanionJson.decodeFromString<CompanionConnectionMetadata>(bad.toString())
            }
        }
    }
}
