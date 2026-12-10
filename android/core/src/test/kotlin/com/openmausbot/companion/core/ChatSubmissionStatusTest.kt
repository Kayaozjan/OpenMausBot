package com.openmausbot.companion.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatSubmissionStatusTest {
    @Test fun submissionNeverClaimsReport() {
        assertTrue(ChatSubmissionStatus.AWAITING.messageFa.contains("دریافت نشده"))
        assertTrue(ChatSubmissionStatus.QUEUED.messageFa.contains("اجرا نشده"))
    }

    @Test fun statusCodesAreNotSuccess() {
        assertEquals(ChatSubmissionStatus.FORBIDDEN, ChatSubmissionStatus.fromHttpError(403))
        assertEquals(ChatSubmissionStatus.UNAVAILABLE, ChatSubmissionStatus.fromHttpError(503))
        assertEquals(ChatSubmissionStatus.BUSY, ChatSubmissionStatus.fromHttpError(409))
        assertEquals(ChatSubmissionStatus.UNCONFIRMED, ChatSubmissionStatus.fromHttpError(null))
        assertFalse(ChatSubmissionStatus.FORBIDDEN.messageFa == ChatSubmissionStatus.UNAVAILABLE.messageFa)
    }

    @Test fun staleDuplicateAndForeignChatDoNotSettle() {
        val t = ChatSubmissionTracker()
        val stale = t.start()
        val active = t.start()
        val foreign = ChatSubmissionTracker().start()
        assertNull(t.settle(stale, ChatSubmissionStatus.FORBIDDEN))
        assertNull(t.settle(foreign, ChatSubmissionStatus.UNAVAILABLE))
        assertNull(t.settle(active, ChatSubmissionStatus.SENDING))
        assertEquals(ChatSubmissionStatus.AWAITING, t.settle(active, ChatSubmissionStatus.AWAITING))
        assertNull(t.settle(active, ChatSubmissionStatus.FORBIDDEN))
    }
}
