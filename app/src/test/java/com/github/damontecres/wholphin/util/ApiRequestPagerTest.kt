package com.github.damontecres.wholphin.util

import org.jellyfin.sdk.model.api.request.GetPersonsRequest
import org.junit.Assert.assertEquals
import org.junit.Test

class ApiRequestPagerTest {
    /**
     * [RequestPager] asks for page N with startIndex = N * pageSize, so a handler that drops the
     * start index makes every page repeat the first one.
     */
    @Test
    fun getPersonsHandlerKeepsThePageStart() {
        val prepared =
            GetPersonsHandler.prepare(
                GetPersonsRequest(),
                startIndex = 200,
                limit = 100,
                enableTotalRecordCount = false,
            )

        assertEquals(200, prepared.startIndex)
        assertEquals(100, prepared.limit)
    }
}
