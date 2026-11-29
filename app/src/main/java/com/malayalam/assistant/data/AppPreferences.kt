package com.malayalam.assistant.data

import android.app.ActivityManager
import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private val Context.dataStore by preferencesDataStore(name = "assistant_settings")

data class UserSettings(
    val isAssistantEnabled: Boolean = true,
    val safTreeUri: String = "",
    val lowRamSafeMode: Boolean = true,
    val ultraLight2GbMode: Boolean = false,
    val enableGemma4E2bOptional: Boolean = false,
    val matchThreshold: Float = 0.35f,
    val headphonesOrBluetoothOnly: Boolean = false,
    val lowBatteryReactionEnabled: Boolean = true,
    val autoAcceptBulkImports: Boolean = false,
    val watchedPackages: Set<String> = DEFAULT_WATCHED_PACKAGES,
    val hfAuthToken: String = "",
    val speechLocale: String = "ml-IN",
    val ttsVoiceRepliesEnabled: Boolean = true,
    val speakAfterDialogueClip: Boolean = false,
    // Google AI Studio (Gemini API) Brain + Expressive TTS
    val geminiApiKeyEncrypted: String = "",
    val geminiVoiceName: String = "Kore",
    // Automatic Bank & Message SMS Auto-Reaction + Always-On Keep-Alive + Continuous Live Mode + Voice Pack
    val smsAutoReactEnabled: Boolean = false,
    val alwaysOnKeepAliveEnabled: Boolean = true,
    val continuousLiveMode: Boolean = true,
    val backgroundModeActive: Boolean = false,
    val activePackId: String = VoicePack.DEFAULT_PACK_ID,
    // UPI Payment Tones, Default Message Tone Fallback & Battery/Device Alerts
    val upiPaymentTonesEnabled: Boolean = true,
    val ordinaryMessageFallbackMode: String = FALLBACK_PACK_TONE,
    val batteryLowAlertEnabled: Boolean = true,
    val batteryLowThresholdPct: Int = 20,
    val batteryCriticalAlertEnabled: Boolean = true,
    val batteryFullAlertEnabled: Boolean = true,
    val chargerAlertsEnabled: Boolean = true,
    val earphonesAlertEnabled: Boolean = true,
    val missedCallDeliveryAlertsEnabled: Boolean = true,
    val aiSpokenDeviceAlertsEnabled: Boolean = false,
    // Direct SSL IMAP Gmail Watcher (Android Go / 2 GB RAM)
    val gmailWatcherEnabled: Boolean = false,
    val gmailAddress: String = "",
    val gmailEncryptedAppPassword: String = "",
    val gmailLastSeenUid: Long = 0L,
    val gmailLastStatus: String = "Not configured"
) {
    val isMalayalamMode: Boolean
        get() = speechLocale.startsWith("ml")

    val hasGeminiApiKey: Boolean
        get() = geminiApiKeyEncrypted.isNotBlank()

    companion object {
        const val FALLBACK_PACK_TONE = "pack_tone"
        const val FALLBACK_AI_TTS = "ai_tts"
        const val FALLBACK_SILENT = "silent"

        val AVAILABLE_GEMINI_VOICES = listOf("Kore", "Puck", "Aoede", "Zephyr", "Fenrir", "Charon")

        val EXTENDED_UPI_DIALER_DELIVERY_PACKAGES = setOf(
            "com.google.android.apps.nbu.paisa.user", // Google Pay India
            "com.phonepe.app",                        // PhonePe
            "net.one97.paytm",                        // Paytm
            "in.org.npci.upiapp",                     // BHIM
            "in.amazon.mShop.android.shopping",       // Amazon / Amazon Pay
            "com.dreamplug.androidapp",               // CRED
            "money.super.payments",                   // Super.Money
            "in.swiggy.android",                      // Swiggy
            "com.application.zomato",                 // Zomato
            "com.flipkart.android",                   // Flipkart
            "com.google.android.dialer",              // Google Phone
            "com.android.server.telecom",             // System Telecom
            "com.samsung.android.incallui",           // Samsung Dialer
            "com.truecaller"                          // Truecaller
        )

        val DEFAULT_WATCHED_PACKAGES = setOf(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "com.google.android.apps.messaging",
            "com.android.mms",
            "com.samsung.android.messaging",
            "com.google.android.gm",
            "org.telegram.messenger",
            "com.instagram.android"
        ) + EXTENDED_UPI_DIALER_DELIVERY_PACKAGES
    }
}

class AppPreferences(private val context: Context) {

