package com.malayalam.assistant.service

import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.malayalam.assistant.AppGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

object AudioOutputGuard {

    private val OTP_REGEX = Regex("\\b(otp|verification code|cvv|one[- ]?time password|security code|passcode|auth code)\\b", RegexOption.IGNORE_CASE)
    private val BANK_TXN_REGEX = Regex("(credited|debited|received ₹|received rs|paid ₹|paid rs|paid you|you paid|withdrawn|deposited|upi credit|upi debit|spent|salary credited|paisa ayach|sent you)", RegexOption.IGNORE_CASE)

    fun isLikelyOtp(text: String): Boolean {
        if (BANK_TXN_REGEX.containsMatchIn(text)) return false
        return OTP_REGEX.containsMatchIn(text)
    }

    fun canPlayReactionNow(context: Context, headphonesOnly: Boolean): Boolean {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (nm != null &&
            nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL &&
            nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        ) {
            return false
        }

        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false

        if (am.mode == AudioManager.MODE_IN_CALL ||
            am.mode == AudioManager.MODE_IN_COMMUNICATION ||
            am.mode == AudioManager.MODE_RINGTONE
        ) {
            return false
        }

        if (am.ringerMode != AudioManager.RINGER_MODE_NORMAL) {
            return false
        }

        if (headphonesOnly && !isHeadsetOrBluetoothConnected(am)) {
            return false
        }
        return true
    }

    fun isHeadsetOrBluetoothConnected(am: AudioManager): Boolean {
        val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return devices.any { dev ->
            when (dev.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER -> true
                else -> false
            }
        }
    }

    fun isNotificationAccessGranted(context: Context): Boolean {
        val cn = ComponentName(context, DialogueNotificationListenerService::class.java)
        val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") ?: return false
        return flat.contains(cn.flattenToString()) || flat.contains(context.packageName)
    }
}

/**
 * Background `NotificationListenerService` for UPI Payments (GPay, PhonePe, Paytm, BHIM, Amazon Pay, CRED, Super.Money),
 * WhatsApp/Telegram (including Group Activity), Messages, Gmail, Missed Calls, and Swiggy/Zomato/Flipkart/Amazon Deliveries.
 */
