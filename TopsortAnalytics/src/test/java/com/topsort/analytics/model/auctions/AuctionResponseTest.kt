package com.topsort.analytics.model.auctions

import android.util.Log
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test

class AuctionResponseTest {

    // android.util.Log is a stub that throws under JVM unit tests.
    @Before
    fun mockLog() {
        mockkStatic(Log::class)
        every { Log.w(any<String>(), any<String>()) } returns 0
    }

    @After
    fun unmockLog() = unmockkAll()

    private fun winner(rank: Int, type: String, bidId: String? = "bid$rank") =
        buildString {
            append("""{"rank": $rank, "type": "$type", "id": "id$rank"""")
            if (bidId != null) append(""", "resolvedBidId": "$bidId"""")
            append("}")
        }

    private fun result(vararg winners: String) =
        """{"resultType": "listings", "error": false, "winners": [${winners.joinToString(",")}]}"""

    private fun response(vararg results: String) = """{"results": [${results.joinToString(",")}]}"""

    // ==================== Error handling tests ====================

    @Test
    fun `fromJson throws EmptyResponse when json is null`() {
        assertThatThrownBy {
            AuctionResponse.fromJson(null)
        }.isInstanceOf(AuctionError.EmptyResponse::class.java)
    }

    @Test
    fun `fromJson throws DeserializationError when results field is missing`() {
        val json = """{"something": "else"}"""

        assertThatThrownBy {
            AuctionResponse.fromJson(json)
        }.isInstanceOf(AuctionError.DeserializationError::class.java)
    }

    @Test
    fun `fromJson throws DeserializationError when json is malformed`() {
        val json = "not valid json"

        assertThatThrownBy {
            AuctionResponse.fromJson(json)
        }.isInstanceOf(AuctionError.DeserializationError::class.java)
    }

    @Test
    fun `fromJson parses empty results array`() {
        val json = """{"results": []}"""

        val response = AuctionResponse.fromJson(json)

        assertThat(response.results).isEmpty()
    }

    @Test
    fun `AuctionResponseItem throws DeserializationError when winners field is missing`() {
        val json = JSONObject().apply {
            put("resultType", "listings")
            put("error", false)
        }

        assertThatThrownBy {
            AuctionResponse.AuctionResponseItem.fromJsonObject(json)
        }.isInstanceOf(AuctionError.DeserializationError::class.java)
    }

    @Test
    fun `AuctionResponseItem throws DeserializationError when resultType is missing`() {
        val json = JSONObject().apply {
            put("winners", org.json.JSONArray())
            put("error", false)
        }

        assertThatThrownBy {
            AuctionResponse.AuctionResponseItem.fromJsonObject(json)
        }.isInstanceOf(AuctionError.DeserializationError::class.java)
    }

    @Test
    fun `AuctionWinnerItem throws DeserializationError when required fields are missing`() {
        val json = JSONObject().apply {
            put("rank", 1)
            // missing type, id, resolvedBidId
        }

        assertThatThrownBy {
            AuctionResponse.AuctionWinnerItem.fromJsonObject(json)
        }.isInstanceOf(AuctionError.DeserializationError::class.java)
    }

    @Test
    fun `Asset throws DeserializationError when url is missing`() {
        val json = JSONObject().apply {
            put("content", "some content")
        }

        assertThatThrownBy {
            AuctionResponse.Asset.fromJsonObject(json)
        }.isInstanceOf(AuctionError.DeserializationError::class.java)
    }

    // ==================== Happy path tests ====================

    @Test
    fun `AuctionWinnerItem parses campaignId when present`() {
        val json = """
            {
                "rank": 1,
                "type": "product",
                "id": "product-123",
                "resolvedBidId": "bid-456",
                "campaignId": "campaign-789"
            }
        """.trimIndent()

        val winner = AuctionResponse.AuctionWinnerItem.fromJsonObject(
            org.json.JSONObject(json)
        )

        assertThat(winner.rank).isEqualTo(1)
        assertThat(winner.type).isEqualTo(EntityType.PRODUCT)
        assertThat(winner.id).isEqualTo("product-123")
        assertThat(winner.resolvedBidId).isEqualTo("bid-456")
        assertThat(winner.campaignId).isEqualTo("campaign-789")
    }

    @Test
    fun `AuctionWinnerItem campaignId is null when absent`() {
        val json = """
            {
                "rank": 1,
                "type": "product",
                "id": "product-123",
                "resolvedBidId": "bid-456"
            }
        """.trimIndent()

        val winner = AuctionResponse.AuctionWinnerItem.fromJsonObject(
            org.json.JSONObject(json)
        )

        assertThat(winner.campaignId).isNull()
    }

    @Test
    fun `AuctionWinnerItem campaignId is null when explicitly null in JSON`() {
        val json = org.json.JSONObject().apply {
            put("rank", 1)
            put("type", "product")
            put("id", "product-123")
            put("resolvedBidId", "bid-456")
            put("campaignId", org.json.JSONObject.NULL)
        }

        val winner = AuctionResponse.AuctionWinnerItem.fromJsonObject(json)

        assertThat(winner.campaignId).isNull()
    }

    @Test
    fun `Asset parses content when present`() {
        val json = """
            {
                "url": "https://example.com/banner.png",
                "content": "<div>Banner HTML content</div>"
            }
        """.trimIndent()

        val asset = AuctionResponse.Asset.fromJsonObject(
            org.json.JSONObject(json)
        )

        assertThat(asset.url).isEqualTo("https://example.com/banner.png")
        assertThat(asset.content).isEqualTo("<div>Banner HTML content</div>")
    }

    @Test
    fun `Asset content is null when absent`() {
        val json = """
            {
                "url": "https://example.com/banner.png"
            }
        """.trimIndent()

        val asset = AuctionResponse.Asset.fromJsonObject(
            org.json.JSONObject(json)
        )

        assertThat(asset.url).isEqualTo("https://example.com/banner.png")
        assertThat(asset.content).isNull()
    }

    @Test
    fun `Asset content is null when explicitly null in JSON`() {
        val json = org.json.JSONObject().apply {
            put("url", "https://example.com/banner.png")
            put("content", org.json.JSONObject.NULL)
        }

        val asset = AuctionResponse.Asset.fromJsonObject(json)

        assertThat(asset.url).isEqualTo("https://example.com/banner.png")
        assertThat(asset.content).isNull()
    }

    @Test
    fun `AuctionWinnerItem parses with assets including content`() {
        val json = """
            {
                "rank": 1,
                "type": "vendor",
                "id": "vendor-123",
                "resolvedBidId": "bid-456",
                "campaignId": "campaign-001",
                "asset": [
                    {
                        "url": "https://example.com/img1.png",
                        "content": "Content 1"
                    },
                    {
                        "url": "https://example.com/img2.png"
                    }
                ]
            }
        """.trimIndent()

        val winner = AuctionResponse.AuctionWinnerItem.fromJsonObject(
            org.json.JSONObject(json)
        )

        assertThat(winner.campaignId).isEqualTo("campaign-001")
        assertThat(winner.asset).hasSize(2)
        assertThat(winner.asset!![0].url).isEqualTo("https://example.com/img1.png")
        assertThat(winner.asset!![0].content).isEqualTo("Content 1")
        assertThat(winner.asset!![1].url).isEqualTo("https://example.com/img2.png")
        assertThat(winner.asset!![1].content).isNull()
    }

    @Test
    fun `full AuctionResponse parses with new fields`() {
        val json = """
            {
                "results": [
                    {
                        "resultType": "listings",
                        "error": false,
                        "winners": [
                            {
                                "rank": 1,
                                "type": "product",
                                "id": "p1",
                                "resolvedBidId": "bid1",
                                "campaignId": "camp1",
                                "asset": [
                                    {"url": "https://example.com/a.png", "content": "Hello"}
                                ]
                            },
                            {
                                "rank": 2,
                                "type": "product",
                                "id": "p2",
                                "resolvedBidId": "bid2"
                            }
                        ]
                    }
                ]
            }
        """.trimIndent()

        val response = AuctionResponse.fromJson(json)

        assertThat(response.results).hasSize(1)
        assertThat(response.results[0].winners).hasSize(2)

        val winner1 = response.results[0].winners[0]
        assertThat(winner1.campaignId).isEqualTo("camp1")
        assertThat(winner1.asset).hasSize(1)
        assertThat(winner1.asset!![0].content).isEqualTo("Hello")

        val winner2 = response.results[0].winners[1]
        assertThat(winner2.campaignId).isNull()
        assertThat(winner2.asset).isNull()
    }

    // ==================== Unknown winner type ====================

    @Test
    fun `unknown winner type is dropped and the known winner is kept`() {
        val parsed = AuctionResponse.fromJson(
            response(result(winner(1, "category"), winner(2, "product")))
        )

        val winners = parsed.results.single().winners
        assertThat(winners).hasSize(1)
        assertThat(winners[0].type).isEqualTo(EntityType.PRODUCT)
        assertThat(winners[0].rank).isEqualTo(2)
        assertThat(winners[0].resolvedBidId).isEqualTo("bid2")
        verify { Log.w(any<String>(), match<String> { "category" in it && "bid1" in it }) }
    }

    @Test
    fun `result whose only winner has an unknown type has no winners`() {
        val parsed = AuctionResponse.fromJson(response(result(winner(1, "category"))))

        assertThat(parsed.results.single().winners).isEmpty()
    }

    @Test
    fun `other results are unaffected by an unknown winner type`() {
        val parsed = AuctionResponse.fromJson(
            response(
                result(winner(1, "category")),
                result(winner(1, "product"), winner(2, "brand")),
            )
        )

        assertThat(parsed.results[0].winners).isEmpty()
        assertThat(parsed.results[1].winners.map { it.type })
            .containsExactly(EntityType.PRODUCT, EntityType.BRAND)
        assertThat(parsed.results[1].winners.map { it.rank }).containsExactly(1, 2)
    }

    @Test
    fun `winner missing resolvedBidId still throws DeserializationError`() {
        assertThatThrownBy {
            AuctionResponse.fromJson(response(result(winner(1, "product", bidId = null))))
        }.isInstanceOf(AuctionError.DeserializationError::class.java)
    }

    @Test
    fun `fromValueOrNull returns null for unknown and the entity for known`() {
        assertThat(EntityType.fromValueOrNull("category")).isNull()
        assertThat(EntityType.fromValueOrNull("url")).isEqualTo(EntityType.URL)
        assertThatThrownBy { EntityType.fromValue("category") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
