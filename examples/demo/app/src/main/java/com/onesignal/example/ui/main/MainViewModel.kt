package com.onesignal.example.ui.main

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.onesignal.IUserJwtInvalidatedListener
import com.onesignal.OneSignal
import com.onesignal.UserJwtInvalidatedEvent
import com.onesignal.notifications.IPermissionObserver
import com.onesignal.example.data.model.CompositeLoginRequest
import com.onesignal.example.data.model.NotificationExtensionOptions
import com.onesignal.example.data.model.NotificationType
import com.onesignal.example.data.repository.OneSignalRepository
import com.onesignal.example.util.DemoLog
import com.onesignal.example.util.SharedPreferenceUtil
import com.onesignal.user.state.IUserStateObserver
import com.onesignal.user.state.UserChangedState
import com.onesignal.user.subscriptions.IPushSubscriptionObserver
import com.onesignal.user.subscriptions.PushSubscriptionChangedState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainViewModel(application: Application) : AndroidViewModel(application), IPushSubscriptionObserver, IPermissionObserver, IUserStateObserver, IUserJwtInvalidatedListener {

    private companion object {
    }

    private val repository = OneSignalRepository()

    // App ID
    private val _appId = MutableLiveData<String>()
    val appId: LiveData<String> = _appId

    // OneSignal ID
    private val _oneSignalId = MutableLiveData<String?>()
    val oneSignalId: LiveData<String?> = _oneSignalId

    // Push Subscription
    private val _pushSubscriptionId = MutableLiveData<String?>()
    val pushSubscriptionId: LiveData<String?> = _pushSubscriptionId

    private val _pushSubscriptionToken = MutableLiveData<String>()
    val pushSubscriptionToken: LiveData<String> = _pushSubscriptionToken

    private val _pushEnabled = MutableLiveData<Boolean>()
    val pushEnabled: LiveData<Boolean> = _pushEnabled

    // Notification Permission
    private val _hasNotificationPermission = MutableLiveData<Boolean>()
    val hasNotificationPermission: LiveData<Boolean> = _hasNotificationPermission

    // Consent Required
    private val _consentRequired = MutableLiveData<Boolean>()
    val consentRequired: LiveData<Boolean> = _consentRequired

    // Privacy Consent
    private val _privacyConsentGiven = MutableLiveData<Boolean>()
    val privacyConsentGiven: LiveData<Boolean> = _privacyConsentGiven

    // Aliases
    private val _aliases = MutableLiveData<List<Pair<String, String>>>()
    val aliases: LiveData<List<Pair<String, String>>> = _aliases

    // Emails
    private val _emails = MutableLiveData<List<String>>()
    val emails: LiveData<List<String>> = _emails

    // SMS numbers
    private val _smsNumbers = MutableLiveData<List<String>>()
    val smsNumbers: LiveData<List<String>> = _smsNumbers

    // Tags
    private val _tags = MutableLiveData<List<Pair<String, String>>>()
    val tags: LiveData<List<Pair<String, String>>> = _tags

    // Triggers
    private val _triggers = MutableLiveData<List<Pair<String, String>>>()
    val triggers: LiveData<List<Pair<String, String>>> = _triggers

    // In-App Messages Paused
    private val _inAppMessagesPaused = MutableLiveData<Boolean>()
    val inAppMessagesPaused: LiveData<Boolean> = _inAppMessagesPaused

    // Location Shared
    private val _locationShared = MutableLiveData<Boolean>()
    val locationShared: LiveData<Boolean> = _locationShared

    // Notification service extension switches (demo app only, read by DemoNotificationServiceExtension)
    private val _notificationExtensionOptions = MutableLiveData<NotificationExtensionOptions>()
    val notificationExtensionOptions: LiveData<NotificationExtensionOptions> = _notificationExtensionOptions

    // Identity Verification toggle (demo app only, controls alias used for API calls)

    // Loading state
    private val _isLoading = MutableLiveData<Boolean>()
    val isLoading: LiveData<Boolean> = _isLoading

    // External User ID (for login state display)
    private val _externalUserId = MutableLiveData<String?>()
    val externalUserId: LiveData<String?> = _externalUserId

    private val _language = MutableLiveData<String>()
    val language: LiveData<String> = _language

    // Local lists to track added items
    private val aliasesList = mutableListOf<Pair<String, String>>()
    private val emailsList = mutableListOf<String>()
    private val smsNumbersList = mutableListOf<String>()
    private val tagsList = mutableListOf<Pair<String, String>>()
    private val triggersList = mutableListOf<Pair<String, String>>()

    // Monotonic counter for fetchUserDataFromApi. Mirrors the Capacitor demo's
    // `requestSequenceRef` so stale fetches after rapid login/logout cycles
    // don't overwrite fresh state. Touched only on the main thread.
    private var fetchRequestSequence = 0L

    init {
        DemoLog.i("App initialized")
        loadInitialState()
        OneSignal.User.pushSubscription.addObserver(this)
        OneSignal.Notifications.addPermissionObserver(this)
        OneSignal.User.addObserver(this)
        OneSignal.addUserJwtInvalidatedListener(this)
        DemoLog.d("init: observers registered, current onesignalId=${OneSignal.User.onesignalId}")
        DemoLog.d("OneSignal ID: ${OneSignal.User.onesignalId ?: "not set"}")
    }

    // IPermissionObserver
    override fun onNotificationPermissionChange(permission: Boolean) {
        DemoLog.show("Permission changed: $permission")
        _hasNotificationPermission.postValue(permission)
    }

    // IUserStateObserver - called when user changes (login/logout)
    override fun onUserStateChange(state: UserChangedState) {
        DemoLog.show("User changed: onesignalId=${state.current.onesignalId.orNullText()}, externalId=${state.current.externalId.orNullText()}")
        _oneSignalId.postValue(state.current.onesignalId)
        viewModelScope.launch(Dispatchers.Main) {
            loadExistingAliases()
            loadExistingTags()
            refreshPushSubscription()
            fetchUserDataFromApi()
        }
    }

    private fun loadInitialState() {
        val context = getApplication<Application>()
        
        _appId.value = com.onesignal.example.BuildConfig.ONESIGNAL_APP_ID
        _consentRequired.value = repository.getConsentRequired()
        _privacyConsentGiven.value = repository.getPrivacyConsent()
        _inAppMessagesPaused.value = repository.isInAppMessagesPaused()
        _locationShared.value = repository.isLocationShared()
        _notificationExtensionOptions.value = SharedPreferenceUtil.getNotificationExtensionOptions(context)
        _language.value = SharedPreferenceUtil.getCachedLanguage(context)

        val externalId = OneSignal.User.externalId
        _externalUserId.value = if (externalId.isEmpty()) null else externalId
        
        refreshPushSubscription()
        loadExistingAliases()
        loadExistingTags()
        refreshEmails()
        refreshSmsNumbers()
        refreshTriggers()
        
        val onesignalId = OneSignal.User.onesignalId
        if (!onesignalId.isNullOrEmpty()) {
            fetchUserDataFromApi()
        }
    }
    
    fun fetchUserDataFromApi() {
        val requestId = ++fetchRequestSequence
        // Apps with identity verification reject unauthenticated lookups, and a logged-in
        // user there always has a JWT, so a cached token selects the signed lookup.
        val externalId = _externalUserId.value
        val jwt = if (externalId.isNullOrEmpty()) null else SharedPreferenceUtil.getCachedJwtToken(getApplication())?.takeIf { it.isNotBlank() }
        val aliasLabel: String
        val aliasValue: String

        if (externalId != null && jwt != null) {
            aliasLabel = "external_id"
            aliasValue = externalId
        } else {
            val onesignalId = OneSignal.User.onesignalId
            if (onesignalId.isNullOrEmpty()) {
                _isLoading.value = false
                return
            }
            aliasLabel = "onesignal_id"
            aliasValue = onesignalId
        }

        _isLoading.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val userData = repository.fetchUser(aliasLabel, aliasValue, jwt)
                withContext(Dispatchers.Main) {
                    if (requestId != fetchRequestSequence) {
                        // A newer fetch superseded this one; drop the stale result.
                        return@withContext
                    }
                    if (userData != null) {
                        aliasesList.clear()
                        aliasesList.addAll(userData.aliases.map { Pair(it.key, it.value) })
                        refreshAliases()

                        tagsList.clear()
                        tagsList.addAll(userData.tags.map { Pair(it.key, it.value) })
                        refreshTags()

                        emailsList.clear()
                        emailsList.addAll(userData.emails)
                        refreshEmails()

                        smsNumbersList.clear()
                        smsNumbersList.addAll(userData.smsNumbers)
                        refreshSmsNumbers()

                        if (!userData.externalId.isNullOrEmpty()) {
                            _externalUserId.value = userData.externalId
                            SharedPreferenceUtil.cacheUserExternalUserId(getApplication(), userData.externalId)
                        }

                        kotlinx.coroutines.delay(100)
                        if (requestId != fetchRequestSequence) return@withContext
                    }
                    _isLoading.value = false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DemoLog.e("Error fetching user data", e)
                withContext(Dispatchers.Main) {
                    if (requestId != fetchRequestSequence) return@withContext
                    logError("Failed to fetch user data: ${e.message}")
                    _isLoading.value = false
                }
            }
        }
    }

    private fun loadExistingAliases() {
        aliasesList.clear()
        refreshAliases()
    }

    private fun loadExistingTags() {
        val existingTags = repository.getTags()
        tagsList.clear()
        tagsList.addAll(existingTags.map { Pair(it.key, it.value) })
        refreshTags()
    }

    fun refreshPushSubscription() {
        _pushSubscriptionId.value = repository.getPushSubscriptionId()
        _pushSubscriptionToken.value = repository.getPushSubscriptionToken()
        _pushEnabled.value = repository.isPushEnabled()
        _hasNotificationPermission.value = repository.hasNotificationPermission()
        _oneSignalId.value = repository.getOneSignalId()
    }

    private fun refreshAliases() { _aliases.value = aliasesList.toList() }
    private fun refreshEmails() { _emails.value = emailsList.toList() }
    private fun refreshSmsNumbers() { _smsNumbers.value = smsNumbersList.toList() }
    private fun refreshTags() { _tags.value = tagsList.toList() }
    private fun refreshTriggers() { _triggers.value = triggersList.toList() }

    // User operations
    fun loginUser(externalUserId: String, jwtToken: String? = null) {
        _isLoading.value = true
        viewModelScope.launch(Dispatchers.IO) {
            repository.loginUser(externalUserId, jwtToken)
            withContext(Dispatchers.Main) {
                SharedPreferenceUtil.cacheUserExternalUserId(getApplication(), externalUserId)
                SharedPreferenceUtil.cacheJwtToken(getApplication(), jwtToken)
                _externalUserId.value = externalUserId
                resetLanguagePicker()
                aliasesList.clear()
                emailsList.clear()
                smsNumbersList.clear()
                triggersList.clear()
                refreshAliases()
                refreshEmails()
                refreshSmsNumbers()
                refreshTriggers()
                loadExistingTags()
                refreshPushSubscription()
                _isLoading.value = false
            }
        }
    }

    fun loginUserWithProfile(request: CompositeLoginRequest) {
        val context = getApplication<Application>()
        val externalUserId = request.externalId
        val previousExternalUserId = _externalUserId.value
        val previousJwt = SharedPreferenceUtil.getCachedJwtToken(context)

        // This login returns only after the user switch, so onUserStateChange fetches before it does.
        // Cache the new identity first so that fetch signs as the new user.
        SharedPreferenceUtil.cacheUserExternalUserId(context, externalUserId)
        SharedPreferenceUtil.cacheJwtToken(context, request.jwt)
        _externalUserId.value = externalUserId
        resetLanguagePicker()
        aliasesList.clear()
        tagsList.clear()
        emailsList.clear()
        smsNumbersList.clear()
        triggersList.clear()
        refreshAliases()
        refreshTags()
        refreshEmails()
        refreshSmsNumbers()
        refreshTriggers()
        _isLoading.value = true

        viewModelScope.launch(Dispatchers.IO) {
            val result = repository.loginUserWithProfile(request)
            withContext(Dispatchers.Main) {
                if (!result.isSuccess) {
                    DemoLog.e("Composite login failed: ${result.error}")
                    if (OneSignal.User.externalId != externalUserId) {
                        SharedPreferenceUtil.cacheUserExternalUserId(context, previousExternalUserId.orEmpty())
                        SharedPreferenceUtil.cacheJwtToken(context, previousJwt)
                        _externalUserId.value = previousExternalUserId
                    }
                }
                refreshPushSubscription()
                // Supersedes the observer's fetch, and covers a login that didn't switch users.
                fetchUserDataFromApi()
            }
        }
    }

    fun updateUserJwt(externalUserId: String, jwtToken: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.updateUserJwt(externalUserId, jwtToken)
            withContext(Dispatchers.Main) {
                SharedPreferenceUtil.cacheJwtToken(getApplication(), jwtToken)
                DemoLog.i("Updated JWT for: $externalUserId")
                fetchUserDataFromApi()
            }
        }
    }

    fun logoutUser() {
        _isLoading.value = true
        viewModelScope.launch(Dispatchers.IO) {
            repository.logoutUser()
            withContext(Dispatchers.Main) {
                SharedPreferenceUtil.cacheUserExternalUserId(getApplication(), "")
                SharedPreferenceUtil.cacheJwtToken(getApplication(), null)
                _externalUserId.value = null
                resetLanguagePicker()
                loadExistingAliases()
                loadExistingTags()
                refreshPushSubscription()
                _isLoading.value = false
                emailsList.clear()
                smsNumbersList.clear()
                triggersList.clear()
                refreshEmails()
                refreshSmsNumbers()
                refreshTriggers()
            }
        }
    }

    fun setLanguage(language: String) {
        repository.setLanguage(language)
        SharedPreferenceUtil.cacheLanguage(getApplication(), language)
        _language.value = language
        DemoLog.i("Language set to: ${language.ifEmpty { "device default" }}")
    }

    // Clears only the cached choice. setLanguage("") would send the device
    // language and overwrite the user's backend value.
    private fun resetLanguagePicker() {
        SharedPreferenceUtil.cacheLanguage(getApplication(), "")
        _language.value = ""
    }

    // Consent required
    fun setConsentRequired(required: Boolean) {
        repository.setConsentRequired(required)
        SharedPreferenceUtil.cacheConsentRequired(getApplication(), required)
        _consentRequired.value = required
        DemoLog.i(if (required) "Consent required enabled" else "Consent required disabled")
    }

    // Privacy consent
    fun setPrivacyConsent(granted: Boolean) {
        repository.setPrivacyConsent(granted)
        SharedPreferenceUtil.cacheUserPrivacyConsent(getApplication(), granted)
        _privacyConsentGiven.value = granted
        DemoLog.i(if (granted) "Consent granted" else "Consent revoked")
    }

    // Alias operations (single and batch)
    fun addAlias(label: String, id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.addAlias(label, id)
            withContext(Dispatchers.Main) {
                aliasesList.removeAll { it.first == label }
                aliasesList.add(Pair(label, id))
                refreshAliases()
                DemoLog.i("Alias added: $label")
            }
        }
    }

    fun addAliases(pairs: List<Pair<String, String>>) {
        viewModelScope.launch(Dispatchers.IO) {
            val map = pairs.associate { it.first to it.second }
            repository.addAliases(map)
            withContext(Dispatchers.Main) {
                for ((label, id) in pairs) {
                    aliasesList.removeAll { it.first == label }
                    aliasesList.add(Pair(label, id))
                }
                refreshAliases()
                DemoLog.i("${pairs.size} alias(es) added")
            }
        }
    }

    fun removeAlias(label: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.removeAlias(label)
            withContext(Dispatchers.Main) {
                aliasesList.removeAll { it.first == label }
                refreshAliases()
                DemoLog.i("Alias removed: $label")
            }
        }
    }

    fun removeSelectedAliases(labels: Collection<String>) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.removeAliases(labels)
            withContext(Dispatchers.Main) {
                aliasesList.removeAll { it.first in labels }
                refreshAliases()
                DemoLog.i("${labels.size} alias(es) removed")
            }
        }
    }

    // Email operations
    fun addEmail(email: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.addEmail(email)
            withContext(Dispatchers.Main) {
                if (!emailsList.contains(email)) {
                    emailsList.add(email)
                    refreshEmails()
                }
                DemoLog.i("Email added: $email")
            }
        }
    }

    fun removeEmail(email: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.removeEmail(email)
            withContext(Dispatchers.Main) {
                emailsList.remove(email)
                refreshEmails()
                DemoLog.i("Email removed: $email")
            }
        }
    }

    // SMS operations
    fun addSms(smsNumber: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.addSms(smsNumber)
            withContext(Dispatchers.Main) {
                if (!smsNumbersList.contains(smsNumber)) {
                    smsNumbersList.add(smsNumber)
                    refreshSmsNumbers()
                }
                DemoLog.i("SMS added: $smsNumber")
            }
        }
    }

    fun removeSms(smsNumber: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.removeSms(smsNumber)
            withContext(Dispatchers.Main) {
                smsNumbersList.remove(smsNumber)
                refreshSmsNumbers()
                DemoLog.i("SMS removed: $smsNumber")
            }
        }
    }

    // Tag operations (single and batch)
    fun addTag(key: String, value: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.addTag(key, value)
            withContext(Dispatchers.Main) {
                loadExistingTags()
                DemoLog.i("Tag added: $key")
            }
        }
    }

    fun addTags(pairs: List<Pair<String, String>>) {
        viewModelScope.launch(Dispatchers.IO) {
            val map = pairs.associate { it.first to it.second }
            repository.addTags(map)
            withContext(Dispatchers.Main) {
                loadExistingTags()
                DemoLog.i("${pairs.size} tag(s) added")
            }
        }
    }

    fun removeTag(key: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.removeTag(key)
            withContext(Dispatchers.Main) {
                loadExistingTags()
                DemoLog.i("Tag removed: $key")
            }
        }
    }

    fun removeSelectedTags(keys: Collection<String>) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.removeTags(keys)
            withContext(Dispatchers.Main) {
                loadExistingTags()
                DemoLog.i("${keys.size} tag(s) removed")
            }
        }
    }

    // Trigger operations (single and batch)
    fun addTrigger(key: String, value: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.addTrigger(key, value)
            withContext(Dispatchers.Main) {
                triggersList.removeAll { it.first == key }
                triggersList.add(Pair(key, value))
                refreshTriggers()
                DemoLog.i("Trigger added: $key")
            }
        }
    }

    fun addTriggers(pairs: List<Pair<String, String>>) {
        viewModelScope.launch(Dispatchers.IO) {
            val map = pairs.associate { it.first to it.second }
            repository.addTriggers(map)
            withContext(Dispatchers.Main) {
                for ((key, value) in pairs) {
                    triggersList.removeAll { it.first == key }
                    triggersList.add(Pair(key, value))
                }
                refreshTriggers()
                DemoLog.i("${pairs.size} trigger(s) added")
            }
        }
    }

    fun removeTrigger(key: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.removeTrigger(key)
            withContext(Dispatchers.Main) {
                triggersList.removeAll { it.first == key }
                refreshTriggers()
                DemoLog.i("Trigger removed: $key")
            }
        }
    }

    fun removeSelectedTriggers(keys: Collection<String>) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.clearTriggers(keys)
            withContext(Dispatchers.Main) {
                triggersList.removeAll { it.first in keys }
                refreshTriggers()
                DemoLog.i("${keys.size} trigger(s) removed")
            }
        }
    }

    fun clearTriggers() {
        viewModelScope.launch(Dispatchers.IO) {
            val keys = triggersList.map { it.first }
            repository.clearTriggers(keys)
            withContext(Dispatchers.Main) {
                triggersList.clear()
                refreshTriggers()
                DemoLog.i("All triggers cleared")
            }
        }
    }

    // Outcome operations
    fun sendOutcome(name: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.sendOutcome(name)
            withContext(Dispatchers.Main) { DemoLog.i("Outcome sent: $name") }
        }
    }

    fun sendUniqueOutcome(name: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.sendUniqueOutcome(name)
            withContext(Dispatchers.Main) { DemoLog.i("Unique outcome sent: $name") }
        }
    }

    fun sendOutcomeWithValue(name: String, value: Float) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.sendOutcomeWithValue(name, value)
            withContext(Dispatchers.Main) { DemoLog.i("Outcome sent: $name = $value") }
        }
    }

    // Track Event
    fun trackEvent(name: String, properties: Map<String, Any?>?) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.trackEvent(name, properties)
            withContext(Dispatchers.Main) { DemoLog.i("Event tracked: $name") }
        }
    }

    // Push subscription
    fun setPushEnabled(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.setPushEnabled(enabled)
            withContext(Dispatchers.Main) {
                _pushEnabled.value = enabled
                DemoLog.i(if (enabled) "Push enabled" else "Push disabled")
            }
        }
    }

    fun promptPush() {
        viewModelScope.launch(Dispatchers.Main) {
            OneSignal.Notifications.requestPermission(true)
            refreshPushSubscription()
        }
    }

    // Auto-prompt is fired from a LaunchedEffect that re-runs on every
    // composition (rotation/theme/font-scale). Gate it to once per VM lifetime
    // so config changes don't re-trigger the OS prompt or the SDK's settings
    // prepompt while the manual `prompt_push_button` remains the fallback.
    private var hasAutoPrompted = false
    fun autoPromptPushOnce() {
        if (hasAutoPrompted) return
        hasAutoPrompted = true
        promptPush()
    }

    // In-App Messages
    fun setInAppMessagesPaused(paused: Boolean) {
        repository.setInAppMessagesPaused(paused)
        SharedPreferenceUtil.cacheInAppMessagingPausedStatus(getApplication(), paused)
        _inAppMessagesPaused.value = paused
        DemoLog.i(if (paused) "In-app messages paused" else "In-app messages resumed")
    }

    // Location
    fun setLocationShared(shared: Boolean) {
        repository.setLocationShared(shared)
        SharedPreferenceUtil.cacheLocationSharedStatus(getApplication(), shared)
        _locationShared.value = shared
        DemoLog.i(if (shared) "Location sharing enabled" else "Location sharing disabled")
    }

    fun checkLocationShared(): Boolean {
        val shared = repository.isLocationShared()
        DemoLog.i("Location shared: $shared")
        return shared
    }

    fun promptLocation() {
        viewModelScope.launch(Dispatchers.IO) {
            repository.promptLocation()
            withContext(Dispatchers.Main) { DemoLog.i("Location permission requested") }
        }
    }

    // Send notification
    fun sendNotification(type: NotificationType) {
        logDebug("Sending notification: ${type.title}")
        viewModelScope.launch(Dispatchers.IO) {
            val success = repository.sendNotification(type)
            withContext(Dispatchers.Main) {
                if (success) {
                    DemoLog.i("Notification sent: ${type.title}")
                } else {
                    logError("Failed to send notification: ${type.title}")
                }
            }
        }
    }

    fun sendCustomNotification(title: String, body: String) {
        logDebug("Sending custom notification: $title")
        viewModelScope.launch(Dispatchers.IO) {
            val success = repository.sendCustomNotification(title, body)
            withContext(Dispatchers.Main) {
                if (success) {
                    DemoLog.i("Notification sent: $title")
                } else {
                    logError("Failed to send notification: $title")
                }
            }
        }
    }

    fun clearAllNotifications() {
        OneSignal.Notifications.clearAllNotifications()
        DemoLog.i("All notifications cleared")
    }

    // Notification service extension
    fun setNotificationExtensionOptions(options: NotificationExtensionOptions) {
        SharedPreferenceUtil.cacheNotificationExtensionOptions(getApplication(), options)
        _notificationExtensionOptions.value = options
        DemoLog.i("Notification service extension options: $options")
    }

    fun sendInAppMessage(title: String, triggerKey: String, triggerValue: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.addTrigger(triggerKey, triggerValue)
            withContext(Dispatchers.Main) {
                triggersList.removeAll { it.first == triggerKey }
                triggersList.add(Pair(triggerKey, triggerValue))
                refreshTriggers()
                DemoLog.i("Sent In-App Message: $title")
            }
        }
    }

    private fun logError(message: String) = DemoLog.e(message)
    private fun logDebug(message: String) = DemoLog.d(message)

    override fun onPushSubscriptionChange(state: PushSubscriptionChangedState) {
        val previous = state.previous
        val current = state.current
        DemoLog.show(
            "Push subscription changed: id=${previous.id.orNullText()} → ${current.id.orNullText()}, " +
                "optedIn=${previous.optedIn} → ${current.optedIn}, " +
                "token=${formatToken(previous.token)} → ${formatToken(current.token)}",
        )
        _pushSubscriptionId.postValue(state.current.id)
        _pushSubscriptionToken.postValue(state.current.token)
        _pushEnabled.postValue(state.current.optedIn)
    }

    private fun formatToken(token: String?): String =
        if (token.isNullOrEmpty()) "null" else "${token.take(8)}…"

    // The SDK reports missing ids as empty strings; the Log View format uses "null".
    private fun String?.orNullText(): String = if (isNullOrEmpty()) "null" else this

    override fun onUserJwtInvalidated(event: UserJwtInvalidatedEvent) {
        DemoLog.w("JWT invalidated: ${event.externalId}")
    }

    override fun onCleared() {
        super.onCleared()
        OneSignal.User.pushSubscription.removeObserver(this)
        OneSignal.Notifications.removePermissionObserver(this)
        OneSignal.User.removeObserver(this)
        OneSignal.removeUserJwtInvalidatedListener(this)
    }
}