    private object Keys {
        val IS_ASSISTANT_ENABLED = booleanPreferencesKey("is_assistant_enabled")
        val SAF_TREE_URI = stringPreferencesKey("saf_tree_uri")
        val LOW_RAM_SAFE_MODE = booleanPreferencesKey("low_ram_safe_mode")
        val ULTRA_LIGHT_2GB_MODE = booleanPreferencesKey("ultra_light_2gb_mode")
        val ENABLE_GEMMA4_E2B = booleanPreferencesKey("enable_gemma4_e2b_optional")
        val MATCH_THRESHOLD = floatPreferencesKey("match_threshold")
        val HEADPHONES_ONLY = booleanPreferencesKey("headphones_or_bt_only")
        val LOW_BATTERY_REACTION = booleanPreferencesKey("low_battery_reaction")
        val AUTO_ACCEPT_BULK = booleanPreferencesKey("auto_accept_bulk_imports")
        val WATCHED_PACKAGES = stringSetPreferencesKey("watched_packages")
        val HF_TOKEN = stringPreferencesKey("hf_auth_token")
        val SPEECH_LOCALE = stringPreferencesKey("speech_locale")
        val TTS_REPLIES = booleanPreferencesKey("tts_voice_replies")
        val SPEAK_AFTER_CLIP = booleanPreferencesKey("speak_after_dialogue_clip")
        val GEMINI_API_KEY_ENC = stringPreferencesKey("gemini_api_key_encrypted")
        val GEMINI_VOICE_NAME = stringPreferencesKey("gemini_voice_name")
        val SMS_AUTO_REACT = booleanPreferencesKey("sms_auto_react_enabled")
        val ALWAYS_ON_KEEP_ALIVE = booleanPreferencesKey("always_on_keep_alive_enabled")
        val CONTINUOUS_LIVE_MODE = booleanPreferencesKey("continuous_live_mode")
        val BACKGROUND_MODE_ACTIVE = booleanPreferencesKey("background_mode_active")
        val ACTIVE_PACK_ID = stringPreferencesKey("active_pack_id")
        val UPI_TONES_ENABLED = booleanPreferencesKey("upi_payment_tones_enabled")
        val ORDINARY_MSG_FALLBACK = stringPreferencesKey("ordinary_message_fallback_mode")
        val BATTERY_LOW_ALERT = booleanPreferencesKey("battery_low_alert_enabled")
        val BATTERY_LOW_PCT = intPreferencesKey("battery_low_threshold_pct")
        val BATTERY_CRITICAL_ALERT = booleanPreferencesKey("battery_critical_alert_enabled")
        val BATTERY_FULL_ALERT = booleanPreferencesKey("battery_full_alert_enabled")
        val CHARGER_ALERTS = booleanPreferencesKey("charger_alerts_enabled")
        val EARPHONES_ALERT = booleanPreferencesKey("earphones_alert_enabled")
        val MISSED_DELIVERY_ALERTS = booleanPreferencesKey("missed_call_delivery_alerts_enabled")
        val AI_SPOKEN_DEVICE_ALERTS = booleanPreferencesKey("ai_spoken_device_alerts_enabled")
        val MIGRATED_V2_WATCHED_PKGS = booleanPreferencesKey("migrated_v2_watched_pkgs")
        val GMAIL_WATCHER_ENABLED = booleanPreferencesKey("gmail_watcher_enabled")
        val GMAIL_ADDRESS = stringPreferencesKey("gmail_address")
        val GMAIL_ENC_APP_PASSWORD = stringPreferencesKey("gmail_enc_app_password")
        val GMAIL_LAST_SEEN_UID = longPreferencesKey("gmail_last_seen_uid")
        val GMAIL_LAST_STATUS = stringPreferencesKey("gmail_last_status")
    }

    val defaultLowRamMode: Boolean by lazy { isDevice4GbClass(context) }
    val defaultUltraLight2Gb: Boolean by lazy { isDevice2GbClass(context) }

    private val prefScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cachedAssistantEnabled: Boolean = true

    private val _isAssistantEnabledFlow = MutableStateFlow(true)
    val isAssistantEnabledFlow: StateFlow<Boolean> = _isAssistantEnabledFlow.asStateFlow()

    /** Fast non-blocking getter for background services & BroadcastReceivers. */
    val isAssistantEnabledNow: Boolean
        get() = cachedAssistantEnabled

