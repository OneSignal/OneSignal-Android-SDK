package com.onesignal.core.internal.config

import com.onesignal.common.modeling.ModelChangedArgs

/**
 * Compares [ModelChangedArgs.path] so a nested model property with the same
 * name does not match.
 */
val ModelChangedArgs.isConsentChange: Boolean
    get() = path == ConfigModel::consentRequired.name || path == ConfigModel::consentGiven.name

fun ConfigModel.consentWaitEnded(args: ModelChangedArgs): Boolean {
    // Model changes one property per event, so the other property still holds its old value.
    val wasAwaiting =
        when (args.path) {
            ConfigModel::consentRequired.name -> args.oldValue == true && consentGiven != true
            ConfigModel::consentGiven.name -> consentRequired == true && args.oldValue != true
            else -> false
        }
    return wasAwaiting && !isAwaitingConsent
}
