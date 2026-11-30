package com.onesignal.user.internal.operations

import com.onesignal.OneSignalUserProfile
import com.onesignal.common.IDManager
import com.onesignal.common.putMap
import com.onesignal.core.internal.operations.GroupComparisonType
import com.onesignal.core.internal.operations.Operation
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.user.internal.backend.IdentityConstants
import com.onesignal.user.internal.operations.impl.executors.LoginUserOperationExecutor
import org.json.JSONException
import org.json.JSONObject

/**
 * An [Operation] to login the user with the [externalId] provided.  Logging in a user will do the
 * following:
 *
 * 1. Attempt to give the user identified by [existingOnesignalId] an alias of [externalId]. If
 *    this succeeds the existing user becomes
 */
class LoginUserOperation() : Operation(LoginUserOperationExecutor.LOGIN_USER) {
    /**
     * The application ID the user will exist/be logged in under.
     */
    var appId: String
        get() = getStringProperty(::appId.name)
        private set(value) {
            setStringProperty(::appId.name, value)
        }

    /**
     * The local OneSignal ID this user was initially logged in under. The user models with this ID
     * will have its ID updated with the backend-generated ID post-create.
     */
    var onesignalId: String
        get() = getStringProperty(::onesignalId.name)
        private set(value) {
            setStringProperty(::onesignalId.name, value)
        }

    /**
     * The user ID of an existing user the [externalId] will be attempted to be associated to first.
     * When null (or non-null but unsuccessful), a new user will be upserted. This ID *may* be locally generated
     * and can be checked via [IDManager.isLocalId] to ensure correct processing.
     */
    var existingOnesignalId: String?
        get() = getOptStringProperty(::existingOnesignalId.name)
        internal set(value) { // `internal` so OperationRepo can merge during de-dupe
            setOptStringProperty(::existingOnesignalId.name, value)
        }

    internal var email: String?
        get() = getOptStringProperty(PROFILE_EMAIL)
        set(value) {
            setOptStringProperty(PROFILE_EMAIL, value)
        }

    internal var sms: String?
        get() = getOptStringProperty(PROFILE_SMS)
        set(value) {
            setOptStringProperty(PROFILE_SMS, value)
        }

    internal var emailEnabled: Boolean?
        get() = getOptBooleanProperty(PROFILE_EMAIL_ENABLED)
        set(value) {
            setOptBooleanProperty(PROFILE_EMAIL_ENABLED, value)
        }

    internal var smsEnabled: Boolean?
        get() = getOptBooleanProperty(PROFILE_SMS_ENABLED)
        set(value) {
            setOptBooleanProperty(PROFILE_SMS_ENABLED, value)
        }

    internal var tags: Map<String, String>
        get() = decodeMap(getOptStringProperty(PROFILE_TAGS))
        set(value) {
            setOptStringProperty(PROFILE_TAGS, encodeMap(value))
        }

    internal var aliases: Map<String, String>
        get() = decodeMap(getOptStringProperty(PROFILE_ALIASES))
        set(value) {
            setOptStringProperty(PROFILE_ALIASES, encodeMap(value))
        }

    /** True when this op was built from the composite login overload. Survives a retry. */
    internal var profileLogin: Boolean
        get() = getOptBooleanProperty(PROFILE_LOGIN) == true
        set(value) {
            setOptBooleanProperty(PROFILE_LOGIN, value)
        }

    override val createComparisonKey: String get() = "$appId.User.$onesignalId"
    override val modifyComparisonKey: String = ""
    override val groupComparisonType: GroupComparisonType = GroupComparisonType.CREATE
    override val canStartExecute: Boolean get() = existingOnesignalId == null || !IDManager.isLocalId(existingOnesignalId!!)
    override val applyToRecordId: String get() = existingOnesignalId ?: onesignalId

