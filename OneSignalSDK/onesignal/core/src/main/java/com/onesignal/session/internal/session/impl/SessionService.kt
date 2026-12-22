package com.onesignal.session.internal.session.impl

import android.app.ActivityManager
import android.os.Build
import android.os.Process
import com.onesignal.common.IDManager
import com.onesignal.common.events.EventProducer
import com.onesignal.common.modeling.ISingletonModelStoreChangeHandler
import com.onesignal.common.modeling.Model
import com.onesignal.common.modeling.ModelChangeTags
import com.onesignal.common.modeling.ModelChangedArgs
import com.onesignal.common.threading.OneSignalDispatchers
import com.onesignal.common.threading.runOnSerialIO
import com.onesignal.core.internal.application.IApplicationLifecycleHandler
import com.onesignal.core.internal.application.IApplicationService
import com.onesignal.core.internal.background.IBackgroundService
import com.onesignal.core.internal.config.ConfigModel
import com.onesignal.core.internal.config.ConfigModelStore
import com.onesignal.core.internal.features.IFeatureManager
import com.onesignal.core.internal.operations.IOperationRepo
import com.onesignal.core.internal.startup.IBootstrapService
import com.onesignal.core.internal.startup.IStartableService
import com.onesignal.core.internal.time.ITime
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.features.FeatureFlag
import com.onesignal.session.internal.session.ISessionLifecycleHandler
import com.onesignal.session.internal.session.ISessionService
import com.onesignal.session.internal.session.SessionModel
import com.onesignal.session.internal.session.SessionModelStore
import com.onesignal.session.internal.session.operations.CreateSessionOperation
import com.onesignal.session.internal.session.operations.UpdateSessionOperation
import com.onesignal.user.internal.backend.IdentityConstants
import com.onesignal.user.internal.identity.IdentityModel
import com.onesignal.user.internal.identity.IdentityModelStore
import com.onesignal.user.internal.jwt.JwtRequirement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KMutableProperty1

/**
 * The implementation for [ISessionService] will continue a session as long as the app remains
 * "active" (in the foreground).  If the app becomes "inactive" (moved to the background, or killed)
 * and does not become active within a certain time period, the session is ended.
 *
 * This implementation subscribes itself as a [IApplicationLifecycleHandler] to know when the app
 * has moved into/out of focus, and implements [IBackgroundService] to gain control in the background
 * some amount of time after losing focus.
 *
 * The time threshold for a session to expire is a configuration option: [ConfigModel.sessionFocusTimeout].
 * A focus after that long in the background also ends the session, since the background run can be late.
 *
 * While focused, a session that [SessionModel.usesSessionsApi] reports its duration every
 * [ConfigModel.sessionHeartbeatInterval] of active time, so the server keeps it open and a crash loses little duration.
 * It also reports its duration on each unfocus, so a session killed in the background isn't short.
 *
 * An anonymous user's session holds its create until the first unfocus, a heartbeat, or the session
 * end, so a login before then can move the session to that user. Under identity verification it
 * stays held while its user or subscription ID is local, since the queue would drop it. Until the
 * requirement is known, it stays held the same way, except at the session end.
 *
 * On a user switch, a held create moves to the new user. Otherwise a switch from a logged-in user
 * splits the session, and an anonymous user's login keeps it so it isn't counted twice. If that
 * login turns out to be to an existing user, the session splits once the backend resolves its ID.
 *
 * Time without privacy consent is not counted: losing consent while focused counts as an unfocus,
 * and regaining it while in the foreground counts as a focus. A session that started without
 * consent was never reported, so it starts over once consent is given.
 */
