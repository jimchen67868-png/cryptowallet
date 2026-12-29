package com.example.wallet.data

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class FeeCheckTest {
    @Test fun flagsOnlyAboveFivePercent() {
        assertNull(FeeCheck.warning(0.5, 10.0))
        assertNotNull(FeeCheck.warning(0.6, 10.0))
        assertNull(FeeCheck.warning(1.0, 0.0))
    }
}
