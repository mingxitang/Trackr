package com.trackr.core.network.remote.lenz

import com.trackr.core.model.TransitCity
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LenzApiClientTest {
    @Test
    fun routesAndReachabilityOnlyUseBundledServers() = runBlocking {
        val client = LenzApiClient()
        val city = TransitCity("lz:范县", "范县", lenzServerIp = "127.0.0.1", lenzServerPort = 443)
        assertTrue(client.citiesForSearch(city).all { it.lenzServerIp != city.lenzServerIp })
        assertFalse(client.isServerReachable(city))
        assertEquals(emptyList(), client.searchLines("127.0.0.1", 443, "1"))
        assertFailsWith<IllegalArgumentException> {
            client.getLineDetail(LenzIds.LineRef("127.0.0.1", 443, "1", 0, "1路"))
        }
        Unit
    }
}
