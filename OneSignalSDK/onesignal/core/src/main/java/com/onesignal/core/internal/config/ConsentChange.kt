package com.onesignal.core.internal.config

import com.onesignal.common.modeling.ModelChangedArgs

/**
 * Whether this change is to one of the two privacy consent properties of the [ConfigModel].
 * Compares the path, so a nested model's property of the same name does not match.
 */
val ModelChangedArgs.isConsentChange: Boolean
    get() = path == ConfigModel::consentRequired.name || path == ConfigModel::consentGiven.name

/**
 * Whether [args] is the change that ended the wait for privacy consent, because consent was given
 * or the requirement was dropped. This is the moment to send what [ConfigModel.isAwaitingConsent] held back.
 *
 * False for a consent change that ends no wait, such as `consentGiven = true` in an app that never
 * required consent, so callers do not make a request the app did not have to wait for.
 */
fun ConfigModel.consentWaitEnded(args: ModelChangedArgs): Boolean {
    // Only one property changes at a time, so the other one's current value is also its old one.
    val wasAwaiting =
        when (args.path) {
            ConfigModel::consentRequired.name -> args.oldValue == true && consentGiven != true
            ConfigModel::consentGiven.name -> consentRequired == true && args.oldValue != true
            else -> false
        }
    return wasAwaiting && !isAwaitingConsent
}
