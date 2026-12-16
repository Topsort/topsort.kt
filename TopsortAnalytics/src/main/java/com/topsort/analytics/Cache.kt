package com.topsort.analytics

import android.content.Context
import android.content.SharedPreferences
import android.text.TextUtils
import androidx.annotation.VisibleForTesting
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import com.topsort.analytics.core.randomId
import com.topsort.analytics.model.ClickEvent
import com.topsort.analytics.core.getStringOrNull
import com.topsort.analytics.model.EventType
import com.topsort.analytics.model.ImpressionEvent
import com.topsort.analytics.model.PageViewEvent
import com.topsort.analytics.model.PurchaseEvent
import com.topsort.analytics.model.RenderEvent
import org.json.JSONObject
import java.util.Locale

/**
 * Upper bound on undelivered records held on disk.
 *
 * Sized from measurement rather than taste: enumerating the cache decrypts every record, at roughly
 * 0.33ms per record on a mid-range device, so 5000 keeps a sweep's read under ~1.7s in the worst
 * case while sitting far above any healthy install. See INTE-2694 for removing the decryption cost
 * itself, after which this could go up.
 */
private const val MAX_CACHED_RECORDS = 5_000

/**
 * How long a batch that has used up its delivery attempts stays out of the read, so a body the
 * API keeps answering 5xx for does not sit at the front of every run. The records stay cached
 * and are tried again once this passes.
 */
internal const val RECORD_DEFER_COOLDOWN_MS = 15 * 60 * 1000L

private const val TAG = "TopsortCache"

/** [pendingRecords] could not list the cache. An empty list would look like a drained cache. */
internal class CacheUnreadableException : RuntimeException()

/** An event sitting in the cache that has not been delivered. */
internal data class PendingRecord(
    val recordId: Long,
    val eventType: EventType,
)

internal object Cache {

    @Volatile
    private lateinit var applicationContext: Context

    // Volatile because initialize() reassigns these from WorkManager threads while other threads
    // read them. The delivery and sweep workers run in parallel, so there is no single-worker
    // invariant making that safe.
    @Volatile
    private lateinit var preferences: SharedPreferences

    private var recentRecordId: Long = 0

    /**
     * Bumped on every [storeEvent]. The delivery worker reads it around each pass and, if it
     * changed, reads the cache again before reporting success, so an event stored while a pass
     * was in flight is not left until the next report.
     */
    @Volatile
    private var deliveryGeneration: Long = 0

    /**
     * Ids stored since the id list was last written. [storeEvent] appends here, on the caller's
     * thread, and the worker merges the buffer into [KEY_CACHED_RECORD_IDS]. Held only under
     * [pendingLock].
     */
    private val pendingIds = linkedSetOf<Long>()

    /** False until [pendingIds] has been loaded from [KEY_PENDING_RECORD_IDS] in this process. */
    private var pendingHydrated = false

    /** Bumped every time the pending key is written. A drop of an unreadable value uses it to notice a newer write. */
    private var pendingWrites = 0L

    /**
     * Set when the pending value will not decrypt. The ids it held are then recovered from the
     * record bodies, because an existing id list would otherwise hide them. The list stays.
     * [KEY_RECOVER_RECORD_IDS] is written in the same editor that replaces the value, so a
     * process death before that recovery still retries it, and a failed enumeration can still
     * deliver the ids the list already had.
     */
    @Volatile
    private var pendingUnreadable = false

    /**
     * Guards [pendingIds] only. Not held across a commit: [storeEvent] takes it on the caller's
     * thread. The pending key is applied under the lock, so the file rewrite happens after the
     * lock is released.
     */
    private val pendingLock = Any()

    /**
     * Serialises the record-id list and the deferred set. Not the Cache monitor, and not taken
     * by [storeEvent]: this lock is held across the synchronous commits that delete or rewrite
     * the list. See [enumerationLock].
     */
    private val indexLock = Any()

    /** When set, the next id discovery fails the way a corrupt encrypted entry fails `getAll`. */
    @VisibleForTesting
    internal var failEnumerationForTest: Boolean = false

    /** When set, id discovery keeps failing until a test clears it. */
    @VisibleForTesting
    internal var blockEnumerationForTest: Boolean = false

    /** Metadata keys whose next read fails the way a value that will not decrypt fails `getString`. */
    @VisibleForTesting
    internal val unreadableMetadataKeysForTest = mutableSetOf<String>()

    /** Record ids whose read throws, so a test can simulate one value that will not decrypt. */
    @VisibleForTesting
    internal val unreadableRecordsForTest = mutableSetOf<Long>()

    /**
     * Bearer token in effect. Persisted by [setup] rather than on assignment, so it is written in
     * the same editor as the opaque user id.
     */
    @Volatile
    var token: String = ""
        private set

    /**
     * The token the events API last answered 401 or 403. While [token] still equals it the sweep
     * resends one record as a probe instead of the backlog: the same credentials most likely get
     * the same answer. Persisted so the sweep run by a later launch can tell "same revoked key"
     * from "key was replaced". Cleared by [acceptToken] once a send with it succeeds.
     */
    @Volatile
    private var rejectedToken: String? = null

