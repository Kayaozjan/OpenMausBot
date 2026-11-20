package com.openmausbot.companion.core

import kotlin.test.*

class TechochefUpdatePolicyTest {
    val pkg = "com.openmausbot.companion.preview"
    val offer = TechochefRelease(pkg,"preview",10502,"1.5.2-preview",
        "https://github.com/ghsmohamad-tech/techochef-voice-preview/releases/tag/test-preview","a".repeat(64))
    @Test fun acceptsOnlyNewerMatchingEdition() {
        assertEquals(offer, TechochefUpdatePolicy.accept(offer,pkg,10501))
        assertNull(TechochefUpdatePolicy.accept(offer,pkg,10502))
        assertNull(TechochefUpdatePolicy.accept(offer,"com.techochef.mausbot",10501))
        assertNull(TechochefUpdatePolicy.accept(offer.copy(channel="stable"),pkg,10501))
    }
    @Test fun rejectsForeignOrAmbiguousPublisher() {
        for(url in listOf("http://github.com/ghsmohamad-tech/techochef-voice-preview/releases/tag/a",
            "https://github.com.evil.test/ghsmohamad-tech/techochef-voice-preview/releases/tag/a",
            "https://github.com/other/repo/releases/tag/a",offer.url+"?token=x",offer.url+"#foo",
            "https://user@github.com/ghsmohamad-tech/techochef-voice-preview/releases/tag/a")){
            assertNull(TechochefUpdatePolicy.accept(offer.copy(url=url),pkg,10501))
        }
        assertNull(TechochefUpdatePolicy.accept(offer.copy(sha256=null),pkg,10501))
    }
    @Test fun stableUsesExactPlayPackage() {
        val customer = "com.techochef.mausbot"
        val stable = TechochefRelease(customer,"stable",10502,"1.5.2","https://play.google.com/store/apps/details?id=$customer")
        assertEquals(stable,TechochefUpdatePolicy.accept(stable,customer,10501))
        assertNull(TechochefUpdatePolicy.accept(stable.copy(url=stable.url+"&extra=1"),customer,10501))
    }
}
