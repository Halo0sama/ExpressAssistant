package com.halo.expressassistant.api

import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TbOrdersTest {
    @Test fun expiredSessionIsNotReportedAsAnEmptyOrderList() {
        assertThrows(PlatformSessionExpired::class.java) {
            TbOrders.parseBoughtList("""mtopjsonp1({"ret":["FAIL_SYS_SESSION_EXPIRED::Session expired"],"data":{}})""")
        }
    }

    @Test fun authorizedEmptyResponseStillSucceeds() {
        assertTrue(TbOrders.parseBoughtList("""mtopjsonp1({"ret":["SUCCESS::调用成功"],"data":{}})""").isEmpty())
    }
}
