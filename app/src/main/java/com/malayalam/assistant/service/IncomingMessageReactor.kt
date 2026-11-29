package com.malayalam.assistant.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.provider.Telephony
import com.malayalam.assistant.AppGraph
import com.malayalam.assistant.ai.EmbeddingMatcherEngine
import com.malayalam.assistant.ai.GeminiBrainClient
import com.malayalam.assistant.audio.TriggerDeduplicator
import com.malayalam.assistant.data.DialogueEntry
import com.malayalam.assistant.data.SituationCategory
import com.malayalam.assistant.data.UserSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LiveNotificationLogEntry(
    val id: Long = System.nanoTime(),
    val timeLabel: String,
    val sourceApp: String,
    val sender: String,
    val messagePreview: String,
    val actionTaken: String
)

data class ReactionOutcome(
    val actionTaken: String,
    val understoodMeaning: String = "",
    val matchedDialogue: DialogueEntry? = null,
    val replyMalayalam: String = "",
    val latencyMs: Long = 0L,
    val apiStatus: String = "Local Fast-Path"
)

private data class FastCategoryDetection(
    val canonicalCategory: String,
    val semanticCooldownGroup: String? = null,
    val label: String
)

/**
 * Unified 4-Level Incoming Message, UPI Payment, Notification Tone & System Event Reactor:
 *  - Strictly gated at line 1 by `isAssistantEnabledNow` (Master ON/OFF switch).
 *  - **Priority 1 (< 150 ms, Zero Cloud):** UPI Payment Tone Engine (`gpay_received`, `gpay_paid`, `money_request`
 *    with 15s cross-source `money_in`/`money_out` deduplication), Group Activity (`group_left`),
 *    Missed Calls (`missed_call`), Delivery (`delivery_alert`), and Exact Literal Phrase matches.
 *  - **Priority 2 (Cross-Lingual AI):** `GeminiBrainClient.analyzeNotificationFast()` for custom Malayalam,
 *    Manglish, slang, and English situational dialogues.
 *  - **Priority 3 (Default Pack Notification Tones):** `whatsapp_tone`, `sms_tone`, `email_tone`, `message_tone`
 *    for ordinary messages when no situational dialogue matched.
 *  - **Priority 4 (Ordinary Message Policy):** Play Pack Tone vs Speak AI Malayalam Reply (TTS) vs Stay Silent.
 */
class IncomingMessageReactor(private val context: Context) {

    private val _liveMonitorLogs = MutableStateFlow<List<LiveNotificationLogEntry>>(emptyList())
    val liveMonitorLogs: StateFlow<List<LiveNotificationLogEntry>> = _liveMonitorLogs.asStateFlow()

    private fun recordMonitorLog(
        sourceApp: String,
        sender: String,
        message: String,
        actionTaken: String
    ) {
        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val entry = LiveNotificationLogEntry(
            timeLabel = timeStr,
            sourceApp = sourceApp,
            sender = sender.ifBlank { sourceApp },
            messagePreview = message.take(80),
            actionTaken = actionTaken
        )
        _liveMonitorLogs.value = (listOf(entry) + _liveMonitorLogs.value).take(10)
    }

    suspend fun reactToIncoming(
        source: String,
        sourceKey: String,
        sender: String,
        messageText: String,
        appPackageHint: String? = null,
        detectedCategoryHint: String? = null,
        bypassCooldownAndGuards: Boolean = false
    ): String? = reactToIncomingDetailed(
        source = source,
        sourceKey = sourceKey,
        sender = sender,
        messageText = messageText,
        appPackageHint = appPackageHint,
        detectedCategoryHint = detectedCategoryHint,
        bypassCooldownAndGuards = bypassCooldownAndGuards
    )?.actionTaken