@Suppress("TooManyFunctions")
internal class SessionService(
    private val applicationService: IApplicationService,
    private val configModelStore: ConfigModelStore,
    private val sessionModelStore: SessionModelStore,
    private val time: ITime,
    private val featureManager: IFeatureManager,
    private val identityModelStore: IdentityModelStore,
    private val operationRepo: IOperationRepo,
) : ISessionService, IBootstrapService, IStartableService, IBackgroundService, IApplicationLifecycleHandler {
    // Not a constructor parameter, since the service container can only inject registered services.
    // Tests replace it with a test dispatcher so the end send stays on the virtual clock.
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    // Runs on the serial IO lane so it doesn't race the focus handlers. Not a constructor parameter
    // for the same reason as ioDispatcher; tests replace it to run the heartbeat on a virtual clock.
    internal var launchHeartbeat: (suspend () -> Unit) -> Job = OneSignalDispatchers::launchOnSerialIO

    // Not constructor parameters for the same reason as ioDispatcher; tests replace them.
    internal var currentPid: () -> Int = Process::myPid
    internal var processExitTimes: (pid: Int) -> List<Long> = ::readProcessExitTimes
    private val heartbeat = Heartbeat()

    override val startTime: Long
        // Pre-bootstrap default returns "now" so call sites computing `_time.currentTimeMillis - startTime`
        // (e.g. IAM session-duration / SESSION_TIME triggers) see ~0ms elapsed instead of ~58 years
        // (which is what `0L` / Jan 1970 would produce).
        get() = session?.startTime ?: time.currentTimeMillis

    /**
     * Run in the background when the session would time out, only if a session is currently active.
     *
     * Returns null if [bootstrap] has not yet run -- callers that invoke us before bootstrap
     * (possible when init is still in flight) should treat this
     * as "no schedule needed" rather than crashing on a null-deref.
     */
    override val scheduleBackgroundRunIn: Long?
        get() {
            val session = this.session ?: return null
            val config = this.config ?: return null
            if (!session.isValid) return null
            val unfocusTime = session.unfocusTime ?: return config.sessionFocusTimeout
            return (config.sessionFocusTimeout - (time.currentTimeMillis - unfocusTime)).coerceAtLeast(0L)
        }

    private val sessionLifeCycleNotifier: EventProducer<ISessionLifecycleHandler> = EventProducer()
    private var session: SessionModel? = null
    private var config: ConfigModel? = null
    private var shouldFireOnSubscribe = false

    // True if app has been foregrounded at least once since the app started
    private var hasFocused = false

    // Serial IO lane only.
    private var isFocused = false

    // Set while focused without privacy consent, so the next unfocus adds no time. Serial IO lane only.
    private var pausedForConsent = false

    // Serial IO lane only.
    private var startedWithoutConsent = false

    // SessionModel.unfocusTime on the monotonic clock, so a wall-clock change can't affect the timeout
    // check on focus. Cleared with it, but not saved, since a cold start ends the session anyway.
    // Serial IO lane only.
    private var unfocusElapsedMs: Long? = null

    private val pendingDirectAttributionId = AtomicReference<String?>()

    // Lets an end that read process deaths outside the lock tell whether a focus started the next session meanwhile.
    @Volatile
    private var sessionStarts = 0

    override fun bootstrap() {
        session = sessionModelStore.model
        config = configModelStore.model
    }

    override fun start() {
        applicationService.addApplicationLifecycleHandler(this)
        configModelStore.subscribe(ConsentChangeHandler())
        configModelStore.subscribe(HeartbeatIntervalChangeHandler())
        identityModelStore.subscribe(PinnedLocalIdTranslator(IdentityConstants.ONESIGNAL_ID, SessionModel::onesignalId))
        identityModelStore.subscribe(UserSwitchHandler())
        configModelStore.subscribe(PinnedLocalIdTranslator(ConfigModel::pushSubscriptionId.name, SessionModel::subscriptionId))
    }

    private inner class UserSwitchHandler : ISingletonModelStoreChangeHandler<IdentityModel> {
        override fun onModelReplaced(
            model: IdentityModel,
            tag: String,
        ) {
            // A user refresh replaces the model for the same user.
            if (tag == ModelChangeTags.HYDRATE) return
            val onesignalId = model.takeIf { it.hasProperty(IdentityConstants.ONESIGNAL_ID) }?.onesignalId
            val externalId = model.externalId
            val subscriptionId = config?.pushSubscriptionId
            val nowMs = time.currentTimeMillis
            val elapsedMs = time.elapsedRealtimeMillis
            runOnSerialIO {
                // Before the first focus, the session is the last run's, which the cold start ends.
                if (!hasFocused) return@runOnSerialIO
                val session = session?.takeIf { it.isValid && it.usesSessionsApi && !it.isSplitPending } ?: return@runOnSerialIO
                // Every switch makes a new local ID, so a match means a focus or split that ran after
                // this switch already started the session from the live user.
                if (onesignalId != null && session.onesignalId == onesignalId) return@runOnSerialIO
                session.keptLoginOnesignalId = null
                when {
                    session.isCreateHeld -> {
                        Logging.debug("SessionService: moving session ${session.sessionId} with its held create to the new user")
                        session.onesignalId = onesignalId
                        session.subscriptionId = subscriptionId
                        session.externalId = externalId
                        if (externalId != null) releaseHeldCreate(session)
                    }
                    session.externalId == null -> {
                        session.externalId = externalId
                        session.keptLoginOnesignalId = onesignalId?.takeIf { IDManager.isLocalId(it) }
                    }
                    else -> handleSplit(nowMs, elapsedMs)
                }
            }
        }

        /**
         * Splits a session kept at an anonymous user's login once the login's local ID resolves to
         * a different user, as when the external ID already belongs to an existing user.
         */
        override fun onModelUpdated(
            args: ModelChangedArgs,
            tag: String,
        ) {
            val localId = (args.oldValue as? String)?.takeIf { args.property == IdentityConstants.ONESIGNAL_ID && IDManager.isLocalId(it) }
            val backendId = (args.newValue as? String)?.takeUnless { IDManager.isLocalId(it) }
            if (localId == null || backendId == null) return
            val nowMs = time.currentTimeMillis
            val elapsedMs = time.elapsedRealtimeMillis
            runOnSerialIO {
                if (!hasFocused) return@runOnSerialIO
                val session = session?.takeIf { it.keptLoginOnesignalId == localId } ?: return@runOnSerialIO
                session.keptLoginOnesignalId = null
                val keptId = session.onesignalId
                // A kept local ID has no backend ID to compare with, so the session stays kept.
                if (keptId == null || IDManager.isLocalId(keptId) || keptId == backendId) return@runOnSerialIO
                handleSplit(nowMs, elapsedMs)
            }
        }
    }

    /**
     * A session that starts before the user is created pins local IDs. When the backend replaces
     * a local ID in place, carry it over to the pinned copy. Changes from a non-local ID, such as a
     * login or user switch, leave the pinned IDs alone.
     */
    private inner class PinnedLocalIdTranslator<TModel : Model>(
        private val sourceProperty: String,
        private val pinnedId: KMutableProperty1<SessionModel, String?>,
    ) : ISingletonModelStoreChangeHandler<TModel> {
        override fun onModelReplaced(
            model: TModel,
            tag: String,
        ) = Unit

        override fun onModelUpdated(
            args: ModelChangedArgs,
            tag: String,
        ) {
            val localId =
                (args.oldValue as? String)?.takeIf { args.property == sourceProperty && IDManager.isLocalId(it) }
            val backendId = (args.newValue as? String)?.takeUnless { IDManager.isLocalId(it) }
            if (localId == null || backendId == null) return

            runOnSerialIO {
                val session = this@SessionService.session ?: return@runOnSerialIO
                if (pinnedId.get(session) == localId) pinnedId.set(session, backendId)
            }
        }
    }

    /**
     * A heartbeat armed before the params fetch, such as on first launch, would otherwise wait out
     * the stale interval before picking up the fetched one.
     */
    private inner class HeartbeatIntervalChangeHandler : ISingletonModelStoreChangeHandler<ConfigModel> {
        override fun onModelReplaced(
            model: ConfigModel,
            tag: String,
        ) = runOnSerialIO { heartbeat.restartIfRunning() }

        override fun onModelUpdated(
            args: ModelChangedArgs,
            tag: String,
        ) = Unit
    }

    private inner class ConsentChangeHandler : ISingletonModelStoreChangeHandler<ConfigModel> {
        override fun onModelReplaced(
            model: ConfigModel,
            tag: String,
        ) = onConsentChanged()

        override fun onModelUpdated(
            args: ModelChangedArgs,
            tag: String,
        ) {
            if (args.property == ConfigModel::consentRequired.name || args.property == ConfigModel::consentGiven.name) {
                onConsentChanged()
            }
        }
    }

    private fun onConsentChanged() {
        val nowMs = time.currentTimeMillis
        val elapsedMs = time.elapsedRealtimeMillis
        runOnSerialIO {
            // A focus that has not arrived yet checks consent itself.
            if (session == null || !hasFocused || !applicationService.isInForeground) return@runOnSerialIO
            val awaitingConsent = config?.isAwaitingConsent == true
            if (awaitingConsent && !pausedForConsent) {
                Logging.debug("SessionService: privacy consent revoked, pausing the session")
                handleOnUnfocused(nowMs, elapsedMs)
                pausedForConsent = true
            } else if (!awaitingConsent && pausedForConsent) {
                Logging.debug("SessionService: privacy consent given, resuming the session")
                if (pausedPastTimeout(nowMs)) endSession()?.let { operationRepo.enqueue(it) }
                handleOnFocus(false, nowMs, elapsedMs, null)
            }
        }
    }

    /**
     * The background run that ends a timed-out session can run late, or not at all while offline.
     * While awaiting consent, the check waits until consent is given.
     */
    private fun endIfBackgroundedPastTimeout(focusElapsedMs: Long) {
        val backgroundMs = unfocusElapsedMs?.let { focusElapsedMs - it }
        val timeout = config?.takeUnless { it.isAwaitingConsent }?.sessionFocusTimeout ?: Long.MAX_VALUE
        if (backgroundMs != null && backgroundMs >= timeout && session?.isValid == true) {
            Logging.debug("SessionService: back after ${backgroundMs}ms in the background, ending the session")
            endSession()?.let { operationRepo.enqueue(it) }
        }
    }

    /** Like a return from the background, a pause this long starts the next session. */
    private fun pausedPastTimeout(nowMs: Long): Boolean {
        val unfocusTime = session?.takeIf { it.isValid && !startedWithoutConsent }?.unfocusTime
        val timeout = config?.sessionFocusTimeout
        return unfocusTime != null && timeout != null && nowMs - unfocusTime >= timeout
    }

    override fun attributeNextSessionTo(notificationId: String) {
        pendingDirectAttributionId.set(notificationId)
    }

    /** NOTE: This triggers more often than scheduleBackgroundRunIn defined above,
     * as it runs on the lowest IBackgroundService.scheduleBackgroundRunIn across
     * the SDK.
     */
    override suspend fun backgroundRun() {
        // SyncJob can run early for other services' work, before this session has timed out.
        val session = this.session
        val config = this.config
        if (session?.isValid == true && config != null &&
            session.isFocusTimeoutPending(time.currentTimeMillis, config.sessionFocusTimeout)
        ) {
            return
        }
        val end = endSession() ?: return
        if (config?.isAwaitingConsent == true) {
            // Without consent the end can't be sent, so it waits in the queue until consent is given.
            operationRepo.enqueue(end)
        } else {
            // Android 15+ blocks network requests started after this job finishes, so send the end now
            // rather than after the queue's batching delay. Flushing is bounded to once per session.
            // On timeout the end stays queued and is sent on the next app open.
            // BackgroundManager runs this on Dispatchers.Unconfined, so without the switch the rest of its
            // loop would resume on the operation repo thread that wakes the wait.
            val sent =
                withTimeoutOrNull(END_SESSION_SEND_TIMEOUT_MS) {
                    withContext(ioDispatcher) { operationRepo.enqueueAndWait(end, flush = true) }
                }
            Logging.debug("SessionService.backgroundRun: session end sent: $sent")
        }
    }

    /**
     * @return the operation that ends the session through the sessions API, for the caller to enqueue.
     */
    private fun endSession(): UpdateSessionOperation? {
        val sessionStartsBeforeRead = sessionStarts
        // A binder call, so made before taking the lock.
        val killedFocusExits = killedFocusExits()
        // Locked with handleSplit, which runs on the serial IO lane, so only one of them ends the session.
        val (end, activeDuration, usesSessionsApi) =
            synchronized(this) {
                // Defensive: if bootstrap() has not run yet, there is no session state to end.
                // This can happen when SyncJobService races with
                // an in-flight initWithContext that has not yet reached bootstrapServices().
                // A focus can also have started the next session during the read. isValid is read first,
                // since a focus counts the start before setting isValid.
                val session = this.session?.takeIf { it.isValid && sessionStarts == sessionStartsBeforeRead } ?: return null
                recordKilledFocus(session, killedFocusExits)
                val activeDuration = session.activeDuration
                Logging.debug("SessionService: Session ended. activeDuration: $activeDuration")

                // Read and reset before clearing isValid: after that, a focus on the serial IO lane can start
                // the next session and write these fields while this runs on the background thread.
                val usesSessionsApi = session.usesSessionsApi
                confirmReleasedCreate(session)
                val end =
                    if (usesSessionsApi && !session.isSplitPending && releaseHeldCreate(session, isLastChance = true)) {
                        endSessionOperation(session)
                    } else {
                        null
                    }
                session.isSplitPending = false
                session.keptLoginOnesignalId = null
                if (session.isCreateHeld) {
                    Logging.debug("SessionService: session ${session.sessionId} ended with its create held, not reporting it")
                    session.isCreateHeld = false
                }
                session.activeDuration = 0L
                session.lastHeartbeatDuration = 0L
                session.lastHeartbeatTime = null
                session.lastHeartbeatWallTime = null
                session.focusPid = null
                session.isValid = false
                Triple(end, activeDuration, usesSessionsApi)
            }
        sessionLifeCycleNotifier.fire { it.onSessionEnded(activeDuration, usesSessionsApi) }
        return end
    }

    /**
     * NOTE: When `firedOnSubscribe = true`
     *
     * Typically, the app foregrounding will trigger this callback via the IApplicationService.
     * However, it is possible for OneSignal to initialize too late to capture the Android lifecycle callbacks.
     * In this case, the app is already foregrounded, so this method is fired immediately on subscribing
     * to the IApplicationService. Listeners of this service will not subscribe in time to capture
     * the `onSessionStarted()` callback here, so fire it when they themselves subscribe.
     */
    override fun onFocus(firedOnSubscribe: Boolean) {
        // Capture focus time on the caller's thread so session timestamps reflect lifecycle
        // arrival, not dispatcher latency (SDK-4506).
        val focusTimeMs = time.currentTimeMillis
        val focusElapsedMs = time.elapsedRealtimeMillis
        // Any focus consumes the open, so one that didn't bring the app forward (e.g. it opened a
        // browser) isn't credited to a later organic open. Entry state is read here because it
        // resets on unfocus, which can run before the serial IO lane gets to this focus.
        val directAttributionId =
            pendingDirectAttributionId.getAndSet(null)
                ?.takeIf { applicationService.entryState.isNotificationClick }
        runOnSerialIO {
            handleOnFocus(firedOnSubscribe, focusTimeMs, focusElapsedMs, directAttributionId)
        }
    }

    private fun handleOnFocus(
        firedOnSubscribe: Boolean,
        focusTimeMs: Long,
        focusElapsedMs: Long,
        directAttributionId: String?,
    ) {
        Logging.log(LogLevel.DEBUG, "SessionService.onFocus() - fired from start: $firedOnSubscribe")

        val session = this.session
        if (session == null) {
            Logging.warn("SessionService.onFocus called before bootstrap; ignoring.")
            return
        }

        // Treat app cold starts as a new session, we attempt to end any previous session to do this.
        if (!hasFocused) {
            hasFocused = true
            endSession()?.let { operationRepo.enqueue(it) }
        }

        endIfBackgroundedPastTimeout(focusElapsedMs)

        // Kept while paused for consent, so granting it can tell how long the pause ran.
        if (config?.isAwaitingConsent != true) {
            session.unfocusTime = null
            unfocusElapsedMs = null
        }

        if (!session.isValid || (startedWithoutConsent && config?.isAwaitingConsent != true)) {
            // As the old session was made inactive, we need to create a new session
            shouldFireOnSubscribe = firedOnSubscribe
            session.sessionId = UUID.randomUUID().toString()
            sessionStarts++
            session.startTime = focusTimeMs
            startNextSession(session, focusTimeMs, focusElapsedMs, directAttributionId)
            session.isValid = true
            sessionLifeCycleNotifier.fire { it.onSessionStarted() }
        } else if (session.isSplitPending && config?.isAwaitingConsent != true) {
            startNextSession(session, focusTimeMs, focusElapsedMs, directAttributionId)
            sessionLifeCycleNotifier.fire { it.onSessionActive() }
        } else {
            // existing session: just remember the focus time so we can calculate the active time
            // when onUnfocused is called.
            session.focusTime = focusTimeMs
            session.focusElapsedRealtime = focusElapsedMs
            sessionLifeCycleNotifier.fire { it.onSessionActive() }
        }
        isFocused = true
        pausedForConsent = config?.isAwaitingConsent == true
        session.focusPid = if (pausedForConsent) null else currentPid()
        if (session.usesSessionsApi && !pausedForConsent) heartbeat.start(session) else heartbeat.stop()
    }

    private fun startNextSession(
        session: SessionModel,
        startTimeMs: Long,
        startElapsedMs: Long,
        directAttributionId: String?,
    ) {
        session.sessionsApiStartTime = startTimeMs
        session.focusTime = startTimeMs
        session.focusElapsedRealtime = startElapsedMs
        session.unfocusTime = null
        unfocusElapsedMs = null
        session.isSplitPending = false
        session.keptLoginOnesignalId = null
        session.onesignalId =
            identityModelStore.model
                .takeIf { it.hasProperty(IdentityConstants.ONESIGNAL_ID) }
                ?.onesignalId
        session.subscriptionId = config?.pushSubscriptionId
        session.appId = config?.appId
        session.localSessionId = IDManager.createLocalId()
        session.externalId = identityModelStore.model.externalId
        val create = prepareSessionsApiCreate(session, directAttributionId)
        startedWithoutConsent = config?.isAwaitingConsent == true
        Logging.debug("SessionService: New session started at $startTimeMs")
        create?.let { operationRepo.enqueue(it) }
    }

    /**
     * Ends the current sessions API session at a user switch and starts the next one for the new
     * user. The app session goes on, so onSessionStarted and onSessionEnded don't fire. In the background, the
     * next one starts on the next focus.
     */
    @Synchronized
    private fun handleSplit(
        nowMs: Long,
        elapsedMs: Long,
    ) {
        // Rechecked under the lock: callers check on the serial IO lane, and endSession can end the
        // session from the background thread before this runs.
        val session = this.session?.takeIf { it.isValid && it.usesSessionsApi && !it.isSplitPending } ?: return
        val counting = isFocused && !pausedForConsent
        confirmReleasedCreate(session)
        val end =
            if (counting) {
                val duration = session.activeDuration + session.focusDurationAt(elapsedMs)
                updateSessionOperation(session, maxOf(duration, session.lastHeartbeatDuration), endTime = nowMs)
            } else {
                endSessionOperation(session)
            }
        Logging.debug("SessionService: splitting session ${session.sessionId} at a user switch")
        // In the background, backgroundRun won't send this end, and Android 15+ can block a later send.
        end?.let { operationRepo.enqueue(it, flush = !counting) }
        session.activeDuration = 0L
        session.lastHeartbeatDuration = 0L
        session.lastHeartbeatTime = null
        session.lastHeartbeatWallTime = null
        if (counting) {
            startNextSession(session, nowMs, elapsedMs, null)
            if (session.usesSessionsApi) heartbeat.start(session) else heartbeat.stop()
        } else {
            session.isSplitPending = true
        }
    }

    /**
     * Decides whether a new session reports through the sessions API. The flag must be on, and a
     * session the sessions API can't create falls back to legacy so it is still counted.
     *
     * @return the create to enqueue now, or null if the session uses legacy or its create is held.
     */
    private fun prepareSessionsApiCreate(
        session: SessionModel,
        directAttributionId: String?,
    ): CreateSessionOperation? {
        val create =
            if (featureManager.isEnabled(FeatureFlag.SDK_SESSIONS_V2_API_CUTOVER)) {
                createSessionOperation(session, identityModelStore.model.externalId, directAttributionId)
            } else {
                null
            }
        session.usesSessionsApi = create != null
        session.isCreateHeld = create != null && create.externalId == null
        session.isCreateUnconfirmed = false
        session.directAttributionId = directAttributionId.takeIf { session.isCreateHeld }
        return create?.takeUnless { session.isCreateHeld }
    }

    /**
     * Enqueues a held create. It must be enqueued before any of the session's updates, or the queue
     * rejects them.
     *
     * @return false if the create is still held, so the caller sends no update.
     */
    @Synchronized
    private fun releaseHeldCreate(
        session: SessionModel,
        isLastChance: Boolean = false,
    ): Boolean {
        if (!session.isCreateHeld) return true
        val create = sendableHeldCreate(session, isLastChance)
        if (create != null) {
            // Set before clearing the hold, so no saved state has neither while enqueue hasn't stored it.
            session.isCreateUnconfirmed = true
            session.isCreateHeld = false
            operationRepo.enqueue(create)
        }
        return create != null
    }

    /** Sends a released create again if the queue doesn't have it, as after a kill before it was stored. */
    @Synchronized
    private fun confirmReleasedCreate(session: SessionModel) {
        if (!session.isCreateUnconfirmed) return
        if (!operationRepo.hasSessionCreate(session.localSessionId)) {
            Logging.debug("SessionService: resending the create for session ${session.sessionId}")
            sendableHeldCreate(session, isLastChance = true)?.let { operationRepo.enqueue(it) }
        }
        session.isCreateUnconfirmed = false
        session.directAttributionId = null
    }

    /**
     * @param isLastChance true when the session is ending, so a create still held is never sent.
     * @return the held create, or null while it must stay held.
     */
    private fun sendableHeldCreate(
        session: SessionModel,
        isLastChance: Boolean,
    ): CreateSessionOperation? {
        val identity = identityModelStore.model
        val ownsSession = identity.hasProperty(IdentityConstants.ONESIGNAL_ID) && identity.onesignalId == session.onesignalId
        val externalId = identity.externalId.takeIf { ownsSession }
        val config = config
        // Mid-session, an unknown requirement holds like a required one, so a login can still move
        // the session. At the end the queue waits for the requirement before sending.
        val mayRequireJwt =
            when (config?.useIdentityVerification) {
                JwtRequirement.REQUIRED -> true
                JwtRequirement.UNKNOWN -> !isLastChance
                else -> false
            }
        // Under identity verification the queue drops an anonymous create whose user or subscription
        // is local, so it waits for a login.
        val waitsForLogin =
            externalId == null &&
                mayRequireJwt &&
                listOf(session.onesignalId, session.subscriptionId).any { it != null && IDManager.isLocalId(it) }
        val canSend =
            !waitsForLogin &&
                // The queue drops a create sent without consent.
                config?.isAwaitingConsent != true
        return if (canSend) createSessionOperation(session, externalId, session.directAttributionId) else null
    }

    /** Sends the session's cumulative duration every [ConfigModel.sessionHeartbeatInterval] of active time while focused. */
    private inner class Heartbeat {
        private var job: Job? = null
        private var session: SessionModel? = null

        @Suppress("TooGenericExceptionCaught")
        fun start(session: SessionModel) {
            stop()
            this.session = session
            job =
                launchHeartbeat {
                    // The serial IO scope has no exception handler, so an escaping failure would crash
                    // the app. Stop until the next focus instead, which also can't spin on a failed tick.
                    try {
                        tickForever(session)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Logging.error("SessionService: heartbeat stopped", e)
                    }
                }
        }

        private suspend fun tickForever(session: SessionModel) {
            while (true) {
                // A non-positive interval would loop without suspending.
                val heartbeatIntervalMs =
                    config?.sessionHeartbeatInterval?.takeIf { it > 0 } ?: ConfigModel.DEFAULT_SESSION_HEARTBEAT_INTERVAL_MS
                val focusDuration = session.focusDurationAt(time.elapsedRealtimeMillis)
                val duration = session.activeDuration + focusDuration
                val remaining = session.lastHeartbeatDuration + heartbeatIntervalMs - duration
                if (remaining > 0) {
                    // Rechecked after waking since delay and elapsedRealtime can disagree.
                    delay(remaining)
                    continue
                }
                Logging.debug("SessionService: heartbeat with activeDuration: $duration")
                session.lastHeartbeatDuration = duration
                // Measured from the focus, so a wall-clock jump mid-focus can't move a killed session's end.
                session.lastHeartbeatTime = session.focusTime + focusDuration
                session.lastHeartbeatWallTime = time.currentTimeMillis
                if (releaseHeldCreate(session)) {
                    updateSessionOperation(session, duration)?.let { operationRepo.enqueue(it) }
                }
            }
        }

        fun stop() {
            job?.cancel()
            job = null
            session = null
        }

        /** Re-arms the current wait so a new interval applies now, without starting a stopped heartbeat. */
        fun restartIfRunning() {
            val session = session ?: return
            if (job?.isActive == true) start(session)
        }
    }

    override fun onUnfocused() {
        // Capture on the caller's thread so activeDuration is unaffected by dispatcher latency.
        val unfocusTimeMs = time.currentTimeMillis
        val unfocusElapsedMs = time.elapsedRealtimeMillis
        runOnSerialIO {
            handleOnUnfocused(unfocusTimeMs, unfocusElapsedMs)
            sendCheckpoint()
        }
    }

    private fun sendCheckpoint() {
        val session =
            this.session
                ?.takeIf { it.isValid && it.usesSessionsApi && config?.isAwaitingConsent != true }
                ?.takeIf { releaseHeldCreate(it) }
                // The backend gets whole seconds, so a smaller change would repeat the last report.
                ?.takeIf { MILLISECONDS.toSeconds(it.activeDuration) > MILLISECONDS.toSeconds(it.lastHeartbeatDuration) }
                ?: return
        val duration = session.activeDuration
        session.lastHeartbeatDuration = duration
        Logging.debug("SessionService: checkpoint with activeDuration: $duration")
        // Android 15+ blocks network requests once a backgrounded app is cached, which can happen within
        // the queue's batching delay, so send now. Each flush needs a new focus and a longer duration.
        updateSessionOperation(session, duration)?.let { operationRepo.enqueue(it, flush = true) }
    }

    private fun handleOnUnfocused(
        unfocusTimeMs: Long,
        unfocusElapsedMs: Long,
    ) {
        val session = this.session
        if (session == null) {
            Logging.warn("SessionService.onUnfocused called before bootstrap; ignoring.")
            return
        }
        heartbeat.stop()
        isFocused = false
        session.focusPid = null
        if (pausedForConsent) {
            pausedForConsent = false
            return
        }
        // capture the amount of time the app was focused
        val dt =
            if (session.usesSessionsApi) {
                session.focusDurationAt(unfocusElapsedMs)
            } else {
                unfocusTimeMs - session.focusTime
            }
        session.activeDuration += dt
        session.unfocusTime = unfocusTimeMs
        this.unfocusElapsedMs = unfocusElapsedMs
        session.lastHeartbeatTime = null
        session.lastHeartbeatWallTime = null
        Logging.log(LogLevel.DEBUG, "SessionService.onUnfocused adding time $dt for total: ${session.activeDuration}")
    }

    /**
     * The deaths of the process whose counting focus has no saved unfocus, with its pid. Swiping the
     * app away from recents can kill it before its unfocus is saved.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun killedFocusExits(): Pair<Int, List<Long>>? {
        val pid = session?.takeIf { it.isValid }?.focusPid ?: return null
        return try {
            pid to processExitTimes(pid)
        } catch (e: Exception) {
            // ActivityManager rethrows a binder failure unchecked.
            Logging.warn("SessionService: couldn't read process exits", e)
            null
        }
    }

    /**
     * Ends a counting focus that was killed before its unfocus was saved when its process died.
     * Matched by pid, since the focused process may have left no record and a later one would count
     * the whole gap. A pid reused after the focus is too unlikely to matter.
     */
    private fun recordKilledFocus(
        session: SessionModel,
        exits: Pair<Int, List<Long>>?,
    ) {
        val (_, exitTimes) = exits?.takeIf { (pid, _) -> pid == session.focusPid } ?: return
        val exitTimeMs = exitTimes.filter { it > session.focusTime }.minOrNull() ?: return
        // The heartbeat measured the focus on the monotonic clock, so a wall-clock change before it is taken out.
        val heartbeatWallTime = session.lastHeartbeatWallTime
        val heartbeatTime = session.lastHeartbeatTime
        val clockChangeMs = if (heartbeatWallTime != null && heartbeatTime != null) heartbeatWallTime - heartbeatTime else 0L
        val endTimeMs = exitTimeMs - clockChangeMs
        val dt = (endTimeMs - session.focusTime).coerceAtLeast(0L)
        Logging.debug("SessionService: adding time $dt from a focus that ended when the app was killed")
        session.activeDuration += dt
        session.unfocusTime = endTimeMs
    }

    private fun readProcessExitTimes(pid: Int): List<Long> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return applicationService.appContext
            .getSystemService(ActivityManager::class.java)
            ?.getHistoricalProcessExitReasons(null, pid, 0)
            ?.map { it.timestamp }
            ?: emptyList()
    }

    override fun subscribe(handler: ISessionLifecycleHandler) {
        sessionLifeCycleNotifier.subscribe(handler)
        // If a handler subscribes too late to capture the initial onSessionStarted.
        if (shouldFireOnSubscribe) handler.onSessionStarted()
    }

    override fun unsubscribe(handler: ISessionLifecycleHandler) = sessionLifeCycleNotifier.unsubscribe(handler)

    override val hasSubscribers: Boolean
        get() = sessionLifeCycleNotifier.hasSubscribers

    companion object {
        // Covers the post-create delay when the create is still queued, plus the request itself.
        private const val END_SESSION_SEND_TIMEOUT_MS = 30_000L
    }
}

