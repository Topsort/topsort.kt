package com.topsort.analytics.model.auctions

enum class EntityType {
    PRODUCT,
    VENDOR,
    BRAND,
    URL;

    companion object {
        fun fromValue(value: String): EntityType = when (value) {
            "product" -> PRODUCT
            "vendor" -> VENDOR
            "brand" -> BRAND
            "url" -> URL
            else -> throw IllegalArgumentException("not valid entity type: $value")
        }

        /** Same mapping as [fromValue], but null for a type this SDK version does not know. */
        internal fun fromValueOrNull(value: String): EntityType? = when (value) {
            "product" -> PRODUCT
            "vendor" -> VENDOR
            "brand" -> BRAND
            "url" -> URL
            else -> null
        }
    }
}
