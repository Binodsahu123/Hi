package com.swift.browser.extensionengine

import org.json.JSONObject
import java.util.UUID

/**
 * Browser-originated MV3 event entry point.
 *
 * This class deliberately has no MessageBus/PortListener implementation. MessageBus delivery to
 * active worker/UI contexts is owned by ExtensionMessageRouter/V8ServiceWorkerBackend. Keeping
 * those responsibilities out of this dispatcher prevents double delivery and duplicate lifecycle
 * state transitions.
 */
class ServiceWorkerEventDispatcher(
    private val wakeController: ServiceWorkerWakeController
) {
    fun dispatchRuntimeEvent(
        extensionId: String,
        eventName: String,
        payload: JSONObject = JSONObject(),
        isPrivate: Boolean = false,
        callback: ServiceWorkerWakeController.WakeCallback? = null
    ) {
        val event = QueuedServiceWorkerEvent(
            eventId = "${eventName}_${System.currentTimeMillis()}_${UUID.randomUUID()}",
            eventName = eventName,
            payload = payload
        )
        wakeController.wakeAndExecute(extensionId, event, callback = callback, isPrivate = isPrivate)
    }

    fun dispatchPortConnectEvent(
        extensionId: String,
        channelId: String,
        portName: String,
        senderId: String,
        sender: ExtensionSender? = null,
        isPrivate: Boolean = false,
        onDelivered: ((Boolean) -> Unit)? = null
    ) {
        val senderJson = sender?.toJSONObject() ?: JSONObject().apply {
            put("id", senderId)
            put("extensionId", senderId)
        }
        val eventName = if (sender?.contextType == ExtensionContextType.USER_SCRIPT) {
            "runtime.onUserScriptConnect"
        } else if (!senderId.equals(extensionId, ignoreCase = true)) {
            "runtime.onConnectExternal"
        } else {
            "runtime.onConnect"
        }
        val payload = JSONObject().apply {
            put("channelId", channelId)
            put("name", portName)
            put("sender", senderJson)
        }
        val wakeCallback = onDelivered?.let { cb ->
            object : ServiceWorkerWakeController.WakeCallback {
                override fun onWoken(extensionId: String, success: Boolean) {
                    cb(success)
                }
            }
        }
        dispatchRuntimeEvent(extensionId, eventName, payload, isPrivate = isPrivate, callback = wakeCallback)
    }

    fun dispatchPortMessageEvent(
        extensionId: String,
        channelId: String,
        message: JSONObject,
        isPrivate: Boolean = false
    ) {
        val payload = JSONObject().apply {
            put("channelId", channelId)
            put("message", message)
        }
        dispatchRuntimeEvent(extensionId, "runtime.portMessage", payload, isPrivate = isPrivate)
    }

    fun dispatchPortDisconnectEvent(
        extensionId: String,
        channelId: String,
        isPrivate: Boolean = false
    ) {
        val payload = JSONObject().apply {
            put("channelId", channelId)
        }
        dispatchRuntimeEvent(extensionId, "runtime.portDisconnect", payload, isPrivate = isPrivate)
    }

    fun dispatchAlarmEvent(extensionId: String, alarmName: String, scheduledTime: Long) {
        val payload = JSONObject().apply {
            put("name", alarmName)
            put("scheduledTime", scheduledTime)
        }
        dispatchRuntimeEvent(extensionId, "alarms.onAlarm", payload)
    }
}
