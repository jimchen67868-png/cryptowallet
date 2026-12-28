package com.example.wallet.chain

import org.junit.Assert.assertEquals
import org.junit.Test

class PolValidatorsTest {
    // trimmed from a captured response; the second entry is altered to check the filter
    private val json = """{"success":true,"result":[
        {"id":9,"name":"Infosys ","commissionPercent":0,"totalStaked":2.2845278621224827e+24,"status":"active","delegationEnabled":true,"performanceIndex":97.42857142857143},
        {"id":10,"name":"Pentagon Chain","commissionPercent":8,"totalStaked":4.5e+23,"status":"active","delegationEnabled":false,"performanceIndex":97.4}]}"""

    @Test fun keepsOnlyValidatorsThatAcceptDelegation() {
        val list = PolStaking.parseValidators(json)
        assertEquals(1, list.size)
        assertEquals("9", list[0].address)
        assertEquals("Infosys", list[0].name)
    }
}
