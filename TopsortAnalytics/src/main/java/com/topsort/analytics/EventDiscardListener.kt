package com.topsort.analytics

/**
 * Why cached events were thrown away without being delivered.
 *
 * New reasons may be added in minor releases; keep an `else` branch when matching on this.
 */
enum class DiscardReason {
    /** Evicted to keep the cache under its capacity bound. */
    CACHE_OVER_CAPACITY,

    /** The cached body will not parse back into an event, so nothing can ever send it. */
    UNPARSEABLE_BODY,

    /**
     * The API rejected it with a 4xx; retrying the same body would be rejected again. A 401 or
     * 403 is not a rejection of the event, so it never produces this reason: the event stays
     * cached until a valid token is set up.
     */
    PERMANENTLY_REJECTED,

    /** The record's event type cannot be determined, so nothing knows where to send it. */
    UNKNOWN_EVENT_TYPE,

    /**
     * Rejected when reported, before it was cached, because the API would reject it with a 400:
     * a purchase with no item left to send once [INVALID_ITEM] items and items at unitPrice 0 are
     * left out. The log names the field.
     */
    INVALID_EVENT,

    /**
     * Items left out of a purchase when it was reported: a productId that is empty or only
     * whitespace, a quantity below 1, or a missing or negative unitPrice. The API rejects the whole
     * purchase with a 400 for most of these. The rest of the purchase is still sent. The count is
     * the number of items left out, not of events, and the log names each item and field.
     */
    INVALID_ITEM,
}

/**
 * Notified when the SDK discards events, or items of an event, it will never deliver. Every
 * discard is data the marketplace will not see, so a host that wants to know about loss - a metric,
 * a crash-reporter breadcrumb - registers one via [Analytics.eventDiscardListener].
 *
 * Called on the SDK's worker thread, ahead of the work it was doing, so keep it quick. The
 * exceptions are [DiscardReason.INVALID_EVENT] and [DiscardReason.INVALID_ITEM], which are reported
 * on the thread that called the report method, before it returns. Held for the life of the process:
 * capture no Activity or Context, and set the listener to null to unregister. Exceptions thrown
 * from it are logged and swallowed.
 */
fun interface EventDiscardListener {
    /** [count] is a number of events, except for [DiscardReason.INVALID_ITEM], where it is items. */
    fun onEventsDiscarded(reason: DiscardReason, count: Int)
}
