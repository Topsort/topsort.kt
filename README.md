# Topsort Android SDK

[![Maven Central](https://img.shields.io/maven-central/v/com.topsort/topsort-kt)](https://central.sonatype.com/artifact/com.topsort/topsort-kt)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://github.com/Topsort/topsort.kt/blob/main/LICENSE)
[![API](https://img.shields.io/badge/API-24%2B-brightgreen.svg)](https://android-arsenal.com/api?level=24)
[![CI](https://github.com/Topsort/topsort.kt/actions/workflows/tests.yaml/badge.svg)](https://github.com/Topsort/topsort.kt/actions/workflows/tests.yaml)
[![Coverage](https://img.shields.io/endpoint?url=https%3A%2F%2Ftopsort.github.io%2Ftopsort.kt%2Fcoverage.json)](https://topsort.github.io/topsort.kt/)

The official Android SDK for the [Topsort](https://www.topsort.com) retail media platform. Track impressions, clicks, purchases, and page views with full support for promoted and organic content attribution.

## Table of Contents

- [Features](#features)
- [Requirements](#requirements)
- [Installation](#installation)
- [Quick Start](#quick-start)
- [Event Tracking](#event-tracking)
  - [Impressions](#impressions)
  - [Clicks](#clicks)
  - [Purchases](#purchases)
  - [Page Views](#page-views)
- [Running Auctions](#running-auctions)
  - [Sponsored Listings](#sponsored-listings)
  - [Banner Auctions](#banner-auctions)
  - [Displaying a Banner You Resolved Yourself](#displaying-a-banner-you-resolved-yourself)
  - [Jetpack Compose](#jetpack-compose)
- [Advanced Features](#advanced-features)
  - [Event Context](#event-context)
  - [A/B Testing](#ab-testing)
  - [Quality Scores](#quality-scores)
- [Java](#java)
- [How Events Are Delivered](#how-events-are-delivered)
- [Error Handling](#error-handling)
- [Testing](#testing)
- [License](#license)

## Features

- **Event Tracking** - Impressions, clicks, purchases, and page views
- **Promoted & Organic** - Full attribution support for both content types
- **Banner Auctions** - Run auctions with comprehensive error handling and callbacks
- **A/B Testing** - Built-in experiment bucket support (`placementId`)
- **Quality Scores** - Pass product quality signals for auction optimization
- **Event Context** - Rich context with device type, channel, and page information
- **Offline Support** - Events are queued and sent when connectivity is restored
- **Java & Kotlin** - Full interoperability with both languages

## Requirements

- `minSdk` 24+ (Android 7.0 Nougat)
- `compileSdk` 36+ — required transitively by `androidx.core` since 3.0.0
- Java 11+
- `INTERNET` permission

## Installation

Add the dependency to your `build.gradle`:

```gradle
dependencies {
    implementation 'com.topsort:topsort-kt:4.1.3' // x-release-please-version
}
```

Ensure Java 11 compatibility:

```gradle
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

android {
    compileOptions {
        sourceCompatibility JavaVersion.VERSION_11
        targetCompatibility JavaVersion.VERSION_11
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_11
    }
}
```

## Quick Start

Initialize the SDK in your Application class:

```kotlin
import com.topsort.analytics.Analytics
import com.topsort.analytics.UserIdentity

class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        val userId = "user-unique-id" // your own id for this user, if you have one

        Analytics.setup(
            application = this,
            // Your own id for this user. Audience matching resolves it against your records,
            // so pass it whenever you have one - logged in or not. `of` turns a null or blank
            // id into UserIdentity.Unidentified, so the fallback is named rather than silent.
            identity = UserIdentity.of(userId),
            token = "your-api-token"
        )
        // Never have an id? Say so directly with UserIdentity.Unidentified. The SDK mints one
        // and keeps it across launches. A minted id is a persistent device-scoped pseudonymous
        // identifier, not anonymisation, and events under it will not audience-match:
        //
        //     Analytics.setup(this, UserIdentity.Unidentified, "your-api-token")
    }
}
```

`Analytics.opaqueUserId` returns the id events are actually reported under.

When a user logs in, call `Analytics.setup` again with `UserIdentity.of(realId)` so events are reported under your own id. It is safe to call `setup` repeatedly, for example to refresh the token.

Report a promoted click:

```kotlin
Analytics.reportClickPromoted(
    resolvedBidId = "bid-from-auction",
    placement = Placement(path = "/search")
)
```

## Event Tracking

### Renders

Track when a sponsored ad is inserted into the page, separately from an impression, which
records when the ad actually becomes visible. Renders are sponsored ads only, so there is no
organic variant.

```kotlin
Analytics.reportRender(
    resolvedBidId = "resolved-bid-id",
    placement = Placement(path = "/search/results"),
    deviceType = Device.MOBILE,
    channel = Channel.ONSITE
)
```

To report several renders at once, build them with `Render.Factory` and pass them to
`Analytics.reportRenders(list)`. A list longer than 50 is split into events of at most 50, the
most the API accepts of one type in a request.

### Impressions

Track when products are displayed to users.

**Promoted impression** (from auction winner):

```kotlin
Analytics.reportImpressionPromoted(
    resolvedBidId = "resolved-bid-id",
    placement = Placement(
        path = "/search/results",
        position = 1,
        page = 1,
        pageSize = 20
    ),
    // Optional context
    deviceType = Device.MOBILE,
    channel = Channel.ONSITE,
    page = Page.Factory.buildWithId(PageType.SEARCH, "electronics")
)
```

A promoted impression is reported once per `resolvedBidId` per process; repeats are dropped
with a warning. That rule applies to your own `reportImpressionPromoted` calls as much as
to `BannerView`, so report when the ad is actually on screen - not on every layout, redraw or
recomposition. `BannerView` handles that itself: it reports only once the banner is shown, in a
visible window and not clipped away. The record of reported bids is cleared when `setup`
switches to a different user. To report several impressions at once (a list screen, say),
build them with `Impression.Factory` and pass them to `Analytics.reportImpressions(list)`. A
list longer than 50 is split into events of at most 50, the most the API accepts of one type in a
request.

**Organic impression** (non-promoted content):

```kotlin
Analytics.reportImpressionOrganic(
    entity = Entity(id = "product-123", type = EntityType.PRODUCT),
    placement = Placement(path = "/category/electronics")
)
```

### Clicks

Track when users click on products.

**Promoted click**:

```kotlin
Analytics.reportClickPromoted(
    resolvedBidId = "resolved-bid-id",
    placement = Placement(path = "/search"),
    clickType = ClickType.PRODUCT,  // or LIKE, ADD_TO_CART
    deviceType = Device.MOBILE,
    channel = Channel.ONSITE
)
```

**Organic click**:

```kotlin
Analytics.reportClickOrganic(
    entity = Entity(id = "product-123", type = EntityType.PRODUCT),
    placement = Placement(path = "/home")
)
```

### Purchases

Track completed purchases with full item details:

```kotlin
Analytics.reportPurchase(
    id = "order-12345",
    items = listOf(
        PurchasedItem(
            productId = "product-123",
            quantity = 2,
            unitPrice = 20,  // price of one item in your marketplace currency
            vendorId = "vendor-456"  // Optional, for halo attribution
        )
    ),
    deviceType = Device.DESKTOP,
    channel = Channel.ONSITE
)
```

Every item needs a non-empty `productId`, a `quantity` of at least 1 and a `unitPrice`. Items at exactly 0, such as gifts, are left out and the rest of the purchase is sent. A purchase whose items are all at 0, or with any negative or missing price, is not reported, and neither is one that breaks another rule. The API would reject the whole purchase, so the SDK checks first: an invalid purchase is not sent, the reason is logged, and an `EventDiscardListener` hears about it as `DiscardReason.INVALID_EVENT`. That call runs on the thread that called `reportPurchase`, which may be the main thread, so keep the listener quick.

Always set `unitPrice`. It is the price of a single item in major units of your marketplace currency, not cents: an item priced at $25 is sent as `25`, not `2500`. In 4.1.0 it is an `Int`, so only whole amounts can be sent. Topsort attributes the purchase from the shopper's earlier clicks and impressions, so a purchase carries no bid id.

### Page Views

Track page/screen views for analytics:

```kotlin
Analytics.reportPageView(
    page = Page.Factory.buildWithId(
        type = PageType.PDP,
        pageId = "product-123"
    ),
    deviceType = Device.MOBILE,
    channel = Channel.ONSITE
)
```

**Page types** (from `PageType` enum): `HOME`, `PDP`, `SEARCH`, `CATEGORY`, `CART`, `OTHER`

The API requires a `pageId` whenever you send a `page`, so build pages with `Page.Factory.buildWithId` (or pass `pageId` to `buildWithValues`).

## Running Auctions

### Sponsored Listings

Use `AuctionConfig` to run sponsored listing auctions:

```kotlin
// Create auction configuration
val config = AuctionConfig.ProductIds(
    numSlots = 3,
    ids = listOf("product-1", "product-2", "product-3"),
    opaqueUserId = "user-123",        // For targeting
    placementId = 5,                   // A/B test bucket (1-8)
    qualityScores = listOf(0.9, 0.8, 0.7)  // Optional quality signals
)

// Build and run the auction
val auction = Auction.fromConfig(config)
val request = AuctionRequest(listOf(auction))

lifecycleScope.launch(Dispatchers.IO) {
    try {
        val response = TopsortAuctionsHttpService.runAuctionsSync(request)
            ?: return@launch  // No response

        response.results.forEach { result ->
            result.winners.forEach { winner ->
                println("Winner: ${winner.id}")
                println("Bid ID: ${winner.resolvedBidId}")
                println("Campaign: ${winner.campaignId}")  // Campaign attribution
            }
        }
    } catch (e: AuctionError) {
        handleError(e)
    }
}
```

**Other auction types**:

```kotlin
// Single category
AuctionConfig.CategorySingle(numSlots = 2, category = "electronics")

// Multiple categories
AuctionConfig.CategoryMultiple(numSlots = 2, categories = listOf("phones", "tablets"))

// Category disjunctions: products in (phones OR tablets) AND android
AuctionConfig.CategoryDisjunctions(
    numSlots = 2,
    disjunctions = listOf(listOf("phones", "tablets"), listOf("android"))
)

// Keyword search
AuctionConfig.Keyword(numSlots = 3, keyword = "wireless headphones")
```

### Banner Auctions

Use `BannerView` for banner ads with callbacks:

```kotlin
val bannerView = findViewById<BannerView>(R.id.banner_view)

// Configure callbacks
bannerView.onError { throwable ->
    Log.e("Banner", "Error loading banner", throwable)
}

bannerView.onAuctionError { error ->
    when (error) {
        is AuctionError.HttpError -> // Network error
        is AuctionError.DeserializationError -> // Parse error
        is AuctionError.EmptyResponse -> // No response
        else -> // Other errors
    }
}

bannerView.onNoWinners {
    // No ads available
    bannerView.visibility = View.GONE
}

bannerView.onImageLoad {
    // Banner loaded successfully
    bannerView.visibility = View.VISIBLE
}

// Run auction
val config = BannerConfig.LandingPage(
    slotId = "homepage-banner",
    ids = listOf("featured-product-1", "featured-product-2")
)

lifecycleScope.launch {
    bannerView.setup(
        config = config,
        path = "/home/hero-banner",
        location = null
    ) { id, type ->
        // Handle click. `type` is com.topsort.analytics.model.auctions.EntityType, which also
        // has BRAND and URL - not the model.EntityType used for organic events.
        when (type) {
            EntityType.PRODUCT -> openProductPage(id)
            EntityType.VENDOR -> openVendorPage(id)
            else -> openUrl(id)
        }
    }
}
```

`BannerView` reports the render once the creative has loaded, and the impression once at least
half of the banner has been on screen for one continuous second, the IAB viewability standard. A
creative that fails to load reports neither. Clipping by a scrolling parent or the window edge
counts against the visible area; a sibling view or another window drawn on top does not. The area
is measured as drawn, so a banner a carousel scales down is judged by its scaled size, and hiding
the banner or sending the app to the background restarts the second. Each `setup()` reports its
render and impression, and invokes `onImageLoad`, at most once, even when the view is detached and
attached again and its creative reloads.

`suspend fun runBannerAuction(config)` runs the same single-slot auction without a view. It returns
null when there is no winner or the winner has no creative URL, and throws `AuctionError` on
failure.

### Displaying a Banner You Resolved Yourself

If you run the auction with your own HTTP stack, map the winner onto `BannerResponse` and let the
view do the rest - load the creative, report the render and the impression as described above,
report the click:

```kotlin
val winner = BannerResponse(
    id = "product-123",
    url = "https://cdn.example.com/creative.png",
    type = EntityType.PRODUCT,
    resolvedBidId = "resolved-bid-id",
)
bannerView.setup(winner, path = "/home/hero-banner", location = null) { id, type -> openProductPage(id) }
```

No auction runs, so `onAuctionError` and `onNoWinners` are never invoked from this overload;
`onImageLoad` and `onError` still report the creative load.

### Jetpack Compose

`BannerView` is a `View`, so wrap it in `AndroidView`. Run the auction once per config, and call
`setup` once per winner - not on every recomposition, which is what `update` gives you:

```kotlin
@Composable
fun SponsoredBanner(config: BannerConfig, onClick: (String, EntityType) -> Unit) {
    val winner by produceState<BannerResponse?>(initialValue = null, config) {
        value = try { runBannerAuction(config) } catch (e: AuctionError) { null }
    }
    val latestOnClick by rememberUpdatedState(onClick)
    val current = winner ?: return
    AndroidView(
        modifier = Modifier.fillMaxWidth().height(120.dp),
        factory = { context -> BannerView(context) },
        update = { view ->
            if (view.tag != current.resolvedBidId) {
                view.tag = current.resolvedBidId
                view.setup(current, path = "/home/hero", location = null) { id, type -> latestOnClick(id, type) }
            }
        },
    )
}
```

Catch `AuctionError` rather than everything: cancellation must propagate when the composable
leaves. The tag check keeps a recomposition from reloading the creative; the impression itself is
safe either way, since the view reports it once per resolved bid.

## Advanced Features

### Event Context

Add rich context to all events:

```kotlin
// Device type
deviceType = Device.MOBILE    // or DESKTOP

// Channel
channel = Channel.ONSITE      // or OFFSITE, INSTORE

// Click type (for clicks only)
clickType = ClickType.PRODUCT // or LIKE, ADD_TO_CART

// Page context
page = Page.Factory.buildWithId(PageType.SEARCH, "query-id")
// or with multiple values (the API accepts a list of values for the cart page type only)
page = Page.Factory.buildWithValues(PageType.CART, listOf("coffee", "cookies"), pageId = "/cart")
```

### A/B Testing

Use `placementId` (1-8) to bucket users into experiments:

```kotlin
val config = AuctionConfig.ProductIds(
    numSlots = 3,
    ids = productIds,
    placementId = userBucket  // 1-8 based on user assignment
)
```

### Quality Scores

Pass quality signals to optimize auction results:

```kotlin
val config = AuctionConfig.ProductIds(
    numSlots = 3,
    ids = listOf("p1", "p2", "p3"),
    qualityScores = listOf(0.95, 0.82, 0.71)  // One per id, otherwise the scores are ignored
)
```

## Java

`Analytics` is a Kotlin `object`, reached from Java through `Analytics.INSTANCE`. Its report
methods have no Java overloads, so every parameter is passed explicitly - `null` for the optional
ones:

```java
Analytics.INSTANCE.reportClickPromoted(
        resolvedBidId,
        Placement.Companion.build("/search"),
        null,   // opaqueUserId - falls back to the one given to setup
        null,   // id           - generated when null
        null,   // occurredAt   - now when null
        null,   // deviceType
        null,   // channel
        null,   // page
        null    // clickType
);
```

The sample app's `JavaSampleActivity.java` reports impressions, clicks and purchases from Java.

## How Events Are Delivered

A `report*` call hands the event to a persistent cache and returns; the network send happens
later, off the main thread, and is retried on failure - across being offline, and on the next
launch if it keeps failing. Cached events are sent together, oldest first, up to 50 of each type
per request. Events are never dropped for being old. The only drops are the ones
[Error Handling](#error-handling) describes, and each is reported to
`Analytics.eventDiscardListener`.

## Error Handling

Events the SDK gives up on are logged and dropped: rejected by the API with a 4xx (429 and 408
are retried instead; 401 and 403 keep the events cached, and while the key stays rejected each
delivery attempt resends only the oldest one, so fix the key and call `setup()` again. Once a send
succeeds the rest of the backlog follows, oldest first), evicted as the oldest once the cache passes 5,000 records, or stored in a
form it can no longer read. When a 400 names the events it rejected, only those are dropped, each
is logged with the field and rule at fault, and the rest of the request is sent again. A 4xx that
names no event, or a 400 whose positions do not match the request, is sent again one record at a time,
and only a record that still fails on its own is dropped. To count that loss yourself, register a listener; it runs on
the SDK's worker thread, so keep it quick and capture no `Context`:

```kotlin
Analytics.eventDiscardListener = EventDiscardListener { reason, count ->
    metrics.increment("topsort.events.discarded", count, "reason" to reason.name)
}
```

The SDK uses `AuctionError` sealed class for auction errors:

```kotlin
try {
    val response = TopsortAuctionsHttpService.runAuctionsSync(request)
        ?: throw AuctionError.EmptyResponse

    // Use response...
} catch (e: AuctionError) {
    when (e) {
        is AuctionError.HttpError ->
            Log.e("Auction", "Network error", e.error)
        is AuctionError.DeserializationError ->
            Log.e("Auction", "Invalid response: ${String(e.data)}")
        is AuctionError.EmptyResponse ->
            Log.e("Auction", "Empty response from server")
        is AuctionError.SerializationError ->
            Log.e("Auction", "Failed to build request")
        is AuctionError.InvalidNumberAuctions ->
            Log.e("Auction", "Invalid auction count: ${e.count}")
    }
}
```

## Testing

Mock the auction service in tests:

```kotlin
@Before
fun setup() {
    TopsortAuctionsHttpService.setMockService(mockService)
}

@After
fun teardown() {
    TopsortAuctionsHttpService.resetToDefaultService()
}
```

## License

This library is licensed under the [MIT License](https://github.com/Topsort/topsort.kt/blob/main/LICENSE).

---

For more information, visit [topsort.com](https://www.topsort.com) or check the [API documentation](https://docs.topsort.com).
