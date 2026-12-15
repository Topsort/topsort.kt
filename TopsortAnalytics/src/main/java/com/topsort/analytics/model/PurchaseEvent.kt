package com.topsort.analytics.model

import androidx.annotation.IntRange
import com.topsort.analytics.core.getIntOrNull
import com.topsort.analytics.core.getListFromJsonArray
import com.topsort.analytics.core.getStringOrNull
import com.topsort.analytics.model.auctions.Device
import org.json.JSONArray

import org.json.JSONObject

data class PurchaseEvent(
    val purchases: List<Purchase>
) {
    fun toJsonObject(): JSONObject {
        val array = JSONArray()
        purchases.indices.map {
            array.put(it, purchases[it].toJsonObject())
        }
        return JSONObject().put("purchases", array)
    }

    companion object{
        fun fromJson(json : String?) : PurchaseEvent? {
            if(json == null) return null
            val array = JSONObject(json).getJSONArray("purchases")
            val purchases = Purchase.fromJsonArray(array)

            return PurchaseEvent(purchases = purchases)
        }
    }
}

data class Purchase(

    /**
     * RFC3339 formatted timestamp including UTC offset.
     */
    val occurredAt: String,

    /**
     * The opaque user ID which allows correlating user activity.
     */
    val opaqueUserId: String,

    /**
     * The marketplace assigned ID for the order
     */
    val id: String,

    /**
     * Items purchased
     */
    val items: List<PurchasedItem>,

    /**
     * The device type where the purchase occurred.
     */
    val deviceType: Device? = null,

    /**
     * The channel where the purchase occurred.
     */
    val channel: Channel? = null,

    /**
     * Not sent. The events API has no page on a purchase, so the SDK does not serialize it.
     */
    @Deprecated("Purchases have no page in the events API, so this is not sent.")
    val page: Page? = null,
)  : JsonSerializable {
    override fun toJsonObject(): JSONObject {
        return JSONObject()
            .put("occurredAt", occurredAt)
            .put("opaqueUserId", opaqueUserId)
            .put("id", id)
            .put("items", JSONArray(items.map { it.toJsonObject() }))
            .apply {
                deviceType?.let { put("deviceType", it.value) }
                channel?.let { put("channel", it.value) }
            }
    }

    companion object {
        fun fromJsonObject(json: JSONObject): Purchase {
            val itemsArray = json.getJSONArray("items")
            return Purchase(
                occurredAt = json.getString("occurredAt"),
                opaqueUserId = json.getString("opaqueUserId"),
                id = json.getString("id"),
                items = (0 until itemsArray.length()).map {
                    PurchasedItem.fromJsonObject(itemsArray.getJSONObject(it))
                },
                deviceType = Device.fromValue(json.getStringOrNull("deviceType")),
                channel = Channel.fromValue(json.getStringOrNull("channel")),
            )
        }

        fun fromJsonArray(array: JSONArray): List<Purchase> =
            getListFromJsonArray(
                array
            ) {
                fromJsonObject(it)
            }
    }
}

data class PurchasedItem(

    /**
     * The marketplace ID of the product being purchased. An item whose productId is empty or only
     * whitespace is left out of the purchase.
     */
    val productId: String,

    /**
     * Units purchased, at least 1. An item below 1 is left out of the purchase.
     */
    @IntRange(from = 1) val quantity: Int,

    /**
     * Price of a single item in the marketplace currency's major unit, not in cents.
     * Example: an item priced at $25 is sent as 25, not 2500.
     * This field is an Int, so fractional prices such as 25.35 cannot be sent exactly.
     * Nullable in this SDK, but the API requires it. Items at exactly 0, such as gifts, and items
     * with a negative or missing price are left out of the purchase; a purchase with no item left
     * above 0 is not reported.
     */
    @IntRange(from = 0) val unitPrice: Int? = null,

    /**
     * Not sent. Topsort attributes a purchase from the shopper's earlier clicks and impressions,
     * so a purchase item carries no bid id and the SDK does not serialize this.
     */
    @Deprecated("Purchases are attributed from earlier clicks and impressions, so this is not sent.")
    val resolvedBidId: String? = null,

    /**
     * The vendor ID for halo attribution.
     * Used to attribute purchases to vendors when applicable.
     */
    val vendorId: String? = null,
) {

    fun toJsonObject(): JSONObject {
        return JSONObject()
            .put("productId", productId)
            .put("quantity", quantity)
            .apply {
                // Consistent null handling: omit keys when value is null
                unitPrice?.let { put("unitPrice", it) }
                vendorId?.let { put("vendorId", it) }
            }
    }

    companion object {
        fun fromJsonObject(json: JSONObject): PurchasedItem {
            return PurchasedItem(
                productId = json.getString("productId"),
                quantity = json.getInt("quantity"),
                unitPrice = json.getIntOrNull("unitPrice"),
                vendorId = json.getStringOrNull("vendorId"),
            )
        }
    }
}

/**
 * The items of a purchase sorted by what the SDK does with them: [sendable] items are sent, [gifts]
 * at unitPrice 0 are left out silently, and the [invalidCount] items that break a rule are left out
 * and reported, with one message per broken field in [errors].
 */
internal class CheckedPurchaseItems(
    val sendable: List<PurchasedItem>,
    val gifts: List<PurchasedItem>,
    val invalidCount: Int,
    val errors: List<String>,
)

/**
 * Sorts [items] by the rules the events API enforces with a 400. A single bad item fails the whole
 * purchase server-side, so the caller leaves bad items out and sends the rest. An item is checked
 * before its price is looked at, so a gift that breaks a rule counts as invalid, not as a gift.
 */
internal fun checkPurchaseItems(items: List<PurchasedItem>): CheckedPurchaseItems {
    val sendable = mutableListOf<PurchasedItem>()
    val gifts = mutableListOf<PurchasedItem>()
    val errors = mutableListOf<String>()
    var invalidCount = 0
    items.forEachIndexed { index, item ->
        val itemErrors = listOfNotNull(
            "productId must not be blank".takeIf { item.productId.isBlank() },
            "quantity must be at least 1, was ${item.quantity}".takeIf { item.quantity < 1 },
            when {
                item.unitPrice == null -> "unitPrice is required"
                item.unitPrice < 0 -> "unitPrice must not be negative, was ${item.unitPrice}"
                else -> null
            },
        )
        when {
            itemErrors.isNotEmpty() -> {
                invalidCount++
                itemErrors.mapTo(errors) { "items[$index] (${item.productId}): $it" }
            }
            item.unitPrice == 0 -> gifts += item
            else -> sendable += item
        }
    }
    return CheckedPurchaseItems(sendable, gifts, invalidCount, errors)
}

internal data class PurchaseEventResponse(
    val purchaseId: String,
    val id: String
)
