package com.lenskart.bnotes

import com.lenskart.bnotes.model.OfflineVerification
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineVerificationTest {
    @Test fun wifiMayBeActiveInAirplaneMode() {
        assertFalse(OfflineVerification(airplaneModeOn = true, hasNetworkConnection = true).isStrictlyOffline)
        assertFalse(OfflineVerification(false, true).isStrictlyOffline)
    }

    @Test fun offlineBadgeNeedsBothNetworkAbsenceAndPermissionAbsence() {
        assertTrue(OfflineVerification(true, false).isStrictlyOffline)
        assertTrue(OfflineVerification(false, false).isStrictlyOffline)
        assertFalse(OfflineVerification(true, false, hasInternetPermission = true).isStrictlyOffline)
    }
}
