package com.openmausbot.companion.core

import kotlin.test.*
import kotlinx.serialization.json.*

class GeminiRelayOutboxTest {
    @Test fun retriesPreserveSequenceAndPayload() {
        val q = GeminiRelayOutbox("session", "fixture-token")
        q.connected()
        q.heard("test", 1, 2)
        assertTrue(q.delegate("d1", 3))
        val first = q.batch()!!
        assertEquals(0L, first.from)
        assertEquals(3, first.count)
        assertEquals(listOf("connected", "heard", "delegate"), first.body["events"]!!.jsonArray.map { it.jsonObject["type"]!!.jsonPrimitive.content })
        q.spoke(4, 5)
        assertSame(first, q.batch())
        assertFalse(first.toString().contains("fixture-token"))
        q.acknowledge(first)
        val next = q.batch()!!
        assertEquals(3L, next.from)
        assertEquals(1, next.count)
        assertFails { q.acknowledge(first) }
        q.acknowledge(next)
        assertNull(q.batch())
    }

    @Test fun noToolActionWithoutFreshSpeech() {
        val q = GeminiRelayOutbox("session", "fixture-token")
        q.connected()
        assertFalse(q.delegate("d1", 1))
        q.heard("   ", 1, 2)
        assertFalse(q.delegate("d1", 2))
        q.heard("test", 3, 4)
        assertTrue(q.delegate("d1", 4))
        assertFalse(q.delegate("d2", 5))
        q.heard("next", 6, 7)
        assertFalse(q.delegate("d1", 7))
        assertTrue(q.delegate("d2", 7))
        q.ended("hung_up")
        assertFails { q.heard("later", 10, 11) }
    }

    @Test fun batchesAreBounded() {
        val q = GeminiRelayOutbox("session", "fixture-token")
        q.connected()
        repeat(25) { q.spoke(1, 2) }
        val first = q.batch()!!
        assertEquals(20, first.count)
        q.acknowledge(first)
        assertEquals(20L, q.batch()!!.from)
        assertEquals(6, q.batch()!!.count)
        assertEquals(true, q.pollBody()["wait"]!!.jsonPrimitive.boolean)
        assertFalse(q.toString().contains("fixture-token"))
    }
}
