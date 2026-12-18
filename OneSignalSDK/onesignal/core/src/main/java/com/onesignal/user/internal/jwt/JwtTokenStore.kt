package com.onesignal.user.internal.jwt

import com.onesignal.IUserJwtInvalidatedListener
import com.onesignal.UserJwtInvalidatedEvent
import com.onesignal.common.events.EventProducer
import com.onesignal.common.threading.OneSignalDispatchers
import com.onesignal.core.internal.preferences.IPreferencesService
import com.onesignal.core.internal.preferences.PreferenceOneSignalKeys
import com.onesignal.core.internal.preferences.PreferenceStores
import com.onesignal.debug.internal.logging.Logging
import org.json.JSONException
import org.json.JSONObject

/**
 * Persistent store mapping externalId -> JWT. Multi-user so ops queued under a previous user
 * can still resolve their JWT at execution time. Storage is unconditional; *usage* of JWTs is
 * gated on `IdentityVerificationService.ivBehaviorActive`.
 *
 * Notifies two distinct audiences on JWT changes:
 *  - SDK-internal subscribers via [IJwtUpdateListener] ([addInternalUpdateListener]).
 *  - Developer-facing subscribers via [IUserJwtInvalidatedListener]
 *    ([addUserJwtInvalidatedListener]), asked once per externalId until a token is stored for it.
 *    Like iOS, a listener added later is told every ask still unanswered, and adding one already
 *    registered keeps a single registration but replays those asks to it again. Asks are kept in
 *    memory only, so a new session asks again for work that is still waiting on a token.
 */