    suspend fun reactToIncomingDetailed(
        source: String,
        sourceKey: String,
        sender: String,
        messageText: String,
        appPackageHint: String? = null,
        detectedCategoryHint: String? = null,
        bypassCooldownAndGuards: Boolean = false
    ): ReactionOutcome? = withContext(Dispatchers.IO) {
        // Hard Master Power Gate: zero background reactions, clips, or TTS can ever fire while OFF
        if (!AppGraph.from(context).prefs.isAssistantEnabledNow) return@withContext null

        val t0 = System.currentTimeMillis()
        val cleanMsg = messageText.replace(Regex("\\s+"), " ").trim()
        if (cleanMsg.isBlank()) return@withContext null

        if (!bypassCooldownAndGuards && AudioOutputGuard.isLikelyOtp(cleanMsg)) {
            val msg = "Skipped (OTP / Code)"
            recordMonitorLog(source, sender, cleanMsg, msg)
            return@withContext ReactionOutcome(actionTaken = msg, latencyMs = System.currentTimeMillis() - t0, apiStatus = "Guard")
        }

        val graph = AppGraph.from(context)
        val settings = graph.prefs.snapshot()

        if (!bypassCooldownAndGuards && !AudioOutputGuard.canPlayReactionNow(context, settings.headphonesOrBluetoothOnly)) {
            val msg = "Skipped (DND / Silent / Call / Headphones)"
            recordMonitorLog(source, sender, cleanMsg, msg)
            return@withContext ReactionOutcome(actionTaken = msg, latencyMs = System.currentTimeMillis() - t0, apiStatus = "Guard")
        }

        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = runCatching {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MalayalamAssistant::InstantReaction")
                ?.apply { acquire(10_000L) }
        }.getOrNull()

        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val wifiLock = runCatching {
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wm?.createWifiLock(mode, "MalayalamAssistant::FastWifi")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()

        try {
            val activePack = graph.voicePackRepository.getActivePackMeta()
            val vaultEntries = graph.voicePackRepository.activeDialogues.value
            val playableEntries = vaultEntries.filter { graph.voicePackRepository.hasPlayableAudio(it) }
            // Situational dialogues exclude generic default notification tones so AI only evaluates real situational clips
            val situationalPlayable = playableEntries.filterNot { it.isDefaultNotificationTone }

            // =========================================================================
            // PRIORITY 1: SPECIFIC EVENT LOCAL FAST-PATH (< 150 ms, ZERO CLOUD DELAY)
            // =========================================================================
            val fastCategory = classifyInstantEventCategory(
                sender = sender,
                message = cleanMsg,
                appPackageHint = appPackageHint,
                detectedCategoryHint = detectedCategoryHint,
                settings = settings
            )

            if (fastCategory != null) {
                // Critical 15-second Cross-Source Double-Play Guard for money_in / money_out (GPay + Bank SMS!)
                if (!bypassCooldownAndGuards && fastCategory.semanticCooldownGroup != null) {
                    if (!TriggerDeduplicator.shouldAllowSemanticGroup(fastCategory.semanticCooldownGroup, 15_000L)) {
                        val skipNote = "Skipped (15s Cross-Source ${fastCategory.semanticCooldownGroup} Dedupe)"
                        recordMonitorLog(source, sender, cleanMsg, skipNote)
                        return@withContext ReactionOutcome(
                            actionTaken = skipNote,
                            understoodMeaning = fastCategory.label,
                            latencyMs = System.currentTimeMillis() - t0,
                            apiStatus = "Cross-Source Guard"
                        )
                    }
                }

                val categoryClip = findClipByCategoryOrAlias(playableEntries, fastCategory.canonicalCategory)
                if (categoryClip != null) {
                    if (bypassCooldownAndGuards ||
                        fastCategory.semanticCooldownGroup != null ||
                        TriggerDeduplicator.shouldAllowAutoTrigger(sourceKey, cleanMsg, categoryClip.id)
                    ) {
                        val played = graph.audioPlayer.playEntry(categoryClip)
                        if (played) {
                            val elapsed = System.currentTimeMillis() - t0
                            val note = "⚡ ${fastCategory.canonicalCategory} (${elapsed}ms) '${categoryClip.title}'"
                            recordMonitorLog(source, sender, cleanMsg, note)
                            return@withContext ReactionOutcome(
                                actionTaken = note,
                                understoodMeaning = fastCategory.label,
                                matchedDialogue = categoryClip,
                                latencyMs = elapsed,
                                apiStatus = "Tier-1 Category Fast-Path (0ms network)"
                            )
                        }
                    }
                }
            }

            // Exact literal phrase fast-path on situational dialogues
            val exactHit = findExactLiteralPhraseMatch(
                message = cleanMsg,
                playableEntries = situationalPlayable
            )
            if (exactHit != null) {
                if (!bypassCooldownAndGuards &&
                    !TriggerDeduplicator.shouldAllowAutoTrigger(sourceKey, cleanMsg, exactHit.id)
                ) {
                    recordMonitorLog(source, sender, cleanMsg, "Skipped (60s Cooldown)")
                    return@withContext null
                }
                val played = graph.audioPlayer.playEntry(exactHit)
                if (played) {
                    val elapsed = System.currentTimeMillis() - t0
                    val note = "⚡ Instant (${elapsed}ms) '${exactHit.title}' (${activePack.packName})"
                    recordMonitorLog(source, sender, cleanMsg, note)
                    return@withContext ReactionOutcome(
                        actionTaken = note,
                        understoodMeaning = "Exact literal rule match: ${exactHit.title}",
                        matchedDialogue = exactHit,
                        latencyMs = elapsed,
                        apiStatus = "Tier-1 Exact Match (0ms network)"
                    )
                }
            }

            // =========================================================================
            // PRIORITY 2: AI SEMANTIC DIALOGUE MATCH (GeminiBrainClient.analyzeNotificationFast)
            // =========================================================================
            val apiKey = graph.prefs.getDecryptedGeminiApiKey()
            var aiReplyFallback = ""
            var aiTtsStyle = "cheerful and friendly"
            var aiUnderstood = fastCategory?.label.orEmpty()
            var aiStatusLabel = if (apiKey.isBlank()) "Offline (No API Key)" else "Ready"

            // Skip cloud call if this is a trivial 1-word chat ("ok", "hi", "hmm", "k") AND a pack message tone is ready!
            val defaultToneCandidate = findDefaultPackTone(playableEntries, source, appPackageHint)
            val isTrivialOrdinaryChat = isTrivialShortChat(cleanMsg) &&
                fastCategory == null &&
                defaultToneCandidate != null &&
                settings.ordinaryMessageFallbackMode == UserSettings.FALLBACK_PACK_TONE

            if (apiKey.isNotBlank() && !isTrivialOrdinaryChat) {
                val summaries = GeminiBrainClient.toVaultSummaries(situationalPlayable) { true }
                val aiDecision = graph.geminiBrainClient.analyzeNotificationFast(
                    apiKey = apiKey,
                    sender = sender.ifBlank { source },
                    messageText = cleanMsg,
                    vaultDialogues = summaries,
                    packPersonaInstruction = activePack.personaInstruction,
                    sourceLabel = source
                )
                aiStatusLabel = graph.geminiBrainClient.lastDebugStatus.value

                if (aiDecision != null) {
                    aiUnderstood = aiDecision.understoodMeaning
                    aiReplyFallback = aiDecision.replyMalayalam
                    aiTtsStyle = aiDecision.ttsStyle

                    if (!aiDecision.shouldReact) {
                        val elapsed = System.currentTimeMillis() - t0
                        val note = "Skipped (Spam / Promo)"
                        recordMonitorLog(source, sender, cleanMsg, note)
                        return@withContext ReactionOutcome(
                            actionTaken = note,
                            understoodMeaning = aiUnderstood,
                            latencyMs = elapsed,
                            apiStatus = aiStatusLabel
                        )
                    }

                    val targetId = aiDecision.resolvedDialogueId
                    val targetDialogue = targetId?.let { id ->
                        situationalPlayable.firstOrNull { it.id == id }
                    }

                    if (targetDialogue != null) {
                        if (!bypassCooldownAndGuards &&
                            !TriggerDeduplicator.shouldAllowAutoTrigger(sourceKey, cleanMsg, targetDialogue.id)
                        ) {
                            recordMonitorLog(source, sender, cleanMsg, "Skipped (60s Cooldown)")
                            return@withContext null
                        }
                        val played = graph.audioPlayer.playEntry(targetDialogue)
                        if (played) {
                            val elapsed = System.currentTimeMillis() - t0
                            val note = "🔊 AI (${elapsed}ms) '${targetDialogue.title}' (${activePack.packName})"
                            recordMonitorLog(source, sender, cleanMsg, note)
                            return@withContext ReactionOutcome(
                                actionTaken = note,
                                understoodMeaning = aiUnderstood,
                                matchedDialogue = targetDialogue,
                                replyMalayalam = aiReplyFallback,
                                latencyMs = elapsed,
                                apiStatus = aiStatusLabel
                            )
                        }
                    }
                }
            } else if (apiKey.isBlank()) {
                // Offline situational matcher when no Gemini API key is configured
                val threshold = settings.matchThreshold.coerceAtLeast(EmbeddingMatcherEngine.MIN_SAFE_THRESHOLD)
                val winner = graph.embeddingMatcher.rankDialogues(
                    rawQuery = "$sender $cleanMsg",
                    appPackageHint = appPackageHint,
                    requirePlayableAudio = true,
                    overrideDialogues = situationalPlayable,
                    topK = 1
                ).firstOrNull()

                if (winner != null && winner.score >= threshold) {
                    if (bypassCooldownAndGuards ||
                        TriggerDeduplicator.shouldAllowAutoTrigger(sourceKey, cleanMsg, winner.entry.id)
                    ) {
                        val played = graph.audioPlayer.playEntry(winner.entry)
                        if (played) {
                            val elapsed = System.currentTimeMillis() - t0
                            val note = "🔊 Offline (${elapsed}ms) '${winner.entry.title}'"
                            recordMonitorLog(source, sender, cleanMsg, note)
                            return@withContext ReactionOutcome(
                                actionTaken = note,
                                understoodMeaning = "Offline situational match (${String.format("%.2f", winner.score)})",
                                matchedDialogue = winner.entry,
                                latencyMs = elapsed,
                                apiStatus = aiStatusLabel
                            )
                        }
                    }
                }
            }

            // =========================================================================
            // PRIORITY 3: DEFAULT PACK NOTIFICATION TONE FALLBACK (INSTANT LOCAL AUDIO)
            // =========================================================================
            val fallbackMode = settings.ordinaryMessageFallbackMode
            if (fallbackMode == UserSettings.FALLBACK_PACK_TONE && defaultToneCandidate != null) {
                if (bypassCooldownAndGuards || TriggerDeduplicator.shouldAllowDefaultTone(sourceKey, cleanMsg)) {
                    val playedTone = graph.audioPlayer.playEntry(defaultToneCandidate)
                    if (playedTone) {
                        val elapsed = System.currentTimeMillis() - t0
                        val note = "🔔 Tone (${elapsed}ms) '${defaultToneCandidate.title}' (${defaultToneCandidate.category})"
                        recordMonitorLog(source, sender, cleanMsg, note)
                        return@withContext ReactionOutcome(
                            actionTaken = note,
                            understoodMeaning = aiUnderstood.ifBlank { "Ordinary message -> Pack Notification Tone" },
                            matchedDialogue = defaultToneCandidate,
                            latencyMs = elapsed,
                            apiStatus = if (isTrivialOrdinaryChat) "Instant Tone Fast-Path" else aiStatusLabel
                        )
                    }
                }
            }

            // =========================================================================
            // PRIORITY 4: ORDINARY MESSAGE POLICY (AI TTS vs STAY SILENT)
            // =========================================================================
            if (fallbackMode == UserSettings.FALLBACK_SILENT) {
                val elapsed = System.currentTimeMillis() - t0
                val note = "Silent (Ordinary message)"
                recordMonitorLog(source, sender, cleanMsg, note)
                return@withContext ReactionOutcome(
                    actionTaken = note,
                    understoodMeaning = aiUnderstood.ifBlank { "Ordinary message (Stay Silent mode)" },
                    latencyMs = elapsed,
                    apiStatus = aiStatusLabel
                )
            }

            // Speak AI Malayalam Reply if FALLBACK_AI_TTS is selected, OR if FALLBACK_PACK_TONE has no tone clip in pack
            if (apiKey.isNotBlank() && aiReplyFallback.isNotBlank()) {
                if (bypassCooldownAndGuards ||
                    TriggerDeduplicator.shouldAllowAutoTrigger(sourceKey, cleanMsg, "gemini_tts_$source")
                ) {
                    val elapsed = System.currentTimeMillis() - t0
                    val note = "🗣️ (${elapsed}ms) ${aiReplyFallback.take(55)}"
                    recordMonitorLog(source, sender, cleanMsg, note)
                    graph.audioPlayer.speakNaturalReply(
                        text = aiReplyFallback,
                        apiKey = apiKey,
                        ttsClient = graph.geminiTtsClient,
                        voiceName = activePack.ttsVoice.ifBlank { settings.geminiVoiceName },
                        ttsStyle = aiTtsStyle,
                        preferMalayalam = settings.isMalayalamMode
                    )
                    return@withContext ReactionOutcome(
                        actionTaken = note,
                        understoodMeaning = aiUnderstood,
                        replyMalayalam = aiReplyFallback,
                        latencyMs = elapsed,
                        apiStatus = aiStatusLabel
                    )
                }
            }

            val elapsed = System.currentTimeMillis() - t0
            val missMsg = "No matching clip ($aiStatusLabel)"
            recordMonitorLog(source, sender, cleanMsg, missMsg)
            ReactionOutcome(
                actionTaken = missMsg,
                understoodMeaning = aiUnderstood.ifBlank { "No match found" },
                latencyMs = elapsed,
                apiStatus = aiStatusLabel
            )
        } finally {
            runCatching { if (wifiLock?.isHeld == true) wifiLock.release() }
            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
        }
    }

    /**
     * Handles Battery (`battery_low_20`, `battery_critical_10`, `battery_full_100`), Charger
     * (`charger_connected`, `charger_disconnected`), and Earphone (`audio_device_connected`) events:
     *  - Matches active Voice Pack's `category` locally first (< 150 ms).
     *  - Falls back to Gemini TTS ONLY if no clip is linked AND `aiSpokenDeviceAlertsEnabled` is true.
     */
    suspend fun handleSystemEvent(
        eventKey: String,
        description: String,
        bypassGuards: Boolean = false
    ): String? = withContext(Dispatchers.IO) {
        if (!AppGraph.from(context).prefs.isAssistantEnabledNow) return@withContext null

        val t0 = System.currentTimeMillis()
        val graph = AppGraph.from(context)
        val settings = graph.prefs.snapshot()

        if (!bypassGuards && !AudioOutputGuard.canPlayReactionNow(context, settings.headphonesOrBluetoothOnly)) {
            val skip = "Skipped Device Alert (DND / Silent / Call)"
            recordMonitorLog("Device", eventKey, description, skip)
            return@withContext null
        }

        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = runCatching {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MalayalamAssistant::DeviceEvent")
                ?.apply { acquire(8_000L) }
        }.getOrNull()

        try {
            val activePack = graph.voicePackRepository.getActivePackMeta()
            val playableEntries = graph.voicePackRepository.activeDialogues.value
                .filter { graph.voicePackRepository.hasPlayableAudio(it) }

            // 1. Instant local category match (< 150 ms)
            val matchedClip = findClipByCategoryOrAlias(playableEntries, eventKey)
            if (matchedClip != null) {
                val played = graph.audioPlayer.playEntry(matchedClip)
                if (played) {
                    val elapsed = System.currentTimeMillis() - t0
                    val note = "⚡ $eventKey (${elapsed}ms) '${matchedClip.title}' (${activePack.packName})"
                    recordMonitorLog("Device", eventKey, description, note)
                    return@withContext note
                }
            }

            // 2. Optional AI spoken device alert ONLY when enabled and no clip is linked
            val apiKey = graph.prefs.getDecryptedGeminiApiKey()
            if (settings.aiSpokenDeviceAlertsEnabled && apiKey.isNotBlank()) {
                val ai = graph.geminiBrainClient.analyzeNotificationFast(
                    apiKey = apiKey,
                    sender = "Android System",
                    messageText = "$eventKey: $description",
                    vaultDialogues = emptyList(),
                    packPersonaInstruction = activePack.personaInstruction,
                    sourceLabel = "Device Event"
                )
                if (ai != null && ai.replyMalayalam.isNotBlank()) {
                    val elapsed = System.currentTimeMillis() - t0
                    val note = "🗣️ $eventKey (${elapsed}ms) ${ai.replyMalayalam.take(50)}"
                    recordMonitorLog("Device", eventKey, description, note)
                    graph.audioPlayer.speakNaturalReply(
                        text = ai.replyMalayalam,
                        apiKey = apiKey,
                        ttsClient = graph.geminiTtsClient,
                        voiceName = activePack.ttsVoice.ifBlank { settings.geminiVoiceName },
                        ttsStyle = ai.ttsStyle,
                        preferMalayalam = settings.isMalayalamMode
                    )
                    return@withContext note
                }
            }

            val noClipMsg = "No '$eventKey' clip in '${activePack.packName}'"
            recordMonitorLog("Device", eventKey, description, noClipMsg)
            if (bypassGuards) noClipMsg else null
        } finally {
            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
        }
    }

    /**
     * Classifies incoming payment notifications, bank SMS, group activity, missed calls, and deliveries
     * locally in < 5 ms with zero network latency!
     */
    private fun classifyInstantEventCategory(
        sender: String,
        message: String,
        appPackageHint: String?,
        detectedCategoryHint: String?,
        settings: UserSettings
    ): FastCategoryDetection? {
        val combined = "$sender $message".lowercase(Locale.ROOT)
        val msgLower = message.lowercase(Locale.ROOT)
        val isPaymentApp = appPackageHint in UPI_PAYMENT_PACKAGES
        val looksLikeBankOrMoney = isPaymentApp ||
            combined.contains("₹") ||
            combined.contains("rs.") ||
            combined.contains("rs ") ||
            combined.contains("inr") ||
            combined.contains("upi") ||
            combined.contains("a/c") ||
            combined.contains("acct") ||
            combined.contains("bank") ||
            combined.contains("gpay") ||
            combined.contains("phonepe") ||
            combined.contains("paytm")

        // 1. UPI & Bank Payment Tones (gpay_received, gpay_paid, money_request)
        if (settings.upiPaymentTonesEnabled) {
            // Check money_request FIRST so "requested ₹500" never misclassifies as paid/received
            if (MONEY_REQUEST_PHRASES.any { msgLower.contains(it) }) {
                return FastCategoryDetection(
                    canonicalCategory = "money_request",
                    semanticCooldownGroup = null,
                    label = "Money / Collect Request (Kadam)"
                )
            }

            if (looksLikeBankOrMoney) {
                val isReceived = GPAY_RECEIVED_PHRASES.any { msgLower.contains(it) }
                val isPaid = GPAY_PAID_PHRASES.any { msgLower.contains(it) }

                if (isReceived && !isPaid) {
                    return FastCategoryDetection(
                        canonicalCategory = "gpay_received",
                        semanticCooldownGroup = "money_in",
                        label = "UPI / Bank Money Received (money_in)"
                    )
                }
                if (isPaid && !isReceived) {
                    return FastCategoryDetection(
                        canonicalCategory = "gpay_paid",
                        semanticCooldownGroup = "money_out",
                        label = "UPI / Bank Money Paid (money_out)"
                    )
                }
            }
        }

        // 2. Missed Call & Delivery Alerts
        if (settings.missedCallDeliveryAlertsEnabled) {
            if (detectedCategoryHint == "missed_call" ||
                msgLower.contains("missed call") ||
                msgLower.contains("മിസ്ഡ് കോൾ")
            ) {
                return FastCategoryDetection(
                    canonicalCategory = "missed_call",
                    label = "Missed Call Alert"
                )
            }
            if (detectedCategoryHint == "delivery_alert" ||
                (appPackageHint in DELIVERY_PACKAGES && DELIVERY_PHRASES.any { msgLower.contains(it) })
            ) {
                return FastCategoryDetection(
                    canonicalCategory = "delivery_alert",
                    label = "Package / Food Delivery Alert"
                )
            }
        }

        // 3. Group Activity (WhatsApp / Telegram)
        if (detectedCategoryHint == "group_left" ||
            GROUP_STATUS_PHRASES.any { msgLower.contains(it) }
        ) {
            return FastCategoryDetection(
                canonicalCategory = "group_left",
                label = "Group Activity / Member Left"
            )
        }

        return null
    }

    private fun findClipByCategoryOrAlias(
        playableEntries: List<DialogueEntry>,
        canonicalCategory: String
    ): DialogueEntry? {
        return playableEntries.firstOrNull { entry ->
            SituationCategory.matchesCategoryOrAlias(entry.category, canonicalCategory)
        }
    }

    private fun findDefaultPackTone(
        playableEntries: List<DialogueEntry>,
        source: String,
        appPackageHint: String?
    ): DialogueEntry? {
        val pkg = appPackageHint.orEmpty().lowercase()
        val src = source.lowercase()
        val specificToneCategory = when {
            pkg.contains("whatsapp") || src.contains("whatsapp") -> "whatsapp_tone"
            pkg.contains("messaging") || pkg.contains("mms") || src == "sms" || src == "messages" -> "sms_tone"
            pkg.contains("gm") || src.contains("gmail") || src.contains("mail") -> "email_tone"
            else -> null
        }

        if (specificToneCategory != null) {
            playableEntries.firstOrNull { it.category.equals(specificToneCategory, ignoreCase = true) }
                ?.let { return it }
        }
        return playableEntries.firstOrNull { it.category.equals("message_tone", ignoreCase = true) }
    }

    private fun isTrivialShortChat(cleanMsg: String): Boolean {
        val norm = normalizeUnicode(cleanMsg)
        return norm in TRIVIAL_ORDINARY_CHATS
    }

    private fun findExactLiteralPhraseMatch(
        message: String,
        playableEntries: List<DialogueEntry>
    ): DialogueEntry? {
        if (playableEntries.isEmpty()) return null
        val normMsg = normalizeUnicode(message)
        if (normMsg.length < 3) return null

        var bestEntry: DialogueEntry? = null
        var bestPhraseLen = 0

        for (entry in playableEntries) {
            if (entry.scope.equals("broad", ignoreCase = true)) continue

            val candidateBlob = normalizeUnicode(
                "${entry.title} ${entry.situations.joinToString(" ")} ${entry.category}"
            )
            if (hasOppositePolarityUnicode(normMsg, candidateBlob)) continue

            for (rawSit in entry.situations) {
                val sit = normalizeUnicode(rawSit)
                if (sit.length >= 4 && normMsg.contains(sit)) {
                    if (sit.length > bestPhraseLen) {
                        bestPhraseLen = sit.length
                        bestEntry = entry
                    }
                }
            }
        }
        return bestEntry
    }

    private fun hasOppositePolarityUnicode(msg: String, cand: String): Boolean {
        for ((posTerms, negTerms) in POLARITY_TERM_PAIRS) {
            val msgPos = posTerms.any { msg.contains(it) }
            val msgNeg = negTerms.any { msg.contains(it) }
            val candPos = posTerms.any { cand.contains(it) }
            val candNeg = negTerms.any { cand.contains(it) }
            if ((msgPos && !msgNeg && candNeg && !candPos) || (msgNeg && !msgPos && candPos && !candNeg)) {
                return true
            }
        }
        return false
    }

    private fun normalizeUnicode(raw: String): String = raw
        .lowercase(Locale.ROOT)
        .replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    companion object {
        val UPI_PAYMENT_PACKAGES = setOf(
            "com.google.android.apps.nbu.paisa.user",
            "com.phonepe.app",
            "net.one97.paytm",
            "in.org.npci.upiapp",
            "in.amazon.mShop.android.shopping",
            "com.dreamplug.androidapp",
            "money.super.payments"
        )

        private val DELIVERY_PACKAGES = setOf(
            "in.swiggy.android",
            "com.application.zomato",
            "com.flipkart.android",
            "in.amazon.mShop.android.shopping"
        )

        private val GPAY_RECEIVED_PHRASES = listOf(
            "paid you",
            "sent you",
            "received ₹",
            "received rs",
            "credited",
            "deposited",
            "money received",
            "പൈസ വന്നു",
            "ക്രെഡിറ്റ്"
        )

        private val GPAY_PAID_PHRASES = listOf(
            "you paid",
            "paid ₹",
            "paid rs",
            "paid to",
            "debited",
            "sent ₹",
            "withdrawn",
            "spent",
            "ഡെബിറ്റ്"
        )

        private val MONEY_REQUEST_PHRASES = listOf(
            "requested ₹",
            "requested rs",
            "requesting money",
            "collect request",
            "kadam",
            "paisa undo",
            "പൈസ ഉണ്ടോ",
            "കടം"
        )

        private val GROUP_STATUS_PHRASES = listOf(
            "left the group",
            "removed you",
            "added you",
            "changed the group",
            "deleted this message",
            "ഗ്രൂപ്പ് വിട്ടു",
            "പുറത്താക്കി"
        )

        private val DELIVERY_PHRASES = listOf(
            "arriving",
            "out for delivery",
            "delivered",
            "at your doorstep"
        )

        private val TRIVIAL_ORDINARY_CHATS = setOf(
            "ok", "okay", "k", "kk", "hi", "hii", "hello", "hey", "hmm", "hm", "ha", "aa", "ആ", "ഒകെ", "ഹായ്"
        )

        private val POLARITY_TERM_PAIRS = listOf(
            listOf("pass", "passed", "victory", "winner", "topper", "ജയിച്ചു", "പാസ്", "പാസ്സായി") to
                listOf("fail", "failed", "supply", "arrear", "പൊട്ടി", "potti", "potty", "തോറ്റു", "thottu", "ഫെയിൽ", "മൂഞ്ചി"),
            listOf("credit", "credited", "received", "paid you", "sent you", "salary", "paisa ayach", "പൈസ അയച്ച", "പൈസ വന്നു", "കിട്ടി", "ക്രെഡിറ്റ്") to
                listOf("debit", "debited", "you paid", "paid to", "spent", "deducted", "withdrawn", "പൈസ പോയി", "ഡെബിറ്റ്"),
            listOf("happy", "congrats", "celebrate", "സന്തോഷം") to
                listOf("sad", "crying", "sorry", "heartbreak", "സങ്കടം")
        )
    }
}

/**
 * Real-Time SMS Receiver (`android.provider.Telephony.SMS_RECEIVED`) for automatic bank
 * credit/debit and personal SMS Malayalam dialogue reactions.
 */
class SmsReactionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        // Hard Master Power Gate: immediately ignore SMS when Assistant is OFF
        if (!AppGraph.from(context).prefs.isAssistantEnabledNow) return
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (messages.isNullOrEmpty()) return

        val sender = messages.firstOrNull()?.displayOriginatingAddress.orEmpty().trim()
        val combinedBody = messages.joinToString("") { it.messageBody.orEmpty() }.trim()
        if (combinedBody.isBlank()) return

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val graph = AppGraph.from(context)
                if (!graph.prefs.isAssistantEnabledNow) return@launch
                val settings = graph.prefs.snapshot()
                if (!settings.smsAutoReactEnabled) return@launch

                graph.incomingMessageReactor.reactToIncoming(
                    source = "SMS",
                    sourceKey = "sms_$sender",
                    sender = sender,
                    messageText = combinedBody,
                    appPackageHint = "com.google.android.apps.messaging"
                )
            } finally {
                pendingResult.finish()
            }
        }
    }
}
