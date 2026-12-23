package com.socialhub.googlesheets.service;

import org.junit.jupiter.api.Test;

class GoogleSheetsReadGuardTest {
    @Test void rollingQuotaAndSharedAdc() { GoogleSheetsReadGuardSmoke.limits(); }
    @Test void cooldownAndRetryAfter() { GoogleSheetsReadGuardSmoke.cooldown(); }
    @Test void concurrentAdmissions() throws Exception { GoogleSheetsReadGuardSmoke.concurrency(); }
    @Test void exactTabAndQuotaDetection() throws Exception { GoogleSheetsReadGuardSmoke.metadata(); }
}
