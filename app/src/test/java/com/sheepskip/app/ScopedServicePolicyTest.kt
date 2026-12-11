package com.sheepskip.app

import com.sheepskip.app.priv.ScopedServicePolicy
import org.junit.Assert.*
import org.junit.Test

class ScopedServicePolicyTest {
    @Test fun wssAloneAndPrivilegeAloneAreInsufficient() {
        assertFalse(ScopedServicePolicy.available(false, false))
        assertFalse(ScopedServicePolicy.available(true, false))
        assertFalse(ScopedServicePolicy.available(false, true))
        assertTrue(ScopedServicePolicy.available(true, true))
    }
    @Test fun unknownForegroundNeverMeansDeparture() {
        assertNull(ScopedServicePolicy.target(null, setOf("chosen.app")))
        assertNull(ScopedServicePolicy.target(" ", setOf("chosen.app")))
        assertEquals(true, ScopedServicePolicy.target("chosen.app", setOf("chosen.app")))
        assertEquals(false, ScopedServicePolicy.target("other.app", setOf("chosen.app")))
    }
    @Test fun userStopAndPauseBeatAutomaticRestoration() {
        assertTrue(ScopedServicePolicy.mayResume(false, false, true))
        assertFalse(ScopedServicePolicy.mayResume(true, false, true))
        assertFalse(ScopedServicePolicy.mayResume(false, true, true))
        assertFalse(ScopedServicePolicy.mayResume(false, false, false))
    }
}
