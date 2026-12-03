package com.example.tools

import android.content.Context
import com.example.BuildConfig
import com.example.accessibility.RafelAccessibilityService
import com.example.camera.CameraVisionManager
import com.example.phone.IncomingCallManager
import com.example.phone.PhoneControlManager
import com.example.screen.ScreenCaptureManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

open class ToolExecutionEngine(private val context: Context) {

    val phoneControl = PhoneControlManager(context)
    val appLauncher = AppLauncherTool(context)
    val messagingHub = com.example.messaging.MessagingHub(context)
    val reminderScheduler = ReminderScheduler(context)
    val expenseTracker = ExpenseTracker(context)
    val routineEngine = RoutineEngine(context, phoneControl)
    val userRuleManager = com.example.memory.UserRuleManager.getInstance(context)
    val macroEngine = MacroEngine(context)
    val musicVibesManager = MusicVibesManager(context)
    val composioManager = com.example.composio.ComposioManager.getInstance(context)
    private val activityHistory = com.example.memory.ActivityHistoryManager.getInstance(context)

    open suspend fun execute(
        name: String,
        args: JsonObject,
        turnContext: UserTurnContext?
    ): String = withContext(Dispatchers.IO) {
        if (BuildConfig.DEBUG) {
            android.util.Log.i("RAFEL_MESSAGE_TRACE", "Stage 1 & 2: Recognized tool function call: toolName=$name, turnTranscript=${turnContext?.transcript ?: "(no turn transcript)"}")
        }
        try {
            val gateDecision = ToolSafetyGate.evaluate(name, args, turnContext)
            if (!gateDecision.allowed) {
                android.util.Log.w("RAFEL_MESSAGE_TRACE", "ToolSafetyGate denied tool $name: ${gateDecision.reason}")
                com.example.voice.RafelLiveDiagnostics.lastToolStatus.value = "DENIED ($name): ${gateDecision.reason}"
                return@withContext gateDecision.reason
            }

            val result = when (name) {
                "openApp" -> {
                    val requestedPkg = args["packageName"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotBlank() }
                    val requestedApp = args["appName"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotBlank() }
                    val fallbackTarget = gateDecision.target?.trim()?.takeIf { it.isNotBlank() && it != "model_target" }

                    val primaryTarget = requestedApp ?: requestedPkg ?: fallbackTarget
                        ?: return@withContext "Error: Missing app name"
                    if (BuildConfig.DEBUG) {
                        android.util.Log.i("RAFEL_MESSAGE_TRACE", "Stage 3 parsed: primaryTarget=$primaryTarget (appName=$requestedApp, packageName=$requestedPkg)")
                    }
                    var launchResult = appLauncher.launchApp(primaryTarget)
                    if (launchResult !is AppLaunchResult.Success && requestedPkg != null && !requestedPkg.equals(primaryTarget, ignoreCase = true)) {
                        val pkgResult = appLauncher.launchApp(requestedPkg)
                        if (pkgResult is AppLaunchResult.Success) {
                            launchResult = pkgResult
                        }
                    }
                    if (launchResult !is AppLaunchResult.Success && fallbackTarget != null &&
                        !fallbackTarget.equals(primaryTarget, ignoreCase = true) &&
                        !fallbackTarget.equals(requestedPkg, ignoreCase = true)
                    ) {
                        val fallbackResult = appLauncher.launchApp(fallbackTarget)
                        if (fallbackResult is AppLaunchResult.Success) {
                            launchResult = fallbackResult
                        }
                    }
                    launchResult.toAiResponse()
                }
                "searchAndCallContact" -> {
                    val contactName = args["contactName"]?.jsonPrimitive?.content
                        ?: args["recipient"]?.jsonPrimitive?.content
                        ?: args["name"]?.jsonPrimitive?.content
                        ?: args["query"]?.jsonPrimitive?.content
                        ?: args["phoneNumber"]?.jsonPrimitive?.content
                        ?: args["number"]?.jsonPrimitive?.content
                        ?: return@withContext "Error: Missing contactName"
                    val useDialer = args["useDialer"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
                    val simSlot = args["simSlot"]?.jsonPrimitive?.content?.toIntOrNull()
                    val confirmed = args["confirmed"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
                    android.util.Log.i("RAFEL_CALL_TRACE", "Stage 1 & 2: Tool searchAndCallContact invoked with contactName length=${contactName.length}, useDialer=$useDialer")
                    phoneControl.requestCallContact(contactName, useDialer, simSlot, confirmed)
                }
                "sendSms" -> {
                    val contactName = args["contactName"]?.jsonPrimitive?.content ?: return@withContext "Error: Missing contactName"
                    val message = args["message"]?.jsonPrimitive?.content ?: ""
                    val confirmed = args["confirmed"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
                    android.util.Log.i("RAFEL_MESSAGE_TRACE", "Stage 3 parsed sms: contactName length=${contactName.length}, messageLen=${message.length}")
                    phoneControl.requestSendSms(contactName, message, confirmed)
                }
                "sendWhatsAppMessage" -> {
                    val contactName = args["contactName"]?.jsonPrimitive?.content ?: return@withContext "Error: Missing contactName"
                    val message = args["message"]?.jsonPrimitive?.content ?: ""
                    val sendNow = args["sendNow"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
                    android.util.Log.i("RAFEL_MESSAGE_TRACE", "Stage 3 parsed WhatsApp: contactName length=${contactName.length}, messageLen=${message.length}, sendNow=$sendNow")
                    phoneControl.openWhatsAppChat(contactName, message, sendNow)
                }
                "composeMessage" -> {
                    val platform = args["platform"]?.jsonPrimitive?.content ?: "WhatsApp"
                    val recipient = args["recipient"]?.jsonPrimitive?.content
                        ?: args["contactName"]?.jsonPrimitive?.content
                        ?: args["recipientName"]?.jsonPrimitive?.content
                        ?: return@withContext "Error: Missing recipient"
                    val message = args["message"]?.jsonPrimitive?.content ?: ""
                    android.util.Log.i("RAFEL_MESSAGE_TRACE", "Stage 3 parsed composeMessage: platform=$platform, recipient length=${recipient.length}, messageLen=${message.length}")
                    messagingHub.composeMessage(platform, recipient, message)
                }
                "readRecentMessages" -> {
                    val platform = args["platform"]?.jsonPrimitive?.content
                    val limit = args["limit"]?.jsonPrimitive?.content?.toIntOrNull() ?: 3
                    messagingHub.readRecentMessages(platform, limit)
                }
                "explainMessage" -> {
                    val messageText = args["messageText"]?.jsonPrimitive?.content ?: args["message"]?.jsonPrimitive?.content
                    messagingHub.explainLastMessage(messageText)
                }
                "clearMessageCache" -> {
                    messagingHub.clearMessageCache()
                }
                "describeScreen", "analyzeScreenContent" -> {
                    phoneControl.describeScreenContent()
                }
                "stopScreenShare" -> {
                    ScreenCaptureManager.getInstance(context).stopProjection()
                    "SUCCESS: Screen sharing stopped."
                }
                "confirmPendingAction" -> {
                    phoneControl.confirmPendingAction()
                }
                "cancelPendingAction" -> {
                    phoneControl.clearPendingAction()
                    "Action cancelled."
                }
                "openCamera" -> {
                    phoneControl.openCamera()
                }
                "openGallery", "showPhotos" -> {
                    phoneControl.openGallery()
                }
                "getCurrentLocation", "whereAmI" -> {
                    phoneControl.getCurrentLocation()
                }
                "openMaps", "navigate" -> {
                    val destination = args["destination"]?.jsonPrimitive?.content ?: return@withContext "Error: Missing destination"
                    phoneControl.openMaps(destination)
                }
                "addCalendarEvent" -> {
                    val title = args["title"]?.jsonPrimitive?.content ?: return@withContext "Error: Missing title"
                    val description = args["description"]?.jsonPrimitive?.content ?: ""
                    phoneControl.addCalendarEvent(title, description)
                }
                "openSettings" -> {
                    val type = args["type"]?.jsonPrimitive?.content ?: "main"
                    phoneControl.openSystemSettings(type)
                }
                "adjustVolume" -> {
                    val direction = args["direction"]?.jsonPrimitive?.content ?: return@withContext "Error: Missing direction (up/down/mute/unmute/max)"
                    phoneControl.adjustVolume(direction)
                }
                "setVolumePercent" -> {
                    val percent = args["percent"]?.jsonPrimitive?.content?.toIntOrNull()
                        ?: args["level"]?.jsonPrimitive?.content?.toIntOrNull()
                        ?: return@withContext "Error: Missing volume percent (0-100)"
                    phoneControl.setVolumePercent(percent)
                }
                "getSimCardInfo" -> {
                    phoneControl.getSimCardInfo()
                }
                "setBrightness" -> {
                    val level = args["level"]?.jsonPrimitive?.content?.toIntOrNull()
                        ?: args["percent"]?.jsonPrimitive?.content?.toIntOrNull()
                        ?: return@withContext "Error: Missing brightness level (0-100)"
                    phoneControl.setBrightness(level)
                }
                "sendGmail" -> {
                    val recipientEmail = args["recipientEmail"]?.jsonPrimitive?.content
                        ?: args["recipient"]?.jsonPrimitive?.content
                        ?: args["contactName"]?.jsonPrimitive?.content
                        ?: return@withContext "Error: Missing recipientEmail"
                    val subject = args["subject"]?.jsonPrimitive?.content ?: "Message from Rafel"
                    val body = args["body"]?.jsonPrimitive?.content
                        ?: args["message"]?.jsonPrimitive?.content
                        ?: ""
                    phoneControl.sendGmail(recipientEmail, subject, body)
                }
                "playMedia" -> {
                    val query = args["query"]?.jsonPrimitive?.content ?: return@withContext "Error: Missing query"
                    phoneControl.playMedia(query)
                }
                "performAccessibilityAction" -> {
                    val actionType = args["actionType"]?.jsonPrimitive?.content ?: return@withContext "Error: Missing actionType"
                    val targetText = args["targetText"]?.jsonPrimitive?.content
                    phoneControl.performAccessibilityAction(actionType, targetText)
                }
                "clickTextOnScreen" -> {
                    val text = args["text"]?.jsonPrimitive?.content ?: return@withContext "Error: Missing text"
                    phoneControl.performAccessibilityAction("click", text)
                }
                "openNotificationPanel" -> {
                    phoneControl.performAccessibilityAction("notifications")
                }
                "openQuickSettings" -> {
                    phoneControl.performAccessibilityAction("quick_settings")
                }
                "searchYouTube" -> {
                    val query = args["query"]?.jsonPrimitive?.content ?: return@withContext "Error: Missing query"
                    phoneControl.searchYouTube(query)
                }
                "toggleTorch" -> {
                    val state = args["state"]?.jsonPrimitive?.content ?: "on"
                    try {
                        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                        val cameraId = cameraManager.cameraIdList[0]
                        cameraManager.setTorchMode(cameraId, state.lowercase() == "on")
                        "Torch turned $state."
                    } catch (e: Exception) {
                        "Torch unavailable: ${e.message}"
                    }
                }
                "setAlarm" -> {
                    val hour = args["hour"]?.jsonPrimitive?.intOrNull
                        ?: return@withContext "Error: Missing alarm hour (0-23)"
                    val minute = args["minute"]?.jsonPrimitive?.intOrNull ?: 0
                    val label = args["label"]?.jsonPrimitive?.content
                    val days = args["days"]?.jsonArray?.mapNotNull { it.jsonPrimitive.intOrNull }
                    phoneControl.setAlarm(hour, minute, label, days)
                }
                "setTimer" -> {
                    val seconds = args["seconds"]?.jsonPrimitive?.intOrNull
                        ?: return@withContext "Error: Missing timer duration in seconds"
                    val label = args["label"]?.jsonPrimitive?.content
                    phoneControl.setTimer(seconds, label)
                }
                "toggleDeviceSetting" -> {
                    val setting = args["setting"]?.jsonPrimitive?.content
                        ?: return@withContext "Error: Missing setting name"
                    val state = args["state"]?.jsonPrimitive?.content ?: "on"
                    phoneControl.toggleDeviceSetting(setting, state)
                }
                "controlMedia" -> {
                    val action = args["action"]?.jsonPrimitive?.content
                        ?: return@withContext "Error: Missing media control action"
                    phoneControl.controlMedia(action)
                }
                "getDeviceStatus" -> {
                    val type = args["type"]?.jsonPrimitive?.content ?: "all"
                    phoneControl.getDeviceStatus(type)
                }
                "saveNote" -> {
                    val content = args["content"]?.jsonPrimitive?.content
                        ?: return@withContext "Error: Missing note content"
                    reminderScheduler.saveNote(content)
                }
                "getNotes" -> {
                    val query = args["query"]?.jsonPrimitive?.content
                    reminderScheduler.getNotes(query)
                }
                "setReminder" -> {
                    val title = args["title"]?.jsonPrimitive?.content
                        ?: return@withContext "Error: Missing reminder title"
                    val triggerAtMillis = args["triggerAtMillis"]?.jsonPrimitive?.longOrNull
                    val delayMinutes = args["delayMinutes"]?.jsonPrimitive?.intOrNull
                    reminderScheduler.scheduleReminder(title, triggerAtMillis, delayMinutes)
                }
                "readScreenText" -> {
                    phoneControl.readScreenText()
                }
                "accessibilityGesture" -> {
                    val action = args["action"]?.jsonPrimitive?.content
                        ?: return@withContext "Error: Missing accessibility gesture action"
                    if (action.equals("tap_send", ignoreCase = true)) {
                        val confirmed = args["confirmed"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
                        RafelAccessibilityService.tapSendButtonIfConfirmed(confirmed)
                    } else {
                        phoneControl.accessibilityGesture(action)
                    }
                }
                "getRecentCalls" -> {
                    val filter = args["filter"]?.jsonPrimitive?.content ?: "all"
                    val limit = args["limit"]?.jsonPrimitive?.intOrNull ?: 5
                    phoneControl.getRecentCalls(filter, limit)
                }
                "startCameraVision" -> {
                    CameraVisionManager.getInstance(context).startCameraVision()
                }
                "stopCameraVision" -> {
                    CameraVisionManager.getInstance(context).stopCameraVision()
                }
                "captureCameraSnapshot" -> {
                    CameraVisionManager.getInstance(context).captureSnapshot()
                }
                "announceIncomingCall" -> {
                    IncomingCallManager.getInstance(context).announceIncomingCall()
                }
                "handleIncomingCallAction" -> {
                    val action = args["action"]?.jsonPrimitive?.content ?: "silence"
                    val replyMessage = args["replyMessage"]?.jsonPrimitive?.content
                    val channel = args["channel"]?.jsonPrimitive?.content
                    IncomingCallManager.getInstance(context).handleIncomingCallAction(
                        action = action,
                        replyMessage = replyMessage,
                        channel = channel,
                        phoneControlManager = phoneControl
                    )
                }
                "setDrivingMode" -> {
                    val enabled = args["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
                    phoneControl.setDrivingMode(enabled)
                }
                "runRoutine" -> {
                    val routineName = args["routineName"]?.jsonPrimitive?.content
                        ?: return@withContext "Error: Missing routineName"
                    val destination = args["destination"]?.jsonPrimitive?.content
                    routineEngine.runRoutine(routineName, destination)
                }
                "getDailyBriefing" -> {
                    phoneControl.getDailyBriefing()
                }
                "deepLinkAction" -> {
                    val app = args["app"]?.jsonPrimitive?.content ?: return@withContext "Error: Missing app"
                    val action = args["action"]?.jsonPrimitive?.content ?: "search"
                    val query = args["query"]?.jsonPrimitive?.content ?: return@withContext "Error: Missing query"
                    appLauncher.deepLinkAction(app, action, query)
                }
                "readClipboard" -> {
                    phoneControl.readClipboard()
                }
                "writeClipboard" -> {
                    val text = args["text"]?.jsonPrimitive?.content ?: return@withContext "Error: Missing text"
                    phoneControl.writeClipboard(text)
                }
                "logExpense" -> {
                    val rawText = args["rawText"]?.jsonPrimitive?.content
                    val amount = args["amount"]?.jsonPrimitive?.doubleOrNull
                    val category = args["category"]?.jsonPrimitive?.content
                    val note = args["note"]?.jsonPrimitive?.content ?: ""
                    if (amount != null && amount > 0.0 && !category.isNullOrBlank()) {
                        expenseTracker.logExpense(amount, category, note)
                    } else if (!rawText.isNullOrBlank()) {
                        expenseTracker.logCompoundExpenses(rawText)
                    } else if (!turnContext?.transcript.isNullOrBlank()) {
                        expenseTracker.logCompoundExpenses(turnContext!!.transcript!!)
                    } else {
                        "Error: Missing expense amount and category."
                    }
                }
                "getExpenseSummary" -> {
                    val period = args["period"]?.jsonPrimitive?.content ?: "month"
                    expenseTracker.getExpenseSummary(period)
                }
                "saveUserRule" -> {
                    val ruleText = args["ruleText"]?.jsonPrimitive?.content
                        ?: turnContext?.transcript
                        ?: return@withContext "Error: Missing rule text."
                    val category = args["category"]?.jsonPrimitive?.content ?: "general"
                    userRuleManager.saveUserRuleTool(ruleText, category)
                }
                "listUserRules" -> {
                    userRuleManager.listUserRulesTool()
                }
                "deleteUserRule" -> {
                    val queryOrId = args["queryOrId"]?.jsonPrimitive?.content
                        ?: args["id"]?.jsonPrimitive?.content
                        ?: return@withContext "Error: Missing rule id or text."
                    userRuleManager.deleteUserRuleTool(queryOrId)
                }
                "runMacro" -> {
                    val macroName = args["macroName"]?.jsonPrimitive?.content
                        ?: return@withContext "Error: Missing macroName"
                    macroEngine.runMacroByName(macroName).message
                }
                "scanQrBarcode" -> {
                    CameraVisionManager.getInstance(context).scanQrBarcode()
                }
                "flipCamera" -> {
                    CameraVisionManager.getInstance(context).flipCamera()
                }
                "playMusicVibe" -> {
                    val vibeName = args["vibe"]?.jsonPrimitive?.content ?: "chill"
                    musicVibesManager.playVibe(vibeName)
                }
                "showWhiteboard" -> {
                    val topic = args["topic"]?.jsonPrimitive?.content ?: "Study Board"
                    val summary = args["summary"]?.jsonPrimitive?.content ?: ""
                    val stepsArr = args["steps"]?.jsonArray?.mapIndexedNotNull { idx, el ->
                        val str = runCatching { el.jsonPrimitive.content }.getOrNull()
                        str?.takeIf { it.isNotBlank() }?.let {
                            WhiteboardStep(stepNumber = idx + 1, heading = "Step ${idx + 1}", detail = it)
                        }
                    }.orEmpty()
                    WhiteboardManager.setStructuredContent(
                        WhiteboardContent(
                            title = topic,
                            topic = "Visual Study Sheet",
                            steps = stepsArr.ifEmpty {
                                listOf(
                                    WhiteboardStep(
                                        stepNumber = 1,
                                        heading = "Concept Overview",
                                        detail = summary.ifBlank { "Whiteboard opened for $topic" }
                                    )
                                )
                            },
                            summaryFormula = summary
                        )
                    )
                    "SUCCESS: Study Whiteboard '$topic' ke saath ready hai. Home screen ya Chat se Whiteboard open karke visual diagram aur notes dekh sakte hain."
                }
                "scheduleDailyTask" -> {
                    val title = args["title"]?.jsonPrimitive?.content
                        ?: turnContext?.transcript
                        ?: "Daily Task"
                    val hour = args["hour"]?.jsonPrimitive?.intOrNull ?: 8
                    val minute = args["minute"]?.jsonPrimitive?.intOrNull ?: 0
                    val actionType = args["actionType"]?.jsonPrimitive?.content ?: "briefing"
                    val payload = args["actionPayload"]?.jsonPrimitive?.content ?: ""
                    val saved = reminderScheduler.scheduleRecurringTask(
                        title = title,
                        hour = hour,
                        minute = minute,
                        actionType = actionType,
                        actionPayload = payload,
                        isDaily = true
                    )
                    if (saved != null) {
                        "SUCCESS: Daily task '${saved.title}' scheduled for %02d:%02d.".format(saved.hour, saved.minute)
                    } else {
                        "ERROR: Could not schedule daily task."
                    }
                }
                "openInBrowser" -> {
                    val url = args["url"]?.jsonPrimitive?.content
                        ?: return@withContext "Error: Missing URL"
                    val launched = com.example.ui.browser.BrowserActivity.launch(context, url)
                    if (launched) {
                        "SUCCESS: '$url' Rafel Mini Browser mein open kar diya gaya hai."
                    } else {
                        "ERROR: Invalid ya unsupported URL scheme. Sirf http/https links supported hain."
                    }
                }
                "configureAutoReply" -> {
                    val mode = args["mode"]?.jsonPrimitive?.content ?: "custom"
                    val customMsg = args["customMessage"]?.jsonPrimitive?.content
                    val skipGroups = args["skipGroups"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
                    messagingHub.configureAutoReply(mode, customMsg, skipGroups)
                }
                "summarizeGroupMessages" -> {
                    val groupName = args["groupName"]?.jsonPrimitive?.content
                    messagingHub.summarizeGroupMessages(groupName)
                }
                "triggerSos" -> {
                    val customNote = args["customNote"]?.jsonPrimitive?.content
                    com.example.security.SosManager.triggerSos(context, customNote)
                }
                "connectAppViaComposio" -> {
                    val appName = args["appName"]?.jsonPrimitive?.content?.trim()
                        ?: gateDecision.target
                        ?: "all"
                    composioManager.connectApp(appName)
                }
                "listConnectedComposioApps" -> {
                    composioManager.getStatusSummary()
                }
                "executeComposioAction" -> {
                    val appName = args["appName"]?.jsonPrimitive?.content?.trim()
                        ?: return@withContext "Error: Missing appName for Composio action."
                    val toolSlug = args["toolSlug"]?.jsonPrimitive?.content?.trim().orEmpty()
                    val argumentsJson = args["argumentsJson"]?.jsonPrimitive?.content
                    composioManager.executeAction(appName, toolSlug, argumentsJson)
                }
                else -> "Error: Tool $name not found."
            }
            com.example.voice.RafelLiveDiagnostics.lastToolStatus.value = if (PhoneControlManager.lastLaunchBalRestricted) {
                "BAL_RESTRICTED: Enable Rafel Accessibility Service for background launches"
            } else {
                "$name: ${result.replace('\n', ' ').trim().take(120)}"
            }
            activityHistory.recordToolExecutionAsync(
                toolName = name,
                rawResult = result,
                targetHint = gateDecision.target ?: args.keys.firstOrNull()
            )
            if (BuildConfig.DEBUG) {
                android.util.Log.i("RAFEL_MESSAGE_TRACE", "Stage 8: Tool $name execution result returned to Gemini: $result")
            }
            result
        } catch (e: Exception) {
            val err = "Error executing $name: ${e.message}"
            com.example.voice.RafelLiveDiagnostics.lastToolStatus.value = "ERROR ($name): ${e.message ?: "execution failed"}"
            activityHistory.recordToolExecutionAsync(
                toolName = name,
                rawResult = err,
                targetHint = null
            )
            android.util.Log.e("RAFEL_MESSAGE_TRACE", "Stage 8 error: $err", e)
            err
        }
    }

    suspend fun execute(
        name: String,
        args: JsonObject,
        userTranscript: String?
    ): String = execute(
        name,
        args,
        if (userTranscript != null) UserTurnContext("turn_compat", userTranscript, "call_compat") else null
    )
}