    val settingsFlow: Flow<UserSettings> = context.dataStore.data.map { prefs ->
        val masterOn = prefs[Keys.IS_ASSISTANT_ENABLED] ?: true
        cachedAssistantEnabled = masterOn
        _isAssistantEnabledFlow.value = masterOn
        UserSettings(
            isAssistantEnabled = masterOn,
            safTreeUri = prefs[Keys.SAF_TREE_URI] ?: "",
            lowRamSafeMode = prefs[Keys.LOW_RAM_SAFE_MODE] ?: defaultLowRamMode,
            ultraLight2GbMode = prefs[Keys.ULTRA_LIGHT_2GB_MODE] ?: defaultUltraLight2Gb,
            enableGemma4E2bOptional = prefs[Keys.ENABLE_GEMMA4_E2B] ?: false,
            matchThreshold = (prefs[Keys.MATCH_THRESHOLD] ?: 0.35f).coerceIn(0.25f, 0.90f),
            headphonesOrBluetoothOnly = prefs[Keys.HEADPHONES_ONLY] ?: false,
            lowBatteryReactionEnabled = prefs[Keys.LOW_BATTERY_REACTION] ?: true,
            autoAcceptBulkImports = prefs[Keys.AUTO_ACCEPT_BULK] ?: false,
            watchedPackages = prefs[Keys.WATCHED_PACKAGES] ?: UserSettings.DEFAULT_WATCHED_PACKAGES,
            hfAuthToken = prefs[Keys.HF_TOKEN] ?: "",
            speechLocale = prefs[Keys.SPEECH_LOCALE] ?: "ml-IN",
            ttsVoiceRepliesEnabled = prefs[Keys.TTS_REPLIES] ?: true,
            speakAfterDialogueClip = prefs[Keys.SPEAK_AFTER_CLIP] ?: false,
            geminiApiKeyEncrypted = prefs[Keys.GEMINI_API_KEY_ENC] ?: "",
            geminiVoiceName = prefs[Keys.GEMINI_VOICE_NAME] ?: "Kore",
            smsAutoReactEnabled = prefs[Keys.SMS_AUTO_REACT] ?: false,
            alwaysOnKeepAliveEnabled = prefs[Keys.ALWAYS_ON_KEEP_ALIVE] ?: true,
            continuousLiveMode = prefs[Keys.CONTINUOUS_LIVE_MODE] ?: true,
            backgroundModeActive = prefs[Keys.BACKGROUND_MODE_ACTIVE] ?: false,
            activePackId = prefs[Keys.ACTIVE_PACK_ID] ?: VoicePack.DEFAULT_PACK_ID,
            upiPaymentTonesEnabled = prefs[Keys.UPI_TONES_ENABLED] ?: true,
            ordinaryMessageFallbackMode = prefs[Keys.ORDINARY_MSG_FALLBACK] ?: UserSettings.FALLBACK_PACK_TONE,
            batteryLowAlertEnabled = prefs[Keys.BATTERY_LOW_ALERT] ?: true,
            batteryLowThresholdPct = (prefs[Keys.BATTERY_LOW_PCT] ?: 20).coerceIn(10, 30),
            batteryCriticalAlertEnabled = prefs[Keys.BATTERY_CRITICAL_ALERT] ?: true,
            batteryFullAlertEnabled = prefs[Keys.BATTERY_FULL_ALERT] ?: true,
            chargerAlertsEnabled = prefs[Keys.CHARGER_ALERTS] ?: true,
            earphonesAlertEnabled = prefs[Keys.EARPHONES_ALERT] ?: true,
            missedCallDeliveryAlertsEnabled = prefs[Keys.MISSED_DELIVERY_ALERTS] ?: true,
            aiSpokenDeviceAlertsEnabled = prefs[Keys.AI_SPOKEN_DEVICE_ALERTS] ?: false,
            gmailWatcherEnabled = prefs[Keys.GMAIL_WATCHER_ENABLED] ?: false,
            gmailAddress = prefs[Keys.GMAIL_ADDRESS] ?: "",
            gmailEncryptedAppPassword = prefs[Keys.GMAIL_ENC_APP_PASSWORD] ?: "",
            gmailLastSeenUid = prefs[Keys.GMAIL_LAST_SEEN_UID] ?: 0L,
            gmailLastStatus = prefs[Keys.GMAIL_LAST_STATUS] ?: "Not configured"
        )
    }