    constructor(
        appId: String,
        onesignalId: String,
        externalId: String?,
        existingOneSignalId: String? = null,
        profile: OneSignalUserProfile? = null,
    ) : this() {
        this.appId = appId
        this.onesignalId = onesignalId
        this.externalId = externalId
        this.existingOnesignalId = existingOneSignalId
        profileLogin = profile != null
        if (profile != null) {
            this.email = profile.email?.takeIf { it.isNotBlank() }
            this.sms = profile.sms?.takeIf { it.isNotBlank() }
            this.emailEnabled = profile.emailEnabled
            this.smsEnabled = profile.smsEnabled
            this.tags = profile.tags
            this.aliases = profile.aliases
        }
    }

    internal fun hasProfileFields(): Boolean =
        !email.isNullOrBlank() || !sms.isNullOrBlank() || tags.isNotEmpty() || aliases.isNotEmpty()

    /**
     * A status belongs to the address it was stated for. Keeping it across a change would
     * apply an opt-out the caller never asked for on the new address.
     */
    private fun mergedStatus(
        sameAddress: Boolean,
        current: Boolean?,
        incoming: Boolean?,
    ): Boolean? = if (sameAddress) incoming ?: current else incoming

    internal fun mergeProfileFrom(other: LoginUserOperation) {
        if (!other.email.isNullOrBlank()) {
            emailEnabled = mergedStatus(sameSubscriptionAddress(other.email, email, isEmail = true), emailEnabled, other.emailEnabled)
            email = other.email
        }
        if (!other.sms.isNullOrBlank()) {
            smsEnabled = mergedStatus(sameSubscriptionAddress(other.sms, sms, isEmail = false), smsEnabled, other.smsEnabled)
            sms = other.sms
        }
        if (other.tags.isNotEmpty()) tags = tags + other.tags
        if (other.aliases.isNotEmpty()) aliases = aliases + other.aliases
        if (other.profileLogin) profileLogin = true
    }

    override fun toString(): String {
        val json = toJSON()
        if (!email.isNullOrBlank()) json.put(PROFILE_EMAIL, "<set>")
        if (!sms.isNullOrBlank()) json.put(PROFILE_SMS, "<set>")
        if (tags.isNotEmpty()) json.put(PROFILE_TAGS, tags.size)
        if (aliases.isNotEmpty()) json.put(PROFILE_ALIASES, aliases.size)
        return json.toString()
    }

    override fun translateIds(map: Map<String, String>) {
        if (map.containsKey(existingOnesignalId)) {
            existingOnesignalId = map[existingOnesignalId]!!
        }
    }
}

/** Mailboxes are case-insensitive, phone numbers are not. One rule so every caller dedupes alike. */
internal fun sameSubscriptionAddress(
    left: String?,
    right: String?,
    isEmail: Boolean,
): Boolean = if (isEmail) left.equals(right, ignoreCase = true) else left == right

internal fun reservedLoginAliasLabel(label: String): Boolean =
    label.isBlank() || label == IdentityConstants.ONESIGNAL_ID || label == IdentityConstants.EXTERNAL_ID

private const val PROFILE_EMAIL = "profileEmail"
private const val PROFILE_EMAIL_ENABLED = "profileEmailEnabled"
private const val PROFILE_SMS = "profileSms"
private const val PROFILE_SMS_ENABLED = "profileSmsEnabled"
private const val PROFILE_TAGS = "profileTags"
private const val PROFILE_ALIASES = "profileAliases"
private const val PROFILE_LOGIN = "profileLogin"

internal const val LOGIN_WITH_PROFILE_METHOD = "login_with_profile"

private fun encodeMap(map: Map<String, String>): String? {
    if (map.isEmpty()) return null
    return JSONObject().putMap(map).toString()
}

private fun decodeMap(json: String?): Map<String, String> {
    if (json.isNullOrEmpty()) return emptyMap()
    return try {
        val obj = JSONObject(json)
        val result = mutableMapOf<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            result[key] = obj.optString(key)
        }
        result
    } catch (e: JSONException) {
        Logging.warn("LoginUserOperation: ignoring malformed profile map", e)
        emptyMap()
    }
}