    /**
     * Orders writes to [rejectedToken] so memory and disk agree when two workers race. Not the
     * Cache monitor: those writes commit to disk from worker threads, and storeEvent takes the
     * monitor on the host's UI thread.
     */
    private val rejectedTokenLock = Any()

    /**
     * Serialises [pendingRecords]. The sweep and the delivery worker can enumerate at once, and
     * both would evict the same excess records and report them twice. Not the Cache monitor, for
     * the reason [rejectedTokenLock] is not: enumeration decrypts every record, and storeEvent
     * takes the monitor on the host's UI thread.
     */
    private val enumerationLock = Any()

    @Volatile
    private var opaqueUserId: String = ""

    /** See [Analytics.eventDiscardListener]. Read on worker threads. */
    @Volatile
    var discardListener: EventDiscardListener? = null

    /**
     * Synchronized for the same reason [setup] and [storeEvent] are, and it matters more than it
     * looks: this is the one mutator reached from WorkManager threads, via EventEmitterWorker's
     * init block. Under the old shared work chain at most one worker existed at a time, so an
     * unguarded initialize() could not interleave with anything. The delivery and sweep workers run
     * side by side, and without the monitor a worker re-reading identity from disk can land in the
     * middle of a setup() that has already decided a different one, leaving the in-memory id blank
     * while disk holds the real one.
     *
     * Reentrant, so setup() calling this while holding the monitor is fine.
     */
    @Synchronized
    fun initialize(context: Context) {
        // Once per process. Without this guard every worker construction re-runs
        // MasterKeys.getOrCreate + EncryptedSharedPreferences.create + the migration check while
        // holding the monitor that storeEvent also needs - and storeEvent is reached from
        // report*() on the host's UI thread. Several workers can be constructed at once (legacy
        // per-record units still queued after an upgrade, the delivery unit, the sweep), so a burst serialised that keystore cost in front of the UI thread.
        // Under the old shared chain only one worker existed at a time and initialize took no lock,
        // so the cost was never on anyone's critical path.
        if (::preferences.isInitialized) return

        applicationContext = context.applicationContext
        preferences = createEncryptedPreferences(applicationContext)

        migrateFromPlaintextPreferences(applicationContext)

        token = preferences.getString(KEY_TOKEN, "")!!
        rejectedToken = preferences.getString(KEY_REJECTED_TOKEN, null)
        opaqueUserId = preferences.getString(KEY_SESSION_ID, "")!!
    }