private fun createSessionOperation(
    session: SessionModel,
    externalId: String?,
    directAttributionId: String?,
): CreateSessionOperation? =
    withSessionIds(session, "creating") { resolvedAppId, onesignalId, subscriptionId ->
        CreateSessionOperation(
            appId = resolvedAppId,
            localSessionId = session.localSessionId,
            onesignalId = onesignalId,
            subscriptionId = subscriptionId,
            startTime = session.sessionsApiStartTime,
            externalId = externalId,
            directAttributionId = directAttributionId,
        )
    }

/** Time in the current focus, which [SessionModel.activeDuration] doesn't include until unfocus. */
private fun SessionModel.focusDurationAt(elapsedRealtimeMs: Long): Long =
    // elapsedRealtime resets on reboot; drop the interval rather than count a negative one.
    (elapsedRealtimeMs - focusElapsedRealtime).coerceAtLeast(0L)

/**
 * An app killed while focused adds its last focus to [SessionModel.activeDuration] and sets
 * [SessionModel.unfocusTime] only when its process death was found, so otherwise fall back to the
 * last focus or heartbeat, whichever is later.
 */
private fun endSessionOperation(session: SessionModel): UpdateSessionOperation? =
    updateSessionOperation(
        session,
        activeDuration = maxOf(session.activeDuration, session.lastHeartbeatDuration),
        endTime = maxOf(session.unfocusTime ?: 0L, session.focusTime, session.lastHeartbeatTime ?: 0L),
    )

