package com.nativephp.mobile.utils

import androidx.fragment.app.FragmentActivity
import org.json.JSONObject

// Record the boundary where Mobile normally forwards events to PHP and the WebView.
object NativeActionCoordinator {
    val events = mutableListOf<Pair<String, JSONObject>>()

    fun dispatchEvent(activity: FragmentActivity, event: String, payloadJson: String) {
        events.add(event to JSONObject(payloadJson))
    }
}