    init {
        // Eagerly prime cachedAssistantEnabled & one-time upgrade watched packages with new UPI/Delivery/Dialer apps
        prefScope.launch {
            runCatching {
                context.dataStore.edit { prefs ->
                    if (prefs[Keys.MIGRATED_V2_WATCHED_PKGS] != true) {
                        val existing = prefs[Keys.WATCHED_PACKAGES] ?: UserSettings.DEFAULT_WATCHED_PACKAGES
                        prefs[Keys.WATCHED_PACKAGES] = existing + UserSettings.EXTENDED_UPI_DIALER_DELIVERY_PACKAGES
                        prefs[Keys.MIGRATED_V2_WATCHED_PKGS] = true
                    }
                }
            }
            runCatching {
                context.dataStore.data.collect { prefs ->
                    val enabled = prefs[Keys.IS_ASSISTANT_ENABLED] ?: true
                    cachedAssistantEnabled = enabled
                    _isAssistantEnabledFlow.value = enabled
                }
            }
        }
    }

    suspend fun snapshot(): UserSettings = settingsFlow.first()

    fun setAssistantEnabledInstantFlag(enabled: Boolean) {
        cachedAssistantEnabled = enabled
        _isAssistantEnabledFlow.value = enabled
    }

    suspend fun setAssistantEnabled(enabled: Boolean) {
        cachedAssistantEnabled = enabled
        _isAssistantEnabledFlow.value = enabled
        context.dataStore.edit { it[Keys.IS_ASSISTANT_ENABLED] = enabled }
    }

    suspend fun saveGeminiApiKey(rawKey: String) {
        val trimmed = rawKey.trim()
        val encrypted = if (trimmed.isNotEmpty()) CredentialCipher.encrypt(trimmed) else ""
        context.dataStore.edit { it[Keys.GEMINI_API_KEY_ENC] = encrypted }
    }

    suspend fun getDecryptedGeminiApiKey(): String {
        val enc = snapshot().geminiApiKeyEncrypted
        return CredentialCipher.decrypt(enc)
    }

    suspend fun setGeminiVoiceName(voice: String) {
        context.dataStore.edit { it[Keys.GEMINI_VOICE_NAME] = voice }
    }

