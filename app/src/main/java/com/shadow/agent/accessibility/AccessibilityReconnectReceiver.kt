package com.shadow.agent.accessibility

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * MY_PACKAGE_REPLACED receiver (v1.5.19): after Nova updates,
 * the Accessibility toggle usually stays ON but many OEMs do
 * not rebind the service. This evaluates the three health
 * checks immediately and arms the reconnect banner when the
 * service is enabled-but-not-connected, instead of Home
 * falsely showing "Active" from a cached boolean.
 *
 * Manifest-declared, not exported: ACTION_MY_PACKAGE_REPLACED
 * is a protected system broadcast delivered only to the
 * replaced package itself.
 */
class AccessibilityReconnectReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            AccessibilityHealthChecker.onPackageReplaced(context)
        }
    }
}
