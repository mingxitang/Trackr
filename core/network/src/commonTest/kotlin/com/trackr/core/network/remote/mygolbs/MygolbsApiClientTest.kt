package com.trackr.core.network.remote.mygolbs

import com.trackr.core.model.DataSourceType
import com.trackr.core.network.provider.model.LineDetailRequest
import com.trackr.core.network.provider.mygolbs.MygolbsTransitProvider
import com.trackr.core.network.testing.MockReply
import com.trackr.core.network.testing.mockHttpClient
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class MygolbsApiClientTest {
    @Test
    fun searchResultCanLoadStopsAndRealtimeArrival() = runBlocking {
        val http = mockHttpClient { request ->
            assertEquals("https://h5.mygolbs.com", request.header("Origin"))
            val cmd = request.body.substringAfter("CMD=").substringBefore('&')
            MockReply(when (cmd) {
                "101" -> """{"status":1,"data":[{"cityname":"福州市"}]}"""
                "114" -> """{"status":1,"buslines":[{"lineName":"1路","upperOrDown":"1","from":"甲站","to":"乙站"}]}"""
                "110" -> """{"status":1,"data":[]}"""
                "103" -> """{"status":1,"data":[{"stationName":"甲站"},{"stationName":"乙站"}]}"""
                "104" -> {
                    assertEquals("2", request.body.substringAfter("STATIONORDER=").substringBefore('&'))
                    """{"status":1,"list":[{"busNumber":"12345","index":0}],"routeOnStationRTimeInfoList":[{"busNumber":"12345","busToStationTime":3.5}]}"""
                }
                else -> error("unexpected CMD=$cmd")
            })
        }
        try {
            val provider = MygolbsTransitProvider(MygolbsApiClient(http))
            val city = provider.getSupportedCities().single { it.cityName == "福州市" }
            assertEquals("mg:福州市", city.cityId)
            val direction = provider.search(city, "1").lines.single().directions.first()
            val detail = provider.getLineDetail(city, LineDetailRequest(direction.lineId, targetOrder = 2))

            assertEquals(DataSourceType.MYGOLBS, detail.line.source)
            assertEquals(listOf("甲站", "乙站"), detail.stops.map { it.name })
            assertEquals(210, detail.buses.single().etaSeconds)
        } finally {
            http.close()
        }
    }

    @Test
    fun nearbyStationsFetchMinutesForVerifiedStopAndKeepStopCountWhenUnavailable() = runBlocking {
        val http = mockHttpClient { request ->
            val cmd = request.body.substringAfter("CMD=").substringBefore('&')
            MockReply(when (cmd) {
                "106" -> """{"status":1,"data":[{"name":"乙站"},{"name":"丙站"}]}"""
                "105" -> """{"status":1,"data":[{"lineName":"1路","upperOrDown":"1","stationID":"999","neartext":"1站"}]}"""
                "103" -> """{"status":1,"data":[{"stationName":"甲站"},{"stationName":"乙站"}]}"""
                "104" -> {
                    assertEquals("2", request.body.substringAfter("STATIONORDER=").substringBefore('&'))
                    """{"status":1,"list":[{"busNumber":"12345","index":0}],"routeOnStationRTimeInfoList":[{"busNumber":"12345","busToStationTime":3.5}]}"""
                }
                else -> error("unexpected CMD=$cmd")
            })
        }
        try {
            val (match, missing) = MygolbsApiClient(http).getNearbyStops("福州市", 26.1, 119.3, limit = 2)
            assertEquals(2, match.lines.single().targetOrder)
            assertEquals(210, match.lines.single().approachingBuses.single().etaSeconds)
            assertEquals("1站", missing.lines.single().statusText)
            assertEquals(emptyList(), missing.lines.single().approachingBuses)
        } finally {
            http.close()
        }
    }
}
