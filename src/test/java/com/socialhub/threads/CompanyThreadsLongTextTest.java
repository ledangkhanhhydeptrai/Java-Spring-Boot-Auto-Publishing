package com.socialhub.threads;

import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

class CompanyThreadsLongTextTest {
    @Test void preservesLegacyTextAndBoundary() {
        String input="a".repeat(500);
        assertFalse(CompanyThreadsLongText.requiresParts(input));
        assertEquals(input,CompanyThreadsLongText.split(input).getFirst());
        assertEquals(2,CompanyThreadsLongText.split(input+"b").size());
    }
    @Test void originalVietnameseAndEmojiRoundTrip() {
        String input=("Tiếng Việt, tiếng Anh 👩‍👧‍👦 🥲\nHọc từ trong ngữ cảnh, mỗi ngày. ").repeat(30).strip();
        var parts=CompanyThreadsLongText.split(input);
        assertTrue(parts.size()>1);
        assertEquals(input,String.join("",parts));
        for(String part:parts) {
            assertFalse(part.isBlank());
            assertTrue(part.getBytes(StandardCharsets.UTF_8).length<=500);
            assertFalse(Character.isHighSurrogate(part.charAt(part.length()-1)));
            assertFalse(Character.isLowSurrogate(part.charAt(0)));
        }
    }
    @Test void invalidTextNeverProducesLossyPlan() {
        assertFalse(CompanyThreadsLongText.supported(" "));
        assertFalse(CompanyThreadsLongText.supported("a".repeat(32768)));
    }
}
