package com.malayalam.assistant.data

import kotlinx.serialization.Serializable

@Serializable
enum class SituationCategory(val id: String, val displayLabel: String) {
    GPAY_RECEIVED("gpay_received", "GPay / UPI Received"),
    GPAY_PAID("gpay_paid", "GPay / UPI Paid"),
    MONEY_REQUEST("money_request", "Money Request / Kadam"),
    MESSAGE_TONE("message_tone", "Message Tone"),
    WHATSAPP_TONE("whatsapp_tone", "WhatsApp Tone"),
    SMS_TONE("sms_tone", "SMS Tone"),
    EMAIL_TONE("email_tone", "Email Tone"),
    BATTERY_LOW_20("battery_low_20", "Battery < 20%"),
    BATTERY_CRITICAL_10("battery_critical_10", "Battery < 10%"),
    BATTERY_FULL_100("battery_full_100", "Battery 100%"),
    CHARGER_CONNECTED("charger_connected", "Charger Plugged"),
    CHARGER_DISCONNECTED("charger_disconnected", "Charger Unplugged"),
    AUDIO_DEVICE_CONNECTED("audio_device_connected", "Earphones Connected"),
    GROUP_LEFT("group_left", "Group Left / Activity"),
    MISSED_CALL("missed_call", "Missed Call"),
    DELIVERY_ALERT("delivery_alert", "Delivery Alert"),
    EXAM_FAIL("exam_fail", "Exam / Study Fail"),
    MONEY("money", "Money / Bank / Salary"),
    ALARM("alarm", "Alarm / Wake Up"),
    LOW_BATTERY("low_battery", "Low Battery"),
    ROMANCE("romance", "Romance / Crush"),
    SCOLDING("scolding", "Scolding / Roast"),
    GREETING("greeting", "Greeting / Welcome"),
    CELEBRATION("celebration", "Celebration / Win"),
    WARNING("warning", "Warning / Alert"),
    CUSTOM("custom", "Custom / General");

    companion object {
        val DEFAULT_TONE_CATEGORIES = setOf(
            "message_tone",
            "whatsapp_tone",
            "sms_tone",
            "email_tone"
        )

        /**
         * Canonical category -> accepted `pack.json` aliases so both built-in chips
         * and hand-authored Voice Pack categories match seamlessly.
         */
        val CATEGORY_ALIASES: Map<String, Set<String>> = mapOf(
            "gpay_received" to setOf("gpay_received", "money_in", "upi_received", "money_credited"),
            "gpay_paid" to setOf("gpay_paid", "money_out", "upi_paid", "money_debited"),
            "money_request" to setOf("money_request", "kadam", "payment_request"),
            "group_left" to setOf("group_left", "group_activity"),
            "missed_call" to setOf("missed_call"),
            "delivery_alert" to setOf("delivery_alert", "food_delivery", "delivery"),
            "battery_low_20" to setOf("battery_low_20", "low_battery", "battery_low"),
            "battery_critical_10" to setOf("battery_critical_10", "battery_critical"),
            "battery_full_100" to setOf("battery_full_100", "battery_full"),
            "charger_connected" to setOf("charger_connected", "charger", "power_connected"),
            "charger_disconnected" to setOf("charger_disconnected", "power_disconnected"),
            "audio_device_connected" to setOf("audio_device_connected", "headset_connected", "bluetooth_connected")
        )

        fun fromId(raw: String?): SituationCategory {
            val cleaned = raw?.trim()?.lowercase() ?: return CUSTOM
            entries.firstOrNull { it.id == cleaned }?.let { return it }
            val canonical = CATEGORY_ALIASES.entries.firstOrNull { cleaned in it.value }?.key
            return if (canonical != null) entries.firstOrNull { it.id == canonical } ?: CUSTOM else CUSTOM
        }

        /** Preserves ANY non-blank category ID from `pack.json` without collapsing unknown aliases to `custom`. */
        fun normalizeId(raw: String?): String {
            val cleaned = raw?.trim()?.lowercase().orEmpty()
            return cleaned.ifBlank { CUSTOM.id }
        }

        fun matchesCategoryOrAlias(entryCategory: String, targetCanonical: String): Boolean {
            val cleanEntry = entryCategory.trim().lowercase()
            val cleanTarget = targetCanonical.trim().lowercase()
            if (cleanEntry == cleanTarget) return true
            val aliases = CATEGORY_ALIASES[cleanTarget] ?: return false
            return cleanEntry in aliases
        }
    }
}

@Serializable
data class DialogueEntry(
    val id: String = "",
    val fileName: String = "",
    val safUriString: String = "",
    val title: String = "",
    val heardText: String = "",
    val category: String = SituationCategory.CUSTOM.id,
    val situations: List<String> = emptyList(),
    val recommendedApps: List<String> = emptyList(),
    val scope: String = "specific", // "specific" | "broad"
    val durationMs: Long = 0L,
    val addedAtEpochMs: Long = System.currentTimeMillis()
) {
    val isDefaultNotificationTone: Boolean
        get() = category.trim().lowercase() in SituationCategory.DEFAULT_TONE_CATEGORIES

    fun compositeSearchDocument(): String {
        val catLabel = SituationCategory.fromId(category).displayLabel
        return buildString {
            append(title).append(". ")
            if (heardText.isNotBlank()) append(heardText).append(". ")
            append("Category: ").append(catLabel).append(" (").append(category).append("). ")
            if (situations.isNotEmpty()) {
                append("Situations: ").append(situations.joinToString(", "))
            }
        }.trim()
    }
}

@Serializable
data class DialogueVaultFile(
    val version: Int = 1,
    val updatedAtEpochMs: Long = System.currentTimeMillis(),
    val dialogues: List<DialogueEntry> = emptyList()
)

@Serializable
data class EmbeddingsCacheFile(
    val modelTag: String = "embeddinggemma-2-text-270m",
    val vectors: Map<String, List<Float>> = emptyMap()
)

@Serializable
data class GemmaClassificationJson(
    val title: String = "",
    val heardText: String = "",
    val category: String = "custom",
    val situations: List<String> = emptyList(),
    val recommendedApps: List<String> = emptyList()
)

data class MatchCandidate(
    val entry: DialogueEntry,
    val score: Float,
    val usedNeuralEmbedding: Boolean
)