class DialogueNotificationListenerService : NotificationListenerService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        // Hard Master Power Gate: when OFF, do NOT read notification text, log, call AI, or play audio!
        if (!AppGraph.from(applicationContext).prefs.isAssistantEnabledNow) return

        val notification = sbn?.notification ?: return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return

        val flags = notification.flags
        if ((flags and Notification.FLAG_ONGOING_EVENT) != 0) return
        if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val (sender, body) = extractMessagingOrStandardText(notification)
        // Preserve full UTF-8 Malayalam Unicode (\u0D00-\u0D7F) + ₹ symbol without ASCII stripping
        val cleanBody = body.trim()
        if (cleanBody.isBlank()) return

        val notifKey = sbn.key ?: pkg
        val appLabel = friendlyAppLabel(pkg)
        val categoryHint = detectNotificationCategoryHint(pkg, notification, sender, cleanBody)

        serviceScope.launch {
            val graph = AppGraph.from(applicationContext)
            if (!graph.prefs.isAssistantEnabledNow) return@launch
            val settings = graph.prefs.snapshot()
            if (pkg == "com.google.android.gm" && settings.gmailWatcherEnabled) return@launch
            if (pkg in SMS_APP_PACKAGES && settings.smsAutoReactEnabled) return@launch

            val isMissedCallNotif = categoryHint == "missed_call"
            if (!isMissedCallNotif && pkg !in settings.watchedPackages) return@launch

            graph.incomingMessageReactor.reactToIncoming(
                source = appLabel,
                sourceKey = notifKey,
                sender = sender.ifBlank { appLabel },
                messageText = cleanBody,
                appPackageHint = pkg,
                detectedCategoryHint = categoryHint
            )
        }
    }

    private fun detectNotificationCategoryHint(
        pkg: String,
        notification: Notification,
        sender: String,
        body: String
    ): String? {
        val combinedLower = "$sender $body".lowercase()

        // 1. Missed Call (Android Dialer / Truecaller / Notification.CATEGORY_MISSED_CALL)
        if (notification.category == Notification.CATEGORY_MISSED_CALL ||
            (pkg in DIALER_PACKAGES && (combinedLower.contains("missed call") || combinedLower.contains("മിസ്ഡ് കോൾ"))) ||
            combinedLower.contains("missed voice call") ||
            combinedLower.contains("മിസ്ഡ് കോൾ")
        ) {
            return "missed_call"
        }

        // 2. Delivery Alerts (Swiggy, Zomato, Flipkart, Amazon)
        if (pkg in DELIVERY_PACKAGES) {
            val isDeliveryPhrase = DELIVERY_PHRASES.any { combinedLower.contains(it) }
            if (isDeliveryPhrase) return "delivery_alert"
        }

        // 3. WhatsApp / Telegram Group Activity
        if (pkg in GROUP_CHAT_PACKAGES) {
            val isGroupStatus = GROUP_ACTIVITY_PHRASES.any { combinedLower.contains(it) }
            if (isGroupStatus) return "group_left"
        }

        return null
    }

    private fun extractMessagingOrStandardText(notification: Notification): Pair<String, String> {
        // 1. Primary: NotificationCompat.MessagingStyle (WhatsApp, Messages, Telegram, etc.)
        runCatching {
            val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
            val latest = style?.messages?.lastOrNull()
            if (latest != null && !latest.text.isNullOrBlank()) {
                val senderName = latest.person?.name?.toString()?.trim()
                    ?: style.conversationTitle?.toString()?.trim()
                    .orEmpty()
                return senderName to latest.text.toString().trim()
            }
        }

        // 2. Fallback: raw EXTRA_MESSAGES Parcelable[] bundle
        val extras = notification.extras ?: return "" to ""
        runCatching {
            @Suppress("DEPRECATION")
            val rawMsgs = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            val lastBundle = rawMsgs?.lastOrNull() as? Bundle
            if (lastBundle != null) {
                val txt = lastBundle.getCharSequence("text")?.toString()?.trim().orEmpty()
                val snd = lastBundle.getCharSequence("sender")?.toString()?.trim().orEmpty()
                if (txt.isNotBlank()) return snd to txt
            }
        }

        // 3. Standard EXTRA_TITLE + EXTRA_BIG_TEXT / EXTRA_TEXT / EXTRA_SUB_TEXT (preserves group status alerts!)
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty().trim()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty().trim()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty().trim()
        val resolvedBody = bigText.ifBlank { text }.ifBlank { subText }.ifBlank { title }
        return title to resolvedBody
    }

    private fun friendlyAppLabel(pkg: String): String = when (pkg) {
        "com.whatsapp", "com.whatsapp.w4b" -> "WhatsApp"
        "com.google.android.gm" -> "Gmail"
        "com.google.android.apps.messaging", "com.android.mms", "com.samsung.android.messaging" -> "Messages"
        "org.telegram.messenger" -> "Telegram"
        "com.instagram.android" -> "Instagram"
        "com.google.android.apps.nbu.paisa.user" -> "GPay"
        "com.phonepe.app" -> "PhonePe"
        "net.one97.paytm" -> "Paytm"
        "in.org.npci.upiapp" -> "BHIM"
        "in.amazon.mShop.android.shopping" -> "Amazon Pay"
        "com.dreamplug.androidapp" -> "CRED"
        "money.super.payments" -> "Super.Money"
        "in.swiggy.android" -> "Swiggy"
        "com.application.zomato" -> "Zomato"
        "com.flipkart.android" -> "Flipkart"
        "com.google.android.dialer", "com.android.server.telecom", "com.samsung.android.incallui" -> "Phone"
        "com.truecaller" -> "Truecaller"
        else -> pkg.substringAfterLast('.')
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private val SMS_APP_PACKAGES = setOf(
            "com.google.android.apps.messaging",
            "com.android.mms",
            "com.samsung.android.messaging"
        )

        private val DIALER_PACKAGES = setOf(
            "com.google.android.dialer",
            "com.android.server.telecom",
            "com.samsung.android.incallui",
            "com.truecaller"
        )

        private val DELIVERY_PACKAGES = setOf(
            "in.swiggy.android",
            "com.application.zomato",
            "com.flipkart.android",
            "in.amazon.mShop.android.shopping"
        )

        private val GROUP_CHAT_PACKAGES = setOf(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "org.telegram.messenger"
        )

        private val DELIVERY_PHRASES = listOf(
            "arriving",
            "out for delivery",
            "delivered",
            "at your doorstep",
            "order is on the way"
        )

        private val GROUP_ACTIVITY_PHRASES = listOf(
            "left the group",
            " left",
            "removed ",
            "removed you",
            "added you",
            "changed the group",
            "deleted this message",
            "ഗ്രൂപ്പ് വിട്ടു",
            "പുറത്താക്കി"
        )
    }
}

class BatteryLowReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!AppGraph.from(context).prefs.isAssistantEnabledNow) return
        if (intent?.action != Intent.ACTION_BATTERY_LOW) return
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val graph = AppGraph.from(context)
                val settings = graph.prefs.snapshot()
                if (!settings.lowBatteryReactionEnabled && !settings.batteryLowAlertEnabled) return@launch
                graph.incomingMessageReactor.handleSystemEvent(
                    eventKey = "battery_low_20",
                    description = "System battery low warning"
                )
            } finally {
                pendingResult.finish()
            }
        }
    }
}