    @Suppress("TooGenericExceptionCaught")
    private fun createEncryptedPreferences(context: Context): SharedPreferences {
        return try {
            val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
            EncryptedSharedPreferences.create(
                ENCRYPTED_PREFERENCES_NAME,
                masterKeyAlias,
                context,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create encrypted preferences, falling back to plaintext", e)
            context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun migrateFromPlaintextPreferences(context: Context) {
        val plaintext = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

        // Skip migration if encryption failed and we fell back to the same plaintext prefs.
        // Clearing would wipe all data since both references point to the same instance.
        if (plaintext === preferences) return

        val plaintextToken = plaintext.getString(KEY_TOKEN, "")
        if (plaintextToken.isNullOrEmpty()) return

        try {
            val editor = preferences.edit()
            for ((key, value) in plaintext.all) {
                when (value) {
                    is String -> editor.putString(key, value)
                    is Long -> editor.putLong(key, value)
                    is Int -> editor.putInt(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    is Float -> editor.putFloat(key, value)
                }
            }
            // The copied id list can be a different store's list, and once it exists nothing
            // rediscovers ids from the map. Dropping it makes the next read rebuild it from
            // every record now in this file. The pending buffer and the recovery mark are
            // dropped with it: those ids are record bodies, and discovery finds the bodies.
            editor.remove(KEY_CACHED_RECORD_IDS)
            editor.remove(KEY_PENDING_RECORD_IDS)
            editor.remove(KEY_RECOVER_RECORD_IDS)
            editor.apply()
            synchronized(pendingLock) {
                pendingIds.clear()
                pendingHydrated = true
            }
            plaintext.edit().clear().apply()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to migrate plaintext preferences", e)
        }
    }

    /**
     * Initialises the cache and stores the session identity. Returns the opaque user id actually
     * in effect, which for [UserIdentity.Unidentified] is whatever was already persisted, or a
     * newly minted id when there is nothing to fall back on.
     */
    // Synchronized for the same reason storeEvent is: both write recentRecordId. Without it a
    // concurrent setup can roll the counter back to a stale on-disk value, after which storeEvent
    // overwrites an existing undelivered record and that event is lost silently.
    @Synchronized
    fun setup(
        context: Context,
        identity: UserIdentity,
        token: String
    ): String {
        initialize(context)

        recentRecordId = preferences.getLong(KEY_RECENT_RECORD_ID, 0)

        val resolved = resolveOpaqueUserId(identity)
        this.opaqueUserId = resolved.opaqueUserId
        this.token = token

        // One editor, so the two identity values cannot tear apart. Committed synchronously only
        // when a placeholder was just minted: its entire value is being stable across launches, so
        // losing it to a process death would mint a different id next time and break correlation.
        // The common path - an id supplied by the integrator - stays asynchronous.
        val editor = preferences
            .edit()
            .putString(KEY_SESSION_ID, resolved.opaqueUserId)
            .putString(KEY_TOKEN, token)
        if (resolved.wasGenerated) {
            editor.commit()
        } else {
            editor.apply()
        }

        return resolved.opaqueUserId
    }

    /** True while [token] is the one the events API last rejected with a 401 or 403. */
    fun isTokenRejected(): Boolean = rejectedToken?.let { it == token } ?: false

    /**
     * Records that the events API refused [rejected]. Takes the token the request was sent with
     * rather than reading [token], because setup() may have installed a new one while the request
     * was in flight, and that one has not been tried. Written synchronously: this runs on a worker
     * thread, and losing the write would make the next launch resend the same refused token.
     * Holds [rejectedTokenLock] rather than the Cache monitor, so storeEvent and setup on the
     * host's UI thread never wait behind this commit, and skips the write when the token is
     * already marked, so a revoked key costs one write rather than one per event.
     */
    fun rejectToken(rejected: String) {
        synchronized(rejectedTokenLock) {
            if (rejectedToken == rejected) return
            rejectedToken = rejected
            preferences.edit().putString(KEY_REJECTED_TOKEN, rejected).commit()
        }
    }

    /**
     * Clears the rejected mark after the events API accepted [accepted]. A 401 or 403 is not proof
     * the key is revoked - a gateway can answer one for a key that still works - and without this
     * an app that passes the same key on every launch would stay silenced for good. Only clears a
     * mark set for [accepted]: a mark for a different token says nothing about this one. Holds
     * [rejectedTokenLock] for the same reason [rejectToken] does.
     */
    fun acceptToken(accepted: String) {
        synchronized(rejectedTokenLock) {
            if (rejectedToken != accepted) return
            rejectedToken = null
            preferences.edit().remove(KEY_REJECTED_TOKEN).commit()
        }
    }

    private data class ResolvedIdentity(val opaqueUserId: String, val wasGenerated: Boolean)

    /**
     * Decides which opaque user id to use.
     *
     * A [UserIdentity.Identified] id always wins, because audience matching requires the id to
     * correspond to the marketplace's records - an id minted here matches nothing. It is non-blank
     * by construction, so there is nothing to validate again at this point.
     *
     * [UserIdentity.Unidentified] never downgrades an identity we already hold,
     * marketplace-supplied or previously minted, so a caller who cannot name the user does not
     * cost us the id we already had. Only with nothing at all to fall back on do we mint one, so that events remain
     * reportable instead of being rejected by the API for a missing opaqueUserId. Calling setup
     * again with a [UserIdentity.Identified] id replaces it.
     */
    private fun resolveOpaqueUserId(identity: UserIdentity): ResolvedIdentity {
        // Exhaustive over a sealed subject, which the compiler enforces. A third case - the
        // logout/clear this type does not yet have - must not fall silently into the branch below,
        // which keeps the previous user's id and would attribute one person's events to another.
        when (identity) {
            is UserIdentity.Identified -> {
                // Identified.of rejects a blank id, but its constructor is internal, and Kotlin
                // emits internal constructors as public JVM methods - so Java can reach it, and so
                // can any future call site in this module that bypasses the factory. Falling
                // through rather than trusting the invariant keeps the one this cache actually
                // owes the wire: no event leaves with a blank opaqueUserId, which the API rejects.
                if (identity.id.isNotBlank()) {
                    return ResolvedIdentity(identity.id, wasGenerated = false)
                }
                Log.w(TAG, "Blank UserIdentity.Identified id; treating it as Unidentified")
            }
            UserIdentity.Unidentified -> Unit
        }

        val known = opaqueUserId
        if (known.isNotBlank()) {
            // Info, not a warning: Unidentified is a documented, deliberate choice, so an app that
            // legitimately has no id would otherwise warn on every cold start for doing as it was
            // told. The mint below stays at warning - that one is actionable.
            Log.i(TAG, "No opaqueUserId supplied; keeping the id already in effect")
            return ResolvedIdentity(known, wasGenerated = false)
        }

        Log.w(
            TAG,
            "No opaqueUserId supplied; generating a placeholder so events remain reportable. " +
                "Call setup again with UserIdentity.Identified once the marketplace's own id is " +
                "available, otherwise audience matching will not work for these events.",
        )
        return ResolvedIdentity(randomId(), wasGenerated = true)
    }

    fun storeImpression(impressionEvent: ImpressionEvent): Long =
        storeEvent(impressionEvent.toJsonObject().toString())

    fun readImpression(recordId: Long): ImpressionEvent? {
        return ImpressionEvent.fromJson(readEvent(recordId))
    }

    fun storeClick(clickEvent: ClickEvent): Long =
        storeEvent(clickEvent.toJsonObject().toString())

    fun readClick(recordId: Long): ClickEvent? {
        return ClickEvent.fromJson(readEvent(recordId))
    }

    fun storePurchase(purchaseEvent: PurchaseEvent): Long =
        storeEvent(purchaseEvent.toJsonObject().toString())

    fun readPurchase(recordId: Long): PurchaseEvent? {
        return PurchaseEvent.fromJson(readEvent(recordId))
    }

    fun storePageView(pageViewEvent: PageViewEvent): Long =
        storeEvent(pageViewEvent.toJsonObject().toString())

    fun readPageView(recordId: Long): PageViewEvent? {
        return PageViewEvent.fromJson(readEvent(recordId))
    }

    fun storeRender(renderEvent: RenderEvent): Long =
        storeEvent(renderEvent.toJsonObject().toString())

    fun readRender(recordId: Long): RenderEvent? {
        return RenderEvent.fromJson(readEvent(recordId))
    }

    /**
     * Drops every cached record and the stored session identity, in memory as well as on disk.
     * Clearing only the preferences would leave stale values behind for a caller that does not
     * re-initialize, so the in-memory fields are reset too. Test-only.
     */
    @VisibleForTesting
    @Synchronized
    fun clearForTests() {
        // Release [pendingLock] before taking [indexLock]. A flush holds [indexLock] and then
        // [pendingLock]; nesting them the other way here would deadlock a test that clears the
        // cache while a worker is reading it.
        synchronized(pendingLock) {
            pendingIds.clear()
            pendingHydrated = true
            pendingWrites = 0
            pendingUnreadable = false
        }
        synchronized(indexLock) {
            preferences.edit().clear().commit()
            unreadableRecordsForTest.clear()
            unreadableMetadataKeysForTest.clear()
            failEnumerationForTest = false
            blockEnumerationForTest = false
            deliveryGeneration = 0
        }
        synchronized(pendingLock) {
            pendingIds.clear()
            pendingHydrated = true
            pendingWrites = 0
            pendingUnreadable = false
        }
        recentRecordId = 0
        token = ""
        rejectedToken = null
        opaqueUserId = ""
    }

    /** Runs the plaintext migration again. Tests use it to plant a second store. */
    @VisibleForTesting
    @Synchronized
    fun remigratePlaintextForTest() {
        migrateFromPlaintextPreferences(applicationContext)
    }

    /**
     * The next pending read loads the key again, and the in-memory recovery flag is cleared.
     * Tests use it to simulate a new process.
     */
    @VisibleForTesting
    fun resetPendingHydrationForTest() {
        synchronized(pendingLock) {
            pendingIds.clear()
            pendingHydrated = false
            pendingUnreadable = false
        }
    }

    /** Removes one record body and leaves its id listed. */
    @VisibleForTesting
    fun eraseRecordBodyForTest(recordId: Long) {
        preferences.edit().remove(recordKey(recordId)).commit()
    }

    /** The id list as stored, or null when discovery has not published one. */
    @VisibleForTesting
    fun persistedRecordIndexForTest(): String? =
        synchronized(indexLock) { preferences.getString(KEY_CACHED_RECORD_IDS, null) }

    /** Current [deliveryGeneration]. The worker compares this across a pass. */
    fun deliveryGeneration(): Long = deliveryGeneration

    /**
     * Undelivered records, oldest first, at most [limit] of them.
     *
     * A record is only removed once a worker has actually run for it, so anything still here was
     * never delivered. Each record is read and parsed exactly once - the event type and the
     * timestamp both come out of that single pass, because reading a record decrypts it.
     *
     * [limit] bounds how many records are parsed and returned per call. Listing the ids does not
     * decrypt record bodies once [KEY_CACHED_RECORD_IDS] exists. The first read on an older install
     * still discovers ids through the preferences map, which decrypts every entry, and each record
     * actually returned is decrypted once when it is parsed. A value that will not decrypt fails
     * that one read. The others are still returned. If the id list does not exist yet and the map
     * itself cannot be read, this throws [CacheUnreadableException] rather than returning an empty
     * list: an empty list is a drained cache, and treating a failed read as one would stop delivery
     * and skip the capacity bound.
     */
    @Suppress("TooGenericExceptionCaught")
    fun pendingRecords(limit: Int): List<PendingRecord> =
        pendingRecords(limit, MAX_CACHED_RECORDS)

    /** [pendingRecords] with the capacity bound injected, so tests need not write MAX records. */
    @VisibleForTesting
    fun pendingRecordsForTest(limit: Int, capacity: Int): List<PendingRecord> =
        pendingRecords(limit, capacity)

    private fun pendingRecords(limit: Int, capacity: Int): List<PendingRecord> = synchronized(enumerationLock) {
        val all = when (val loaded = loadRecordIds()) {
            is RecordIds.Unreadable -> throw CacheUnreadableException()
            is RecordIds.Ready -> loaded.ids
        }

        // Enforce the capacity bound off the enumeration we already paid for. Doing it as a
        // separate call would double the cost of a sweep, and the enumeration - not the delete - is
        // the expensive half: the delete is one editor and one commit however many records go.
        //
        // This is a resource bound, not a judgement about whether an event is still worth sending.
        // The SDK cannot make that judgement: whether a late event still attributes depends on the
        // marketplace's attribution window, and whether it is still billable depends on the
        // campaign's charge type - a CPM impression is chargeable long after it can attribute.
        // Both facts live server-side, so nothing is discarded here for being old.
        //
        // Deferred records still count toward the bound, and they are the oldest while they are
        // cooling, so they are evicted first. They are then left out of what is returned, so a
        // batch that keeps failing does not fill [limit] and hide records behind it.
        val kept = if (all.size > capacity) {
            val excess = all.take(all.size - capacity)
            discardAll(excess, DiscardReason.CACHE_OVER_CAPACITY)
            all.drop(excess.size)
        } else {
            all
        }
        val ids = excludingDeferred(kept).take(limit)

        val records = mutableListOf<PendingRecord>()
        val absent = mutableListOf<Long>()
        val uninterpretable = mutableListOf<Long>()
        ids.forEach { recordId ->
            try {
                if (recordId in unreadableRecordsForTest) error("unreadable record $recordId")
                // Null means the key is gone. A pending id can outlive its body when the buffer
                // write lands after the delete, and that record was already delivered or dropped.
                // Reporting it as discarded would count a loss that did not happen.
                val json = preferences.getString(recordKey(recordId), null)
                if (json == null) {
                    absent += recordId
                } else {
                    val record = parseRecord(recordId, json)
                    if (record != null) records += record else uninterpretable += recordId
                }
            } catch (e: Exception) {
                Log.e(TAG, "Cached record $recordId cannot be read", e)
                uninterpretable += recordId
            }
        }
        deleteEvents(absent)

        // A record whose event type cannot be determined can never be sent. Nothing knows which
        // endpoint it belongs to. Skipping it without removing it would leave it to be re-read and
        // re-decrypted by every sweep for the lifetime of the install. This is the same call the
        // worker makes when a cached body will not parse back into an event.
        discardAll(uninterpretable, DiscardReason.UNKNOWN_EVENT_TYPE)

        return records
    }

    /** The event type from the top-level JSON key, or null when the shape is unrecognised. */
    private fun parseRecord(recordId: Long, json: String): PendingRecord? {
        val obj = JSONObject(json)
        val key = EVENT_TYPE_BY_JSON_KEY.keys.firstOrNull { obj.has(it) } ?: return null
        return PendingRecord(recordId, EVENT_TYPE_BY_JSON_KEY.getValue(key))
    }

    /**
     * Record ids currently held in the cache, oldest first.
     *
     * Delivery tests assert on this to see whether a record survived its send. An unreadable cache
     * is empty here: [pendingRecords] is what refuses to treat that as a drained cache.
     */
    fun cachedRecordIds(): List<Long> = when (val loaded = loadRecordIds()) {
        is RecordIds.Ready -> loaded.ids
        is RecordIds.Unreadable -> emptyList()
    }

    private sealed class RecordIds {
        class Ready(val ids: List<Long>) : RecordIds()
        data object Unreadable : RecordIds()
    }

    /**
     * The id list when it already exists, plus anything still in the pending buffer. Otherwise the
     * ids discoverable from the preferences map, merged with that buffer. Null discovery means the
     * map itself could not be read. Ids stored after that are still returned, and the list is left
     * unwritten: publishing a partial list would hide every record the failed read could not see.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun loadRecordIds(): RecordIds {
        recoverUnreadablePending()?.let { return it }
        synchronized(indexLock) { readIndexOrNull() }?.let { return RecordIds.Ready(flushPending(it)) }
        val discovered = discoverRecordIds()
        val raced = synchronized(indexLock) { readIndexOrNull() }
        if (raced != null) return RecordIds.Ready(flushPending(raced))
        if (discovered == null) {
            val pending = snapshotPending().sorted()
            val again = synchronized(indexLock) { readIndexOrNull() }
            if (again != null) return RecordIds.Ready(flushPending(again))
            return if (pending.isEmpty()) RecordIds.Unreadable else RecordIds.Ready(pending)
        }
        val included = synchronized(indexLock) {
            val current = readIndexOrNull()
            if (current != null) return@synchronized null
            val pendingNow = snapshotPending()
            writeIndex((discovered + pendingNow).distinct().sorted())
            pendingNow
        }
        if (included == null) {
            val current = synchronized(indexLock) { readIndexOrNull() } ?: discovered
            return RecordIds.Ready(flushPending(current))
        }
        removePending(included)
        return RecordIds.Ready(visibleIds())
    }

    /**
     * When the pending value will not decrypt, rebuild the id list from the record bodies and
     * merge it with the list already stored. Null when there is nothing new to add: the stored
     * list is left in place, so delivery can still send the ids it already had.
     *
     * A map that cannot be read does not give up on the ids that were only in the pending value.
     * Those are newer than the list, so they are read one key at a time from [KEY_RECENT_RECORD_ID]
     * down. A body that will not read is discarded, which is what lets a later enumeration succeed.
     * The recovery mark stays until an enumeration actually rebuilds the list.
     */
    private fun recoverUnreadablePending(): RecordIds? {
        snapshotPending()
        if (!pendingUnreadable && !recoveryOwed()) return null
        val discovered = discoverRecordIds()
        val floor = if (discovered != null) 0L else synchronized(indexLock) { readIndexOrNull() }?.maxOrNull() ?: 0L
        val extra = discovered ?: readableUnmergedIds(preferences, persistedRecentRecordId(preferences, recentRecordId), floor, MAX_CACHED_RECORDS, ::recordKey, unreadableRecordsForTest::remove) { discardAll(it, DiscardReason.UNKNOWN_EVENT_TYPE) } ?: return null
        val included = synchronized(indexLock) {
            val pendingNow = snapshotPending()
            val base = readIndexOrNull() ?: emptyList()
            if (discovered != null) pendingUnreadable = false
            writeIndex((base + extra + pendingNow).distinct().sorted(), discovered != null)
            pendingNow
        }
        removePending(included)
        return RecordIds.Ready(visibleIds())
    }

    private fun recoveryOwed(): Boolean = readMetadata(KEY_RECOVER_RECORD_IDS) != null

    /**
     * Merges the pending buffer into [index]. The snapshot is taken under [indexLock], immediately
     * before the write, so a second flush cannot publish a stale list over a newer one. Ids stored
     * during the write stay in the buffer and are included in the result.
     */
    private fun flushPending(index: List<Long>): List<Long> {
        if (snapshotPending().isEmpty()) return index
        val included = synchronized(indexLock) {
            val current = readIndexOrNull() ?: index
            val pendingNow = snapshotPending()
            if (pendingNow.isEmpty()) return@synchronized emptyList()
            val merged = (current + pendingNow).distinct()
            if (merged != current) writeIndex(merged)
            pendingNow
        }
        removePending(included)
        return visibleIds()
    }

    private fun visibleIds(): List<Long> {
        val index = synchronized(indexLock) { readIndexOrNull() }.orEmpty()
        return (index + snapshotPending()).distinct()
    }

    private fun snapshotPending(): List<Long> {
        val (ids, failedAt) = synchronized(pendingLock) {
            val failed = hydratePendingLocked()
            pendingIds.toList() to failed
        }
        if (failedAt != null) dropUnreadPending(failedAt)
        return ids
    }

    /**
     * Loads the pending buffer. Returns the [pendingWrites] value to drop the key against when
     * the stored value will not decrypt, or null when the buffer is loaded. Caller holds [pendingLock].
     */
    @Suppress("TooGenericExceptionCaught")
    private fun hydratePendingLocked(): Long? {
        if (pendingHydrated) return null
        val raw = try {
            readPendingValue()
        } catch (e: Exception) {
            Log.e(TAG, "Could not read $KEY_PENDING_RECORD_IDS", e)
            pendingIds.clear()
            pendingHydrated = true
            pendingUnreadable = true
            return pendingWrites
        }
        addPendingTokens(raw)
        pendingHydrated = true
        return null
    }

    private fun readPendingValue(): String? {
        if (unreadableMetadataKeysForTest.remove(KEY_PENDING_RECORD_IDS)) {
            error("unreadable metadata $KEY_PENDING_RECORD_IDS")
        }
        return preferences.getString(KEY_PENDING_RECORD_IDS, null)
    }

    private fun addPendingTokens(raw: String?) {
        if (raw.isNullOrEmpty()) return
        raw.split(',').forEach { part -> part.toLongOrNull()?.let { pendingIds.add(it) } }
    }

    /**
     * Removes an unreadable pending value without holding [pendingLock] across the commit.
     * A store that landed during the commit wrote a newer value, and is written back.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun dropUnreadPending(writesAtFailure: Long) {
        val editor = synchronized(pendingLock) {
            if (pendingWrites != writesAtFailure) return
            // The ids that were only in this value are recovered from the record bodies. The id
            // list stays, so a failed enumeration can still deliver what it already listed. The
            // mark makes the next read retry that recovery after a process death.
            preferences.edit()
                .remove(KEY_PENDING_RECORD_IDS)
                .putString(KEY_RECOVER_RECORD_IDS, "1")
        }
        try {
            editor.commit()
        } catch (e: Exception) {
            Log.e(TAG, "Could not drop $KEY_PENDING_RECORD_IDS", e)
            return
        }
        val replacement = synchronized(pendingLock) {
            if (pendingWrites == writesAtFailure) null else pendingIds.joinToString(",")
        }
        if (replacement != null) {
            preferences.edit().putString(KEY_PENDING_RECORD_IDS, replacement).apply()
        }
    }

    /** Appends [recordId] and applies [editor], which also carries the record body. */
    private fun appendPending(recordId: Long, editor: SharedPreferences.Editor) {
        synchronized(pendingLock) {
            val unreadable = hydratePendingLocked() != null
            pendingIds.add(recordId)
            pendingWrites++
            editor.putString(KEY_PENDING_RECORD_IDS, pendingIds.joinToString(","))
            // This apply replaces the corrupt value with a readable one. The ids it held are
            // not in the new buffer. The mark, not a deleted id list, is what makes a later
            // read rebuild from the record bodies.
            if (unreadable) editor.putString(KEY_RECOVER_RECORD_IDS, "1")
            editor.apply()
        }
    }

    /**
     * Drops ids that are now on the id list, keeping any stored after [ids] was snapshotted.
     * Applied, not committed: the caller of [storeEvent] holds [pendingLock] and must not wait
     * on a rewrite of the preferences file.
     */
    private fun removePending(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        val gone = ids.toSet()
        val failedAt = synchronized(pendingLock) {
            val failed = hydratePendingLocked()
            if (pendingIds.none { it in gone }) {
                failed
            } else {
                pendingIds.removeAll(gone)
                pendingWrites++
                preferences.edit().putString(KEY_PENDING_RECORD_IDS, pendingIds.joinToString(",")).apply()
                null
            }
        }
        if (failedAt != null) dropUnreadPending(failedAt)
    }

    /**
     * A metadata value that will not decrypt is treated as absent and removed, so the next read
     * does not throw. Not for [KEY_PENDING_RECORD_IDS]: that read runs on the caller's thread, and
     * this remove is a commit. Caller must not hold [pendingLock].
     */
    @Suppress("TooGenericExceptionCaught")
    private fun readMetadata(key: String): String? {
        return try {
            if (unreadableMetadataKeysForTest.remove(key)) error("unreadable metadata $key")
            preferences.getString(key, null)
        } catch (e: Exception) {
            Log.e(TAG, "Could not read $key", e)
            try {
                preferences.edit().remove(key).commit()
            } catch (removeError: Exception) {
                Log.e(TAG, "Could not drop $key", removeError)
            }
            null
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun discoverRecordIds(): List<Long>? {
        if (blockEnumerationForTest) return null
        if (failEnumerationForTest) {
            failEnumerationForTest = false
            return null
        }
        return try {
            preferences.all.keys.mapNotNull(::recordIdOrNull).sorted()
        } catch (e: Exception) {
            Log.e(TAG, "Could not enumerate cached records", e)
            null
        }
    }

    /** Null when the id list has never been written. Empty when it has been written and holds nothing. */
    private fun readIndexOrNull(): List<Long>? {
        val raw = readMetadata(KEY_CACHED_RECORD_IDS) ?: return null
        if (raw.isEmpty()) return emptyList()
        val parts = raw.split(',')
        val ids = parts.mapNotNull { it.toLongOrNull() }
        return if (ids.size == parts.size) ids else null
    }

    private fun writeIndex(ids: List<Long>, clearRecovery: Boolean = false) {
        val editor = preferences.edit().putString(KEY_CACHED_RECORD_IDS, ids.joinToString(","))
        if (clearRecovery) editor.remove(KEY_RECOVER_RECORD_IDS)
        editor.commit()
    }

    private fun readDeferred(): MutableMap<Long, Long> {
        val raw = readMetadata(KEY_DEFERRED_RECORDS)
        if (raw.isNullOrEmpty()) return linkedMapOf()
        val deferred = linkedMapOf<Long, Long>()
        raw.split(',').forEach { part ->
            val bits = part.split(':')
            if (bits.size != 2) return@forEach
            val id = bits[0].toLongOrNull() ?: return@forEach
            val until = bits[1].toLongOrNull() ?: return@forEach
            deferred[id] = until
        }
        return deferred
    }

    private fun encodeDeferred(deferred: Map<Long, Long>): String =
        deferred.entries.joinToString(",") { "${it.key}:${it.value}" }

    /** Ids whose cooldown has not elapsed are left out. Expired ones are dropped from the set. */
    private fun excludingDeferred(ids: List<Long>): List<Long> = synchronized(indexLock) {
        val deferred = readDeferred()
        if (deferred.isEmpty()) return ids
        val now = System.currentTimeMillis()
        val expired = deferred.filter { it.value <= now }.keys.toList()
        if (expired.isNotEmpty()) {
            expired.forEach { deferred.remove(it) }
            preferences.edit().putString(KEY_DEFERRED_RECORDS, encodeDeferred(deferred)).commit()
        }
        ids.filter { it !in deferred }
    }

    /**
     * Keeps a batch that has exhausted its attempts from being the oldest thing every later run
     * sends first. The records stay cached. [pendingRecords] skips them until the cooldown ends.
     */
    fun deferRecords(recordIds: Collection<Long>) {
        if (recordIds.isEmpty()) return
        synchronized(indexLock) {
            val until = System.currentTimeMillis() + RECORD_DEFER_COOLDOWN_MS
            val deferred = readDeferred()
            recordIds.forEach { deferred[it] = until }
            preferences.edit().putString(KEY_DEFERRED_RECORDS, encodeDeferred(deferred)).commit()
        }
    }

    /** Drops the cooldown so a test can observe the retry without waiting out [RECORD_DEFER_COOLDOWN_MS]. */
    @VisibleForTesting
    fun expireDeferredForTest() {
        synchronized(indexLock) {
            preferences.edit().remove(KEY_DEFERRED_RECORDS).commit()
        }
    }

    /**
     * Adds an id written straight into the preferences file, past [storeEvent]. Tests plant corrupt
     * bodies that the public API cannot produce, and those ids still have to be on the list or the
     * next read will not see them.
     */
    @VisibleForTesting
    fun adoptPlantedRecordForTest(recordId: Long) {
        appendPending(recordId, preferences.edit())
    }

    /** Drops [recordIds] from the id list and the deferred set. Caller holds [indexLock]. */
    private fun forgetIds(recordIds: Collection<Long>, editor: SharedPreferences.Editor) {
        val gone = recordIds.toSet()
        val index = readIndexOrNull()
        if (index != null) {
            editor.putString(KEY_CACHED_RECORD_IDS, index.filter { it !in gone }.joinToString(","))
        }
        val deferred = readDeferred()
        if (gone.any { it in deferred }) {
            gone.forEach { deferred.remove(it) }
            editor.putString(KEY_DEFERRED_RECORDS, encodeDeferred(deferred))
        }
    }

    /**
     * Parses a record id out of a preferences key, or null when the key is not a record. Note that
     * KEY_RECORD_ID shares the record key prefix, so the suffix has to be numeric.
     */
    private fun recordIdOrNull(key: String): Long? {
        if (!key.startsWith(KEY_RECORD_PREFIX)) return null
        return key.removePrefix(KEY_RECORD_PREFIX).toLongOrNull()
    }

    /**
     * Removes a delivered record. Written synchronously: this runs on a worker thread, and if the
     * process dies before an async write lands the record survives and the next sweep delivers the
     * same event again - which the events API would count twice, since it does not de-duplicate on
     * event id.
     */
    fun deleteEvent(recordId: Long) {
        deleteEvents(listOf(recordId))
    }

    /**
     * The single exit for an undelivered event.
     *
     * All discards route through here so that "what can destroy an event, and why" is answerable by
     * reading one function, and the host's [EventDiscardListener] hears about every one of them.
     * Delivery is deliberately not a discard: [deleteEvent] after a successful send is a completion,
     * not a loss, and conflating the two would make the count useless.
     */
    fun discard(recordId: Long, reason: DiscardReason, detail: String? = null) {
        Log.e(TAG, "Discarding record $recordId: $reason${detail?.let { " ($it)" } ?: ""}")
        deleteEvent(recordId)
        notifyDiscarded(reason, 1)
    }

    /**
     * [discard] for an event rejected before it was ever stored, so there is no record to delete.
     * Routed through here anyway so the listener and the log hear about it like any other loss.
     */
    fun discardUnstored(reason: DiscardReason, detail: String) {
        Log.e(TAG, "Discarding unstored event: $reason ($detail)")
        notifyDiscarded(reason, 1)
    }

    /**
     * [discard] for a batch, in one editor rather than one synchronous write per record. [count] is
     * the number of events the records held, for a caller that knows it.
     */
    fun discardAll(recordIds: Collection<Long>, reason: DiscardReason, count: Int = recordIds.size) {
        if (recordIds.isEmpty()) return
        Log.e(TAG, "Discarding ${recordIds.size} record(s): $reason - ids=$recordIds")
        deleteEvents(recordIds)
        notifyDiscarded(reason, count)
    }

    /**
     * [discardAll] for the [count] events a 400 rejected out of a batch: [removed] records held
     * nothing else, and each of [rewritten] keeps only the events that were not rejected. One
     * editor, so a record never loses its rejected events without the rest being kept. A record
     * already gone is not written back: whoever removed it has accounted for it.
     */
    fun discardRejected(removed: Collection<Long>, rewritten: Map<Long, String>, count: Int) {
        Log.e(TAG, "Discarding $count rejected event(s): removed=$removed rewritten=${rewritten.keys}")
        synchronized(indexLock) {
            val editor = preferences.edit()
            removed.forEach { editor.remove(recordKey(it)) }
            rewritten.forEach { (recordId, json) ->
                if (preferences.contains(recordKey(recordId))) editor.putString(recordKey(recordId), json)
            }
            forgetIds(removed, editor)
            editor.commit()
        }
        removePending(removed)
        notifyDiscarded(DiscardReason.PERMANENTLY_REJECTED, count)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun notifyDiscarded(reason: DiscardReason, count: Int) {
        val listener = discardListener ?: return
        try {
            listener.onEventsDiscarded(reason, count)
        } catch (e: Exception) {
            Log.e(TAG, "EventDiscardListener threw", e)
        }
    }

    /** Removes several records in one editor, so pruning a backlog is one synchronous write. */
    fun deleteEvents(recordIds: Collection<Long>) {
        if (recordIds.isEmpty()) return
        synchronized(indexLock) {
            val editor = preferences.edit()
            recordIds.forEach { editor.remove(recordKey(it)) }
            forgetIds(recordIds, editor)
            editor.commit()
        }
        removePending(recordIds)
    }

    private fun readEvent(recordId: Long): String? {
        val json = preferences.getString(recordKey(recordId), "")
        if (TextUtils.isEmpty(json)) {
            return null
        }

        return json
    }

    private fun recordKey(recordId: Long) = String.format(
        Locale.ENGLISH,
        KEY_RECORD,
        recordId
    )

    /**
     * Writes an event, the record counter, and the pending id in a single editor so the three
     * cannot tear apart.
     *
     * The id list itself is not touched here. Rewriting it decrypts and re-encrypts every cached
     * id, and the worker holds [indexLock] across the commits that do that. This runs on the
     * caller's thread, so it only appends to the short pending buffer. The worker merges that
     * buffer into the list. The id is on disk in the same editor as the body, so a process death
     * before the merge still leaves it for the next launch.
     */
    @Synchronized
    private fun storeEvent(json: String): Long {
        val recordId = if (recentRecordId < Long.MAX_VALUE) recentRecordId + 1 else 0
        deliveryGeneration++
        val editor = preferences
            .edit()
            .putString(recordKey(recordId), json)
            .putLong(KEY_RECENT_RECORD_ID, recordId)
        appendPending(recordId, editor)
        recentRecordId = recordId
        return recordId
    }
}