private fun updateSessionOperation(
    session: SessionModel,
    activeDuration: Long,
    endTime: Long? = null,
): UpdateSessionOperation? =
    withSessionIds(session, if (endTime != null) "ending" else "updating") { resolvedAppId, onesignalId, subscriptionId ->
        // The end is on the wall clock, which can be set back mid-session; the duration is monotonic.
        val minEndTime = session.sessionsApiStartTime + activeDuration
        if (endTime != null && endTime < minEndTime) {
            Logging.debug("SessionService: raising end time $endTime to $minEndTime, the clock was set back")
        }
        UpdateSessionOperation(
            appId = resolvedAppId,
            sessionId = session.localSessionId,
            onesignalId = onesignalId,
            subscriptionId = subscriptionId,
            activeDuration = activeDuration,
            endTime = endTime?.coerceAtLeast(minEndTime),
        )
    }

private fun <T> withSessionIds(
    session: SessionModel,
    action: String,
    block: (appId: String, onesignalId: String, subscriptionId: String) -> T,
): T? {
    val appId = session.appId
    val onesignalId = session.onesignalId
    val subscriptionId = session.subscriptionId
    if (appId == null || onesignalId == null || subscriptionId == null) {
        Logging.warn(
            "SessionService: not $action session ${session.sessionId}, missing appId: ${appId == null}, " +
                "onesignalId: ${onesignalId == null}, subscriptionId: ${subscriptionId == null}",
        )
        return null
    }
    return block(appId, onesignalId, subscriptionId)
}
