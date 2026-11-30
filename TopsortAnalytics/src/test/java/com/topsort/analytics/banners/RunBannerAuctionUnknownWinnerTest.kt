package com.topsort.analytics.banners

import android.util.Log
import com.topsort.analytics.model.auctions.AuctionError
import com.topsort.analytics.model.auctions.AuctionRequest
import com.topsort.analytics.model.auctions.AuctionResponse
import com.topsort.analytics.service.AuctionsHttpService
import com.topsort.analytics.service.TopsortAuctionsHttpService
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * A banner whose only winner has a type this SDK does not know must come out of runBannerAuction
 * as "no winner" (null, which BannerView routes to onNoWinners), not as a DeserializationError.
 */
class RunBannerAuctionUnknownWinnerTest {

    private val service = object : AuctionsHttpService {
        override suspend fun runAuctions(request: AuctionRequest): AuctionResponse =
            throw AuctionError.EmptyResponse

        override fun runAuctionsSync(request: AuctionRequest): AuctionResponse? =
            AuctionResponse.fromJson(
                """{"results": [{"resultType": "banners", "error": false, "winners": [
                    {"rank": 1, "type": "category", "id": "c1", "resolvedBidId": "bid1",
                     "asset": [{"url": "https://example.com/a.png"}]}
                ]}]}"""
            )
    }

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.w(any<String>(), any<String>()) } returns 0
        TopsortAuctionsHttpService.setMockService(service)
    }

    @After
    fun tearDown() {
        TopsortAuctionsHttpService.resetToDefaultService()
        unmockkAll()
    }

    @Test
    fun `a sole winner of unknown type yields no banner instead of an error`() = runBlocking<Unit> {
        assertThat(runBannerAuction(BannerConfig.LandingPage(slotId = "slot"))).isNull()
    }
}