@Suppress("TooManyFunctions") // token storage plus the iOS-style ask bookkeeping
class JwtTokenStore(
    private val _prefs: IPreferencesService,
) {
    private val tokens: MutableMap<String, String> = mutableMapOf()
    private var isLoaded: Boolean = false
    private val internalUpdateListeners = EventProducer<IJwtUpdateListener>()

    // Guarded by `tokens`, like the asks, so a new listener added while an ask is being delivered
    // is told about it exactly once: by that delivery or by its own replay, never both. Re-adding a
    // listener already held replays to it on purpose, so it may hear an in-flight ask twice.
    private val publicInvalidatedListeners = LinkedHashSet<IUserJwtInvalidatedListener>()

    // externalId -> number of the ask still unanswered for it.
    private val askedForToken = LinkedHashMap<String, Long>()
    private var lastAskNumber = 0L
    private val storedThisSession = HashSet<String>()

    // Tests swap this to choose when deliveries run.
    internal var launchDelivery: (suspend () -> Unit) -> Unit = { OneSignalDispatchers.launchOnDefault(it) }

    /** Subscribes an SDK-internal listener notified when a stored JWT changes. */
    fun addInternalUpdateListener(listener: IJwtUpdateListener) = internalUpdateListeners.subscribe(listener)

    /** Unsubscribes a previously added SDK-internal [IJwtUpdateListener]. */
    fun removeInternalUpdateListener(listener: IJwtUpdateListener) = internalUpdateListeners.unsubscribe(listener)

    /**
     * Subscribes a developer-facing listener and replays every ask still unanswered to it. Adding
     * a listener already subscribed does not register it twice; it only replays.
     */
    fun addUserJwtInvalidatedListener(listener: IUserJwtInvalidatedListener) {
        val pending =
            synchronized(tokens) {
                publicInvalidatedListeners.add(listener)
                askedForToken.toMap()
            }
        if (pending.isEmpty()) return
        launchDelivery {
            for ((externalId, askNumber) in pending) deliverAsk(listener, externalId, askNumber)
        }
    }

    /** Unsubscribes a previously added developer-facing [IUserJwtInvalidatedListener]. */
    fun removeUserJwtInvalidatedListener(listener: IUserJwtInvalidatedListener) {
        synchronized(tokens) { publicInvalidatedListeners.remove(listener) }
    }

    /** Returns the JWT stored for [externalId], or `null` if none is held. */
    fun getJwt(externalId: String): String? {
        synchronized(tokens) {
            ensureLoaded()
            return tokens[externalId]
        }
    }

    /** Null [jwt] is a no-op; call [invalidateJwt] to remove a token. */
    fun putJwt(
        externalId: String,
        jwt: String?,
    ) {
        if (jwt == null) return
        val changed: Boolean
        synchronized(tokens) {
            ensureLoaded()
            changed = tokens[externalId] != jwt
            tokens[externalId] = jwt
            storedThisSession.add(externalId)
            askedForToken.remove(externalId)
            if (changed) {
                persist()
            }
        }
        if (changed) {
            internalUpdateListeners.fire { it.onJwtUpdated(externalId) }
        }
    }

    /**
     * Removes the JWT for [externalId] and asks the app for a new one through
     * [IUserJwtInvalidatedListener]. Don't call from internal cleanup paths (logout, user
     * switch) — use a different mechanism if you need to clear without notifying the app.
     */
    fun invalidateJwt(externalId: String) {
        synchronized(tokens) {
            ensureLoaded()
            if (tokens.remove(externalId) != null) {
                persist()
            }
        }
        askForToken(externalId)
    }

    /**
     * Like [invalidateJwt], for a request the server rejected after signing it with [rejectedJwt].
     * A token stored while that request was in flight is kept and nothing is asked: the retry
     * signs with it. Returns `false` in that case.
     */
    internal fun invalidateRejectedJwt(
        externalId: String,
        rejectedJwt: String?,
    ): Boolean {
        synchronized(tokens) {
            ensureLoaded()
            val stored = tokens[externalId]
            if (stored != null && stored != rejectedJwt) return false
            if (stored != null) {
                tokens.remove(externalId)
                persist()
            }
        }
        askForToken(externalId)
        return true
    }

    /**
     * Tells developer-facing subscribers that [externalId] needs a JWT, unless it was already
     * asked and no token has been stored since.
     */
    internal fun askForToken(externalId: String) {
        val askNumber: Long
        val listeners: List<IUserJwtInvalidatedListener>
        synchronized(tokens) {
            if (externalId in askedForToken) return
            askNumber = ++lastAskNumber
            askedForToken[externalId] = askNumber
            listeners = publicInvalidatedListeners.toList()
        }
        if (listeners.isEmpty()) return
        // On a background thread so the SDK's internal thread (op-repo / HYDRATE paths) doesn't
        // run app code synchronously.
        launchDelivery {
            for (listener in listeners) deliverAsk(listener, externalId, askNumber)
        }
    }

    /** Skips an ask answered or replaced since it was made, and a listener removed since. */
    private fun deliverAsk(
        listener: IUserJwtInvalidatedListener,
        externalId: String,
        askNumber: Long,
    ) {
        val stillWanted =
            synchronized(tokens) {
                askedForToken[externalId] == askNumber && listener in publicInvalidatedListeners
            }
        if (stillWanted) notifyListener(listener, externalId)
    }

    /** Lets [externalId] be asked again even though no token was stored. */
    internal fun clearAsk(externalId: String) {
        synchronized(tokens) { askedForToken.remove(externalId) }
    }

    /** External IDs asked for a token that have not had one stored since. */
    internal fun pendingTokenAsks(): List<String> = synchronized(tokens) { askedForToken.keys.toList() }

    // A throwing listener must not break the others or reach the operation queue, which would
    // drop the failing op.
    private fun notifyListener(
        listener: IUserJwtInvalidatedListener,
        externalId: String,
    ) {
        runCatching { listener.onUserJwtInvalidated(UserJwtInvalidatedEvent(externalId)) }
            .onFailure { ex ->
                Logging.warn("JwtTokenStore: IUserJwtInvalidatedListener threw for externalId=$externalId", ex)
            }
    }

    /**
     * Drops JWTs whose externalId isn't in [activeIds]. Call on cold start to bound growth.
     * Keeps tokens stored this session: one supplied while startup is still running belongs to a
     * user [activeIds] may not include yet.
     */
    fun pruneToExternalIds(activeIds: Set<String>) {
        val removed: Set<String>
        synchronized(tokens) {
            ensureLoaded()
            val toRemove = tokens.keys - activeIds - storedThisSession
            removed = toRemove.toSet()
            if (removed.isNotEmpty()) {
                tokens.keys.removeAll(removed)
                persist()
            }
        }
        if (removed.isNotEmpty()) {
            Logging.debug("JwtTokenStore: dropped JWTs for users with no remaining work: $removed")
        }
        for (externalId in removed) {
            internalUpdateListeners.fire { it.onJwtUpdated(externalId) }
        }
    }

    /** Caller must hold `synchronized(tokens)`. */
    private fun ensureLoaded() {
        if (isLoaded) return
        val json =
            _prefs.getString(
                PreferenceStores.ONESIGNAL,
                PreferenceOneSignalKeys.PREFS_OS_JWT_TOKENS,
            )
        if (json != null) {
            try {
                val obj = JSONObject(json)
                for (key in obj.keys()) {
                    tokens[key] = obj.getString(key)
                }
            } catch (e: JSONException) {
                Logging.warn("JwtTokenStore: failed to parse persisted tokens, starting fresh: ${e.message}")
            }
        }
        isLoaded = true
    }

    /** Caller must hold `synchronized(tokens)`. */
    private fun persist() {
        _prefs.saveString(
            PreferenceStores.ONESIGNAL,
            PreferenceOneSignalKeys.PREFS_OS_JWT_TOKENS,
            JSONObject(tokens.toMap()).toString(),
        )
    }
}