    suspend fun setSmsAutoReactEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.SMS_AUTO_REACT] = enabled }
    }

    suspend fun setAlwaysOnKeepAliveEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.ALWAYS_ON_KEEP_ALIVE] = enabled }
    }

    suspend fun setContinuousLiveMode(enabled: Boolean) {
        context.dataStore.edit { it[Keys.CONTINUOUS_LIVE_MODE] = enabled }
    }

    suspend fun setBackgroundModeActive(active: Boolean) {
        context.dataStore.edit {
            it[Keys.BACKGROUND_MODE_ACTIVE] = active
            if (active) it[Keys.ALWAYS_ON_KEEP_ALIVE] = true
        }
    }

    suspend fun setActivePackId(packId: String) {
        context.dataStore.edit { it[Keys.ACTIVE_PACK_ID] = packId }
    }

    suspend fun setUpiPaymentTonesEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.UPI_TONES_ENABLED] = enabled }
    }

    suspend fun setOrdinaryMessageFallbackMode(mode: String) {
        context.dataStore.edit { it[Keys.ORDINARY_MSG_FALLBACK] = mode }
    }

    suspend fun setBatteryLowAlertEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.BATTERY_LOW_ALERT] = enabled }
    }

    suspend fun setBatteryLowThresholdPct(pct: Int) {
        context.dataStore.edit { it[Keys.BATTERY_LOW_PCT] = pct.coerceIn(10, 30) }
    }

    suspend fun setBatteryCriticalAlertEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.BATTERY_CRITICAL_ALERT] = enabled }
    }

    suspend fun setBatteryFullAlertEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.BATTERY_FULL_ALERT] = enabled }
    }

    suspend fun setChargerAlertsEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.CHARGER_ALERTS] = enabled }
    }

    suspend fun setEarphonesAlertEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.EARPHONES_ALERT] = enabled }
    }

    suspend fun setMissedCallDeliveryAlertsEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.MISSED_DELIVERY_ALERTS] = enabled }
    }

    suspend fun setAiSpokenDeviceAlertsEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.AI_SPOKEN_DEVICE_ALERTS] = enabled }
    }

    suspend fun setSpeakAfterDialogueClip(enabled: Boolean) {
        context.dataStore.edit { it[Keys.SPEAK_AFTER_CLIP] = enabled }
    }

    suspend fun setSafTreeUri(uriString: String) {
        context.dataStore.edit { it[Keys.SAF_TREE_URI] = uriString }
    }

    suspend fun setLowRamSafeMode(enabled: Boolean) {
        context.dataStore.edit {
            it[Keys.LOW_RAM_SAFE_MODE] = enabled
            if (enabled) it[Keys.ENABLE_GEMMA4_E2B] = false
        }
    }

    suspend fun setUltraLight2GbMode(enabled: Boolean) {
        context.dataStore.edit {
            it[Keys.ULTRA_LIGHT_2GB_MODE] = enabled
            if (enabled) {
                it[Keys.LOW_RAM_SAFE_MODE] = true
                it[Keys.ENABLE_GEMMA4_E2B] = false
            }
        }
    }

    suspend fun setEnableGemma4E2b(enabled: Boolean) {
        context.dataStore.edit { it[Keys.ENABLE_GEMMA4_E2B] = enabled }
    }

    suspend fun setMatchThreshold(threshold: Float) {
        context.dataStore.edit { it[Keys.MATCH_THRESHOLD] = threshold.coerceIn(0.25f, 0.90f) }
    }

    suspend fun setHeadphonesOnly(enabled: Boolean) {
        context.dataStore.edit { it[Keys.HEADPHONES_ONLY] = enabled }
    }

    suspend fun setLowBatteryReaction(enabled: Boolean) {
        context.dataStore.edit { it[Keys.LOW_BATTERY_REACTION] = enabled }
    }

    suspend fun setAutoAcceptBulkImports(enabled: Boolean) {
        context.dataStore.edit { it[Keys.AUTO_ACCEPT_BULK] = enabled }
    }

    suspend fun toggleWatchedPackage(pkg: String, enabled: Boolean) {
        context.dataStore.edit { prefs ->
            val current = (prefs[Keys.WATCHED_PACKAGES] ?: UserSettings.DEFAULT_WATCHED_PACKAGES).toMutableSet()
            if (enabled) current.add(pkg) else current.remove(pkg)
            prefs[Keys.WATCHED_PACKAGES] = current
        }
    }

    suspend fun setHfToken(token: String) {
        context.dataStore.edit { it[Keys.HF_TOKEN] = token.trim() }
    }

    suspend fun setSpeechLocale(locale: String) {
        context.dataStore.edit { it[Keys.SPEECH_LOCALE] = locale }
    }

    suspend fun setTtsRepliesEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.TTS_REPLIES] = enabled }
    }

    suspend fun saveGmailCredentials(email: String, rawAppPassword: String) {
        val cleanedEmail = email.trim()
        val cleanedPass = rawAppPassword.replace(" ", "").trim()
        val encrypted = if (cleanedPass.isNotEmpty()) CredentialCipher.encrypt(cleanedPass) else ""
        context.dataStore.edit { prefs ->
            prefs[Keys.GMAIL_ADDRESS] = cleanedEmail
            if (cleanedPass.isNotEmpty()) {
                prefs[Keys.GMAIL_ENC_APP_PASSWORD] = encrypted
            }
            prefs[Keys.GMAIL_LAST_STATUS] = if (cleanedEmail.isNotEmpty()) {
                "Credentials saved for $cleanedEmail"
            } else {
                "Not configured"
            }
        }
    }

    suspend fun getDecryptedGmailAppPassword(): String {
        val enc = snapshot().gmailEncryptedAppPassword
        return CredentialCipher.decrypt(enc)
    }

    suspend fun setGmailWatcherEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.GMAIL_WATCHER_ENABLED] = enabled }
    }

    suspend fun updateGmailWatcherProgress(lastUid: Long?, status: String) {
        context.dataStore.edit { prefs ->
            if (lastUid != null && lastUid > (prefs[Keys.GMAIL_LAST_SEEN_UID] ?: 0L)) {
                prefs[Keys.GMAIL_LAST_SEEN_UID] = lastUid
            }
            prefs[Keys.GMAIL_LAST_STATUS] = status
        }
    }

    companion object {
        fun isDevice2GbClass(context: Context): Boolean {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            val totalGb = memInfo.totalMem.toDouble() / (1024.0 * 1024.0 * 1024.0)
            return totalGb < 2.5
        }

        fun isDevice4GbClass(context: Context): Boolean {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return true
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            val totalGb = memInfo.totalMem.toDouble() / (1024.0 * 1024.0 * 1024.0)
            return totalGb <= 4.5
        }

        fun isAndroidGoDevice(context: Context): Boolean {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            return am.isLowRamDevice
        }

        fun getTotalRamMb(context: Context): Long {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 2048L
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            return memInfo.totalMem / (1024L * 1024L)
        }
    }
}
