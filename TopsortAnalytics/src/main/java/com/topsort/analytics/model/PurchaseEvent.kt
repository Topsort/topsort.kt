package com.topsort.analytics.model

import androidx.annotation.IntRange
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
     * The marketplace ID of the product being purchased
     */
    val productId: String,

    /**
     * Units purchased, at least 1. A purchase with any item below 1 is not reported.
     */
    @IntRange(from = 1) val quantity: Int,

    /**
     * Whole price of a single item in the marketplace currency's major unit, not in cents.
     * Example: an item priced at $25 is sent as 25, not 2500. It cannot carry a fraction, so use
     * [unitPriceDecimal] instead; when both are set, [unitPriceDecimal] is sent.
     */
    @Deprecated(
        "An Int cannot carry a fractional price such as 12.95. Use unitPriceDecimal.",
        ReplaceWith("unitPriceDecimal"),
    )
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

    /**
     * Price of a single item in the marketplace currency's major unit, not in cents.
     * Example: an item priced at $12.95 is sent as 12.95, not 1295.
     * Nullable in this SDK, but the API requires a price: set this or the deprecated [unitPrice].
     * Items at exactly 0, such as gifts, are left out of the purchase; a purchase whose items are
     * all at 0, or with any negative, missing or non-finite price, is not reported.
     */
    val unitPriceDecimal: Double? = null,
) {

    /**
     * Kept so code compiled against 4.1 and earlier still links, and so Java source written
     * against it still compiles: a HIDDEN constructor is invisible to Java source too.
     */
    @Deprecated(
        "Use the constructor that takes unitPriceDecimal.",
        ReplaceWith("PurchasedItem(productId, quantity, null, resolvedBidId, vendorId, unitPrice?.toDouble())"),
    )
    constructor(
        productId: String,
        quantity: Int,
        unitPrice: Int? = null,
        resolvedBidId: String? = null,
        vendorId: String? = null,
    ) : this(productId, quantity, unitPrice, resolvedBidId, vendorId, null)

    /** Kept so code compiled against 4.1 and earlier still links. */
    @Deprecated("Binary compatibility only.", level = DeprecationLevel.HIDDEN)
    fun copy(
        productId: String = this.productId,
        quantity: Int = this.quantity,
        unitPrice: Int? = this.unitPrice,
        resolvedBidId: String? = this.resolvedBidId,
        vendorId: String? = this.vendorId,
    ): PurchasedItem = copy(productId, quantity, unitPrice, resolvedBidId, vendorId, unitPriceDecimal)

    /** The price the caller set, as given: [unitPriceDecimal] when present, else [unitPrice]. */
    internal val price: Number?
        get() = unitPriceDecimal ?: unitPrice

    /** An item at exactly 0, such as a gift, which is left out of the purchase. */
    internal val isFree: Boolean
        get() = price?.toDouble() == 0.0

    fun toJsonObject(): JSONObject {
        return JSONObject()
            .put("productId", productId)
            .put("quantity", quantity)
            .apply {
                // Consistent null handling: omit keys when value is null
                price?.let { put("unitPrice", it) }
                vendorId?.let { put("vendorId", it) }
            }
    }

    companion object {
        fun fromJsonObject(json: JSONObject): PurchasedItem {
            // Older versions cached an Int; this one caches whichever field the caller set. A
            // whole number comes back as unitPrice, so a record cached before 4.2 is unchanged.
            val price = json.opt("unitPrice") as? Number
            val wholePrice = price?.takeIf { it is Int || it is Long }?.toLong()
                ?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
            return PurchasedItem(
                productId = json.getString("productId"),
                quantity = json.getInt("quantity"),
                unitPrice = wholePrice,
                vendorId = json.getStringOrNull("vendorId"),
                unitPriceDecimal = if (wholePrice == null) price?.toDouble() else null,
            )
        }
    }
}

/**
 * Every rule in [items] the events API enforces with a 400, one message per broken field, or an
 * empty list when the purchase can be sent. A single bad item fails the whole purchase server-side,
 * so the caller drops the purchase rather than sending it. Items at unitPrice 0 (gifts) are not
 * checked here: the caller leaves them out of the purchase, which is only rejected when nothing
 * with a price is left.
 */
internal fun purchaseItemErrors(items: List<PurchasedItem>): List<String> {
    if (items.isEmpty()) return listOf("items must not be empty")
    if (items.all { it.isFree }) return listOf("total price is zero: every item has unitPrice 0")
    return items.withIndex().filter { !it.value.isFree }.flatMap { (index, item) ->
        val prefix = "items[$index] (${item.productId})"
        val price = item.price
        listOfNotNull(
            "$prefix: productId must not be empty".takeIf { item.productId.isEmpty() },
            "$prefix: quantity must be at least 1, was ${item.quantity}".takeIf { item.quantity < 1 },
            when {
                price == null -> "$prefix: unitPrice is required"
                // NaN and infinity are not JSON numbers: org.json throws on them.
                !price.toDouble().isFinite() -> "$prefix: unitPrice must be a finite number, was $price"
                price.toDouble() <= 0 -> "$prefix: unitPrice must be greater than 0, was $price"
                else -> null
            },
        )
    }
}

internal data class PurchaseEventResponse(
    val purchaseId: String,
    val id: String
)
