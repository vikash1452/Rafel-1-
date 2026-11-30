package com.example.phone

import android.Manifest
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.AlarmClock
import android.provider.CallLog
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.example.accessibility.RafelAccessibilityService
import com.example.memory.RafelMemoryDatabase
import com.example.notification.RafelNotificationListenerService
import com.example.screen.ScreenCaptureManager
import com.example.tools.AppLauncherTool
import com.example.tools.ClipboardHelper
import com.example.tools.ClipboardReadResult
import com.example.voice.RafelLogger
import com.example.voice.VoiceConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class PendingAction(
    val id: String,
    val type: ActionType,
    val title: String,
    val description: String,
    val onConfirm: suspend () -> String
) {
    enum class ActionType { CALL, SMS, DELETE, SETTINGS }
}

class PhoneControlManager(private val context: Context) {

    companion object {
        private val _pendingAction = MutableStateFlow<PendingAction?>(null)
        val pendingActionFlow: StateFlow<PendingAction?> = _pendingAction.asStateFlow()

        @Volatile
        var lastActiveContactName: String? = null

        private val FOLLOW_UP_PRONOUNS = setOf(
            "usi", "usi ko", "usiko", "usko", "usse", "unka", "unhe", "unse",
            "him", "her", "them", "that person", "same person", "same contact", "last",
            "उसी", "उसी को", "उसको", "उससे", "उन्हें", "उनको", "उनसे"
        )

        fun isFollowUpPronoun(query: String?): Boolean {
            val clean = query?.trim()?.lowercase(Locale.ROOT)?.replace(Regex("\\s+"), " ") ?: return false
            return clean in FOLLOW_UP_PRONOUNS
        }

        fun resolveFollowUpContact(rawQuery: String): String {
            val trimmed = rawQuery.trim()
            return if (isFollowUpPronoun(trimmed)) {
                lastActiveContactName ?: trimmed
            } else {
                trimmed
            }
        }

        fun updateLastActiveContact(contactName: String?) {
            val clean = contactName?.trim().orEmpty()
            if (clean.isNotBlank() && !isFollowUpPronoun(clean)) {
                lastActiveContactName = clean
            }
        }

        fun setPendingAction(action: PendingAction?) {
            _pendingAction.value = action
        }

        fun clearPendingAction() {
            _pendingAction.value = null
        }

        suspend fun confirmPendingAction(): String {
            val action = _pendingAction.value ?: return "No pending action to confirm."
            _pendingAction.value = null
            return action.onConfirm()
        }
    }

    var pendingAction: PendingAction?
        get() = _pendingAction.value
        private set(value) {
            _pendingAction.value = value
        }

    fun clearPendingAction() {
        Companion.clearPendingAction()
    }

    suspend fun confirmPendingAction(): String {
        return Companion.confirmPendingAction()
    }

    /**
     * Contact Search and Calling implementation:
     * - Checks READ_CONTACTS permission
     * - Searches Contacts Provider for matching names/numbers
     * - Asks user clarification if ambiguous (>1 matches)
     * - Defaults to Intent.ACTION_DIAL (prefilling dialer without auto-calling)
     * - Only initiates direct call (ACTION_CALL) if CALL_PHONE permission is granted AND direct calling is enabled in Settings
     */
    suspend fun requestCallContact(
        contactName: String,
        useDialer: Boolean = false,
        simSlot: Int? = null,
        confirmed: Boolean = false
    ): String = withContext(Dispatchers.IO) {
        val resolvedName = resolveFollowUpContact(contactName)
        if (isFollowUpPronoun(resolvedName)) {
            return@withContext "NOT_FOUND: Kaunse contact ko call karna hai? Pehle kisi ka naam batao."
        }
        android.util.Log.i("RAFEL_CALL_TRACE", "Stage 1 & 2: requestCallContact invoked for query length=${resolvedName.length}")
        val hasContactsPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        android.util.Log.i("RAFEL_CALL_TRACE", "Stage 4: READ_CONTACTS permission granted = $hasContactsPermission")

        val isRawNumber = resolvedName.replace(Regex("[^0-9+]"), "").length >= 3 &&
                resolvedName.matches(Regex("^[0-9+\\-*#\\s()]+$"))

        if (!hasContactsPermission && !isRawNumber) {
            android.util.Log.w("RAFEL_CALL_TRACE", "Stage 4 failed: READ_CONTACTS permission missing and query is not a raw number.")
            return@withContext "PERMISSION_DENIED: READ_CONTACTS permission is required to search contacts. Please grant Contacts permission in Settings."
        }

        val matches = if (isRawNumber) {
            listOf(Pair(resolvedName.trim(), resolvedName.replace(Regex("[^0-9+]"), "")))
        } else {
            findContacts(resolvedName)
        }

        android.util.Log.i("RAFEL_CALL_TRACE", "Stage 3: Contact lookup results count=${matches.size}, isRawNumber=$isRawNumber")

        if (matches.isEmpty()) {
            android.util.Log.w("RAFEL_CALL_TRACE", "Stage 3 failed: No contact found matching query.")
            return@withContext "NOT_FOUND: No contact found matching '$resolvedName'. Please check the name or spelling."
        }

        if (matches.size > 1 && !isRawNumber) {
            val summary = matches.take(3).joinToString("; ") { "${it.first}" }
            android.util.Log.i("RAFEL_CALL_TRACE", "Stage 3 ambiguous: Found ${matches.size} matching contacts.")
            return@withContext "AMBIGUOUS: Found ${matches.size} matching contacts for '$resolvedName': $summary. Which one would you like to call?"
        }

        val target = matches.first()
        val displayName = target.first
        val phoneNumber = target.second
        updateLastActiveContact(displayName)

        val prefs = context.getSharedPreferences("RafelPrefs", Context.MODE_PRIVATE)
        val directCallingEnabled = prefs.getBoolean("direct_calling_enabled", false)

        val hasCallPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED
        android.util.Log.i("RAFEL_CALL_TRACE", "Stage 4: CALL_PHONE permission granted = $hasCallPermission, directCallingEnabled=$directCallingEnabled")

        // If direct calling is enabled and requested, handle confirmation if needed
        if (directCallingEnabled && hasCallPermission && !useDialer && !confirmed) {
            pendingAction = PendingAction(
                id = "call_${System.currentTimeMillis()}",
                type = PendingAction.ActionType.CALL,
                title = "Direct Call: $displayName",
                description = "Place a direct phone call to $displayName?",
                onConfirm = { executeCall(phoneNumber, displayName, directCallRequested = true, simSlot = simSlot) }
            )
            return@withContext "Calling $displayName. Please confirm to proceed with direct call."
        }

        return@withContext executeCall(
            phoneNumber = phoneNumber,
            displayName = displayName,
            directCallRequested = directCallingEnabled && hasCallPermission && !useDialer,
            simSlot = simSlot
        )
    }

    private fun executeCall(
        phoneNumber: String,
        displayName: String,
        directCallRequested: Boolean,
        simSlot: Int?
    ): String {
        val cleanNumber = phoneNumber.replace(Regex("[^0-9+*#]"), "")
        val maskedNumber = if (cleanNumber.length > 4) "***${cleanNumber.takeLast(4)}" else "***"
        if (com.example.BuildConfig.DEBUG) {
            android.util.Log.i("RAFEL_CALL_TRACE", "Stage 3 resolved: Contact '$displayName', number masked=$maskedNumber")
        }

        val hasCallPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED

        val prefs = context.getSharedPreferences("RafelPrefs", Context.MODE_PRIVATE)
        val directCallingEnabled = prefs.getBoolean("direct_calling_enabled", false)

        val shouldDirectCall = directCallRequested && directCallingEnabled && hasCallPermission
        android.util.Log.i("RAFEL_CALL_TRACE", "Stage 5: shouldDirectCall=$shouldDirectCall")

        val uri = try {
            Uri.parse("tel:$cleanNumber")
        } catch (e: Exception) {
            android.util.Log.e("RAFEL_CALL_TRACE", "Stage 5 error: Malformed tel URI: ${e.message}")
            return "ERROR: Malformed phone number URI."
        }

        val intent = if (shouldDirectCall) {
            Intent(Intent.ACTION_CALL, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (simSlot != null) {
                    val slotIndex = simSlot - 1
                    putExtra("com.android.phone.force.slot", true)
                    putExtra("com.android.phone.extra.slot", slotIndex)
                    putExtra("simSlot", slotIndex)
                }
            }
        } else {
            Intent(Intent.ACTION_DIAL, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        val pm = context.packageManager
        val resolved = intent.resolveActivity(pm) != null
        android.util.Log.i("RAFEL_CALL_TRACE", "Stage 5 & 6: Intent action=${intent.action}, resolvedActivity=$resolved")

        return try {
            context.startActivity(intent)
            android.util.Log.i("RAFEL_CALL_TRACE", "Stage 6 success: startActivity completed for action=${intent.action}")
            if (shouldDirectCall) {
                "CALL_INITIATED: Direct call placed to $displayName ($maskedNumber)."
            } else if (directCallRequested && (!hasCallPermission || !directCallingEnabled)) {
                "DIALER_FALLBACK: Direct calling not enabled or CALL_PHONE permission missing. DIALER_OPENED for $displayName ($maskedNumber). Tap call button to dial."
            } else {
                "DIALER_OPENED: Opened phone dialer for $displayName ($maskedNumber). Tap call button to dial."
            }
        } catch (e: android.content.ActivityNotFoundException) {
            android.util.Log.e("RAFEL_CALL_TRACE", "Stage 6 error: ActivityNotFoundException: ${e.message}", e)
            "ERROR: No dialer activity found on device to handle phone call."
        } catch (e: Exception) {
            android.util.Log.e("RAFEL_CALL_TRACE", "Stage 6 error: Exception placing call: ${e.message}", e)
            "ERROR: Unable to place call: ${e.message}"
        }
    }

    /**
     * SMS Tool implementation:
     * - Resolves recipient contact
     * - Uses Intent.ACTION_SENDTO with smsto: for user safety
     * - Only dispatches direct SMS if SEND_SMS permission is granted AND explicit user confirmation is given
     */
    suspend fun requestSendSms(
        contactName: String,
        message: String,
        confirmed: Boolean = false
    ): String = withContext(Dispatchers.IO) {
        val resolvedName = resolveFollowUpContact(contactName)
        if (isFollowUpPronoun(resolvedName)) {
            return@withContext "NOT_FOUND: Kaunse contact ko SMS bhejna hai? Pehle kisi ka naam batao."
        }
        val hasContactsPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED

        val isRawNumber = resolvedName.replace(Regex("[^0-9+]"), "").length >= 3 &&
                resolvedName.matches(Regex("^[0-9+\\-*#\\s()]+$"))

        if (!hasContactsPermission && !isRawNumber) {
            return@withContext "PERMISSION_DENIED: READ_CONTACTS permission is required to find '$resolvedName'. Please grant Contacts permission in Settings."
        }

        val matches = if (isRawNumber) {
            listOf(Pair(resolvedName.trim(), resolvedName.replace(Regex("[^0-9+]"), "")))
        } else {
            findContacts(resolvedName)
        }

        if (matches.isEmpty()) {
            return@withContext "NOT_FOUND: Could not find a contact matching '$resolvedName' to send SMS."
        }

        if (matches.size > 1 && !isRawNumber) {
            val summary = matches.take(3).joinToString("; ") { "${it.first} (${it.second})" }
            return@withContext "AMBIGUOUS: Found ${matches.size} contacts for '$resolvedName': $summary. Which one should I message?"
        }

        val target = matches.first()
        val displayName = target.first
        val phoneNumber = target.second
        updateLastActiveContact(displayName)

        val hasSmsPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.SEND_SMS
        ) == PackageManager.PERMISSION_GRANTED

        if (hasSmsPermission && !confirmed) {
            pendingAction = PendingAction(
                id = "sms_${System.currentTimeMillis()}",
                type = PendingAction.ActionType.SMS,
                title = "Send SMS to $displayName",
                description = "Send message: \"$message\" to $displayName ($phoneNumber)?",
                onConfirm = { executeSendSms(phoneNumber, displayName, message) }
            )
            return@withContext "Sending SMS to $displayName: \"$message\". Please confirm to send."
        }

        return@withContext executeSendSms(phoneNumber, displayName, message)
    }

    private fun executeSendSms(phoneNumber: String, targetName: String, message: String): String {
        val cleanNumber = phoneNumber.replace(Regex("[^0-9+*#]"), "")
        val hasSmsPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.SEND_SMS
        ) == PackageManager.PERMISSION_GRANTED

        if (hasSmsPermission) {
            return try {
                val smsManager: SmsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    context.getSystemService(SmsManager::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    SmsManager.getDefault()
                }
                smsManager.sendTextMessage(cleanNumber, null, message, null, null)
                "SUCCESS: SMS sent successfully to $targetName."
            } catch (e: Exception) {
                openSmsComposer(cleanNumber, message)
                "DIALER_FALLBACK: Direct SMS sending encountered an error (${e.message}). Opened message composer with draft for $targetName instead."
            }
        } else {
            openSmsComposer(cleanNumber, message)
            return "SUCCESS: Opened message composer for $targetName with draft message: \"$message\". Tap send in your messaging app."
        }
    }

    private fun openSmsComposer(number: String, message: String) {
        val intent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.parse("smsto:$number")
            putExtra("sms_body", message)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    /**
     * WhatsApp Tool implementation:
     * - Checks if WhatsApp or WhatsApp Business is installed
     * - Resolves contact recipient
     * - Opens official WhatsApp deep link to compose screen
     * - Reports truthful result (chat opened, user taps send)
     */
    suspend fun openWhatsAppChat(contactName: String, message: String): String = withContext(Dispatchers.IO) {
        val resolvedName = resolveFollowUpContact(contactName)
        if (isFollowUpPronoun(resolvedName)) {
            return@withContext "NOT_FOUND: Kaunse contact ko WhatsApp message karna hai? Pehle kisi ka naam batao."
        }
        val pm = context.packageManager
        val isStandardInstalled = try {
            pm.getPackageInfo("com.whatsapp", 0)
            true
        } catch (_: Exception) { false }

        val isBusinessInstalled = try {
            pm.getPackageInfo("com.whatsapp.w4b", 0)
            true
        } catch (_: Exception) { false }

        if (!isStandardInstalled && !isBusinessInstalled) {
            return@withContext "NOT_INSTALLED: WhatsApp is not installed on this device. Please install WhatsApp from the Google Play Store."
        }

        val isRawNumber = resolvedName.replace(Regex("[^0-9+]"), "").length >= 3 &&
                resolvedName.matches(Regex("^[0-9+\\-*#\\s()]+$"))

        if (!isRawNumber) {
            val hasContactsPermission = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_CONTACTS
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasContactsPermission) {
                return@withContext "PERMISSION_DENIED: READ_CONTACTS permission is required to find '$resolvedName'. Please grant Contacts permission in Settings."
            }
        }

        val matches = if (isRawNumber) {
            listOf(Pair(resolvedName.trim(), resolvedName.replace(Regex("[^0-9+]"), "")))
        } else {
            findContacts(resolvedName)
        }

        if (matches.isEmpty()) {
            return@withContext "NOT_FOUND: Could not find a contact matching '$resolvedName' to open WhatsApp."
        }

        if (matches.size > 1 && !isRawNumber) {
            val summary = matches.take(3).joinToString("; ") { "${it.first} (${it.second})" }
            return@withContext "AMBIGUOUS: Multiple contacts found for '$resolvedName': $summary. Please specify which contact you want to message."
        }

        val target = matches.first()
        val displayName = target.first
        val phoneNumber = target.second
        updateLastActiveContact(displayName)
        val cleanNumber = phoneNumber.replace(Regex("[^0-9+]"), "")

        val targetPackage = if (isStandardInstalled) "com.whatsapp" else "com.whatsapp.w4b"

        return@withContext try {
            val uri = Uri.parse("https://api.whatsapp.com/send?phone=$cleanNumber&text=" + Uri.encode(message))
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage(targetPackage)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "SUCCESS: WhatsApp chat opened for $displayName with message draft: \"$message\". Tap Send in WhatsApp to deliver."
        } catch (e: Exception) {
            try {
                // Fallback without package lock if specific intent failed
                val fallbackUri = Uri.parse("https://api.whatsapp.com/send?phone=$cleanNumber&text=" + Uri.encode(message))
                val fallbackIntent = Intent(Intent.ACTION_VIEW, fallbackUri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(fallbackIntent)
                "SUCCESS: WhatsApp chat opened for $displayName with message draft: \"$message\". Tap Send in WhatsApp to deliver."
            } catch (e2: Exception) {
                "ERROR: WhatsApp could not be opened: ${e2.message}"
            }
        }
    }

    /**
     * Screen Understanding / Screen Analysis tool implementation:
     * - Checks if ScreenCaptureManager is actively sharing
     * - Captures current visible frame and returns status for Gemini analysis
     */
    fun describeScreenContent(): String {
        android.util.Log.i("RAFEL_SCREEN_TRACE", "Stage 1: Screen-capture permission and projection active state check.")
        val screenManager = ScreenCaptureManager.getInstance(context)
        val isSharing = screenManager.isSharingFlow.value
        android.util.Log.i("RAFEL_SCREEN_TRACE", "Stage 1 result: isSharing=$isSharing")
        if (!isSharing) {
            android.util.Log.w("RAFEL_SCREEN_TRACE", "Stage 1 failed: Screen sharing is currently OFF.")
            return "SCREEN_SHARE_INACTIVE: Screen sharing is currently OFF. Please grant consent to enable live screen understanding."
        }

        android.util.Log.i("RAFEL_SCREEN_TRACE", "Stage 2: Capturing fresh frame...")
        val frameBase64 = screenManager.captureCurrentFrame()
        if (frameBase64.isNullOrBlank()) {
            android.util.Log.e("RAFEL_SCREEN_TRACE", "Stage 2 failed: Captured frame is null or blank.")
            return "ERROR: Could not capture screen frame from active projection."
        }
        android.util.Log.i("RAFEL_SCREEN_TRACE", "Stage 2 success: Base64 length = ${frameBase64.length} chars.")

        android.util.Log.i("RAFEL_SCREEN_TRACE", "Stage 3: Base64 decoding/encoding validation...")
        val decodedBytes = try {
            android.util.Base64.decode(frameBase64, android.util.Base64.NO_WRAP)
        } catch (e: Exception) {
            android.util.Log.e("RAFEL_SCREEN_TRACE", "Stage 3 failed: Base64 decode error: ${e.message}")
            null
        }
        if (decodedBytes == null || decodedBytes.isEmpty()) {
            android.util.Log.e("RAFEL_SCREEN_TRACE", "Stage 3 failed: Decoded JPEG bytes empty or invalid.")
            return "ERROR: Screen frame decoding failed."
        }
        android.util.Log.i("RAFEL_SCREEN_TRACE", "Stage 3 success: JPEG byte count = ${decodedBytes.size} bytes.")

        android.util.Log.i("RAFEL_SCREEN_TRACE", "Stage 4: Checking active Gemini Live session and setup-complete state...")
        val service = com.example.RafelForegroundService.activeService
        val liveSession = service?.liveSessionManager
        val isConnected = liveSession?.isConnected() == true
        android.util.Log.i("RAFEL_SCREEN_TRACE", "Stage 4 state: serviceExists=${service != null}, sessionExists=${liveSession != null}, connected=$isConnected")

        if (liveSession == null || !isConnected) {
            android.util.Log.e("RAFEL_SCREEN_TRACE", "Stage 4 failed: Gemini Live session not connected or setup incomplete.")
            return "ERROR: Gemini Live session is not connected or setup is incomplete. Please ensure Rafel is connected."
        }

        android.util.Log.i("RAFEL_SCREEN_TRACE", "Stage 5: Preparing exact image-input message type (realtimeInput.mediaChunks mimeType=image/jpeg)...")
        android.util.Log.i("RAFEL_SCREEN_TRACE", "Stage 5 ready: Sending image payload of size ${frameBase64.length} chars over WebSocket.")

        android.util.Log.i("RAFEL_SCREEN_TRACE", "Stage 6: Initiating WebSocket image frame send...")
        try {
            liveSession.sendImageFrame(frameBase64)
            android.util.Log.i("RAFEL_SCREEN_TRACE", "Stage 6 success: WebSocket image frame sent.")
        } catch (e: Exception) {
            android.util.Log.e("RAFEL_SCREEN_TRACE", "Stage 6 failed: WebSocket send threw exception: ${e.message}", e)
            return "ERROR: Failed to transmit screen frame to Gemini: ${e.message}"
        }

        android.util.Log.i("RAFEL_SCREEN_TRACE", "Stage 7: Returning clean toolResponse so Gemini describes the sent frame.")
        return "SUCCESS: Screen frame captured and sent (${decodedBytes.size} bytes). Describe what is visible on the user's screen now."
    }

    fun findContacts(namePattern: String): List<Pair<String, String>> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return emptyList()
        }

        try {
            val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)

                val exactMatches = mutableListOf<Pair<String, String>>()
                val startsWithMatches = mutableListOf<Pair<String, String>>()
                val containsMatches = mutableListOf<Pair<String, String>>()

                val cleanPattern = java.text.Normalizer.normalize(namePattern, java.text.Normalizer.Form.NFC)
                    .lowercase(Locale.ROOT)
                    .replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                val searchWords = cleanPattern.split(" ").filter { it.isNotEmpty() }

                while (cursor.moveToNext()) {
                    val contactName = cursor.getString(nameIdx) ?: continue
                    val contactNum = cursor.getString(numIdx) ?: continue
                    val cleanContact = java.text.Normalizer.normalize(contactName, java.text.Normalizer.Form.NFC)
                        .lowercase(Locale.ROOT)
                        .replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]"), " ")
                        .replace(Regex("\\s+"), " ")
                        .trim()

                    if (cleanContact.isEmpty()) continue

                    if (cleanContact == cleanPattern) {
                        exactMatches.add(Pair(contactName, contactNum))
                    } else if (cleanPattern.isNotEmpty() && cleanContact.startsWith(cleanPattern)) {
                        startsWithMatches.add(Pair(contactName, contactNum))
                    } else if (searchWords.isNotEmpty() && searchWords.all { cleanContact.contains(it) }) {
                        containsMatches.add(Pair(contactName, contactNum))
                    }
                }

                if (exactMatches.isNotEmpty()) return exactMatches.distinctBy { it.second }
                if (startsWithMatches.isNotEmpty()) return startsWithMatches.distinctBy { it.second }
                if (containsMatches.isNotEmpty()) return containsMatches.distinctBy { it.second }
            }
        } catch (e: Exception) {
            RafelLogger.logError("Error reading contacts: ${e.message}")
        }
        return emptyList()
    }

    suspend fun openApp(appName: String): String {
        return com.example.tools.AppLauncherTool(context).launchApp(appName).toAiResponse()
    }

    fun searchYouTube(query: String): String {
        return try {
            val appIntent = Intent(Intent.ACTION_SEARCH).apply {
                setPackage("com.google.android.youtube")
                putExtra("query", query)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(appIntent)
                "Searched YouTube for '$query'."
            } catch (e: Exception) {
                val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(query))).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(webIntent)
                "Opened YouTube search in browser for '$query'."
            }
        } catch (e: Exception) {
            "Unable to search YouTube: ${e.message}"
        }
    }

    fun openCamera(): String {
        return try {
            val intent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Camera opened."
        } catch (e: Exception) {
            "Unable to open camera: ${e.message}"
        }
    }

    fun openGallery(): String {
        return try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                type = "image/*"
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Opened photo gallery."
        } catch (e: Exception) {
            try {
                val fallbackIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "image/*"
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(fallbackIntent)
                "Opened photo picker."
            } catch (e2: Exception) {
                "Unable to open gallery: ${e2.message}"
            }
        }
    }

    fun openSystemSettings(settingType: String): String {
        val action = when (settingType.lowercase().trim()) {
            "wifi", "wi-fi", "internet" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth", "bt" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display", "screen", "brightness" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound", "volume", "audio" -> Settings.ACTION_SOUND_SETTINGS
            "battery", "power" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "notification", "notifications" -> Settings.ACTION_APP_NOTIFICATION_SETTINGS
            "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            "default_apps", "assistant" -> Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }

        return try {
            val intent = Intent(action).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (action == Settings.ACTION_APP_NOTIFICATION_SETTINGS) {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                }
            }
            context.startActivity(intent)
            "Opened ${settingType.replaceFirstChar { it.uppercase() }} settings."
        } catch (e: Exception) {
            "Unable to open settings: ${e.message}"
        }
    }

    suspend fun getCurrentLocation(): String = withContext(Dispatchers.IO) {
        val hasFine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasFine && !hasCoarse) {
            return@withContext "Location permission is not granted. Please allow Location in Rafel Settings."
        }

        try {
            val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val providers = locationManager.getProviders(true)
            var bestLocation: Location? = null

            for (provider in providers) {
                @Suppress("MissingPermission")
                val loc = locationManager.getLastKnownLocation(provider) ?: continue
                if (bestLocation == null || loc.accuracy < bestLocation.accuracy) {
                    bestLocation = loc
                }
            }

            if (bestLocation != null) {
                val lat = bestLocation.latitude
                val lon = bestLocation.longitude

                try {
                    val geocoder = Geocoder(context, Locale.getDefault())
                    @Suppress("DEPRECATION")
                    val addresses = geocoder.getFromLocation(lat, lon, 1)
                    if (!addresses.isNullOrEmpty()) {
                        val address: Address = addresses[0]
                        val locality = address.locality ?: address.subAdminArea ?: ""
                        val admin = address.adminArea ?: ""
                        val country = address.countryName ?: ""
                        val fullAddress = listOf(locality, admin, country).filter { it.isNotBlank() }.joinToString(", ")
                        return@withContext "You are currently near $fullAddress (Coordinates: ${String.format(Locale.US, "%.4f, %.4f", lat, lon)})."
                    }
                } catch (e: Exception) {
                    // Geocoder failed or offline
                }

                return@withContext "Your coordinates are: Latitude ${String.format(Locale.US, "%.4f", lat)}, Longitude ${String.format(Locale.US, "%.4f", lon)}."
            } else {
                return@withContext "Waiting for GPS satellite lock. Please ensure Location is enabled in device settings."
            }
        } catch (e: Exception) {
            return@withContext "Error fetching location: ${e.message}"
        }
    }

    fun openMaps(destination: String): String {
        return try {
            val uri = Uri.parse("geo:0,0?q=" + Uri.encode(destination))
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage("com.google.android.apps.maps")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(intent)
                "Opened Google Maps navigating to '$destination'."
            } catch (e: Exception) {
                val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/search/?api=1&query=" + Uri.encode(destination))).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(browserIntent)
                "Opened Maps in browser for '$destination'."
            }
        } catch (e: Exception) {
            "Unable to open navigation: ${e.message}"
        }
    }

    fun addCalendarEvent(title: String, description: String = "", beginTimeMillis: Long = System.currentTimeMillis() + 3600000): String {
        return try {
            val intent = Intent(Intent.ACTION_INSERT).apply {
                data = CalendarContract.Events.CONTENT_URI
                putExtra(CalendarContract.Events.TITLE, title)
                putExtra(CalendarContract.Events.DESCRIPTION, description)
                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, beginTimeMillis)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Opened calendar to create event: '$title'."
        } catch (e: Exception) {
            "Unable to add calendar event: ${e.message}"
        }
    }

    fun adjustVolume(direction: String): String {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = AudioManager.STREAM_MUSIC
        return try {
            when (direction.lowercase().trim()) {
                "up", "raise", "increase" -> {
                    audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    "Volume increased."
                }
                "down", "lower", "decrease" -> {
                    audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    "Volume decreased."
                }
                "mute" -> {
                    audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                    "Volume muted."
                }
                "unmute" -> {
                    audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                    "Volume unmuted."
                }
                "max" -> {
                    val max = audioManager.getStreamMaxVolume(stream)
                    audioManager.setStreamVolume(stream, max, AudioManager.FLAG_SHOW_UI)
                    "Volume set to maximum."
                }
                else -> "Unknown volume command. Use up, down, mute, or max."
            }
        } catch (e: Exception) {
            "Failed to adjust volume: ${e.message}"
        }
    }

    fun performAccessibilityAction(actionType: String, targetText: String? = null): String {
        val service = RafelAccessibilityService.instance
            ?: return "Accessibility Service is OFF. Turn ON 'Rafel Automation' in Android Accessibility Settings."

        return when (actionType.lowercase().trim()) {
            "click" -> {
                if (targetText.isNullOrBlank()) return "Missing target text to click."
                val success = RafelAccessibilityService.clickTextOnScreen(targetText)
                if (success) "Clicked '$targetText' on screen." else "Could not find '$targetText' on current screen."
            }
            "back" -> {
                val success = service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                if (success) "Navigated back." else "Failed to navigate back."
            }
            "home" -> {
                val success = service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
                if (success) "Navigated to home screen." else "Failed to navigate home."
            }
            "recents" -> {
                val success = service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS)
                if (success) "Opened recent apps." else "Failed to open recent apps."
            }
            "notifications" -> {
                val success = service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                if (success) "Opened notification drawer." else "Failed to open notifications."
            }
            "quick_settings" -> {
                val success = service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                if (success) "Opened quick settings." else "Failed to open quick settings."
            }
            "scroll_up", "scroll_down" -> RafelAccessibilityService.performNavigationOrScroll(actionType)
            else -> "Unknown accessibility action '$actionType'."
        }
    }

    fun sendGmail(recipientEmail: String, subject: String, body: String): String {
        return try {
            val mailtoUri = Uri.parse("mailto:${Uri.encode(recipientEmail.trim())}?subject=${Uri.encode(subject)}&body=${Uri.encode(body)}")
            val gmailIntent = Intent(Intent.ACTION_SENDTO, mailtoUri).apply {
                setPackage("com.google.android.gm")
                putExtra(Intent.EXTRA_EMAIL, arrayOf(recipientEmail.trim()))
                putExtra(Intent.EXTRA_SUBJECT, subject)
                putExtra(Intent.EXTRA_TEXT, body)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(gmailIntent)
                "SUCCESS: Opened Gmail compose screen for $recipientEmail with subject '$subject'. Tap Send in Gmail to deliver."
            } catch (_: Exception) {
                val fallbackIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${Uri.encode(recipientEmail.trim())}")).apply {
                    putExtra(Intent.EXTRA_EMAIL, arrayOf(recipientEmail.trim()))
                    putExtra(Intent.EXTRA_SUBJECT, subject)
                    putExtra(Intent.EXTRA_TEXT, body)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(fallbackIntent)
                "SUCCESS: Opened email composer for $recipientEmail with subject '$subject'. Tap Send in your email app."
            }
        } catch (e: Exception) {
            "Unable to open email composer: ${e.message}"
        }
    }

    fun setVolumePercent(percent: Int): String {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = AudioManager.STREAM_MUSIC
        return try {
            val clamped = percent.coerceIn(0, 100)
            val max = audioManager.getStreamMaxVolume(stream)
            val targetVol = Math.round((clamped / 100.0) * max).toInt().coerceIn(0, max)
            audioManager.setStreamVolume(stream, targetVol, AudioManager.FLAG_SHOW_UI)
            "Volume set to $clamped% ($targetVol/$max)."
        } catch (e: Exception) {
            "Failed to set volume percent: ${e.message}"
        }
    }

    fun getSimCardInfo(): String {
        val hasPhoneState = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasPhoneState) {
            return "SIM_INFO: READ_PHONE_STATE permission not granted. Using default SIM."
        }

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                val subManager = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? android.telephony.SubscriptionManager
                @Suppress("MissingPermission")
                val subs = subManager?.activeSubscriptionInfoList
                if (!subs.isNullOrEmpty()) {
                    val info = subs.joinToString(", ") { sub ->
                        "SIM ${sub.simSlotIndex + 1}: ${sub.carrierName ?: sub.displayName ?: "Active"}"
                    }
                    "Active SIM cards (${subs.size}): $info"
                } else {
                    "1 active default SIM detected."
                }
            } else {
                "Default SIM active."
            }
        } catch (e: Exception) {
            "Default SIM active (${e.message})."
        }
    }

    fun setBrightness(level: Int): String {
        val clamped = level.coerceIn(0, 100)
        val systemBrightness = Math.round((clamped / 100.0) * 255).toInt().coerceIn(0, 255)
        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.System.canWrite(context)) {
                Settings.System.putInt(
                    context.contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                )
                Settings.System.putInt(
                    context.contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS,
                    systemBrightness
                )
                "Screen brightness set to $clamped%."
            } else {
                openSystemSettings("display")
                "Opened Display settings to adjust brightness to $clamped% (Modify System Settings permission not granted)."
            }
        } catch (e: Exception) {
            openSystemSettings("display")
            "Opened Display settings to adjust brightness."
        }
    }

    fun playMedia(query: String): String {
        return try {
            val mediaIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                putExtra(android.app.SearchManager.QUERY, query)
                putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (mediaIntent.resolveActivity(context.packageManager) != null) {
                context.startActivity(mediaIntent)
                "Playing '$query'."
            } else {
                searchYouTube(query)
            }
        } catch (_: Exception) {
            searchYouTube(query)
        }
    }

    /**
     * Capability 1A: Set an alarm using Android AlarmClock provider.
     */
    fun setAlarm(
        hour: Int,
        minute: Int,
        label: String? = null,
        days: List<Int>? = null
    ): String {
        val safeHour = hour.coerceIn(0, 23)
        val safeMinute = minute.coerceIn(0, 59)
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, safeHour)
                putExtra(AlarmClock.EXTRA_MINUTES, safeMinute)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                if (!label.isNullOrBlank()) {
                    putExtra(AlarmClock.EXTRA_MESSAGE, label.trim())
                }
                if (!days.isNullOrEmpty()) {
                    putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, ArrayList(days))
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            val timeStr = String.format(Locale.US, "%02d:%02d", safeHour, safeMinute)
            val labelSuffix = if (!label.isNullOrBlank()) " for '${label.trim()}'" else ""
            "SUCCESS: Alarm set for $timeStr$labelSuffix."
        } catch (e: android.content.ActivityNotFoundException) {
            "ERROR: No Clock app found on device to set alarm."
        } catch (e: Exception) {
            "ERROR: Unable to set alarm: ${e.message}"
        }
    }

    /**
     * Capability 1B: Set a countdown timer using Android AlarmClock provider.
     */
    fun setTimer(seconds: Int, label: String? = null): String {
        val safeSeconds = seconds.coerceAtLeast(1)
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, safeSeconds)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                if (!label.isNullOrBlank()) {
                    putExtra(AlarmClock.EXTRA_MESSAGE, label.trim())
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            val durationLabel = if (safeSeconds >= 60 && safeSeconds % 60 == 0) {
                "${safeSeconds / 60} minute(s)"
            } else {
                "$safeSeconds second(s)"
            }
            val labelSuffix = if (!label.isNullOrBlank()) " (${label.trim()})" else ""
            "SUCCESS: Timer started for $durationLabel$labelSuffix."
        } catch (e: android.content.ActivityNotFoundException) {
            "ERROR: No Clock app found on device to set timer."
        } catch (e: Exception) {
            "ERROR: Unable to set timer: ${e.message}"
        }
    }

    /**
     * Capability 2A: Toggle or open core device settings (dnd, silent, bluetooth, wifi, hotspot, autorotate).
     */
    fun toggleDeviceSetting(setting: String, state: String): String {
        val normSetting = setting.lowercase(Locale.ROOT).trim()
        val normState = state.lowercase(Locale.ROOT).trim()
        val enable = normState in listOf("on", "enable", "enabled", "true", "start", "chalu")

        return when (normSetting) {
            "dnd", "do_not_disturb", "do not disturb" -> {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                if (nm == null) {
                    openSystemSettings("notification")
                    return "Opened Notification settings."
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !nm.isNotificationPolicyAccessGranted) {
                    return try {
                        val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(intent)
                        "PERMISSION_REQUIRED: Opened Do Not Disturb access settings. Please allow Rafel to toggle DND."
                    } catch (e: Exception) {
                        openSystemSettings("sound")
                        "Opened Sound settings to manage Do Not Disturb."
                    }
                }
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        nm.setInterruptionFilter(
                            if (enable) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                            else NotificationManager.INTERRUPTION_FILTER_ALL
                        )
                    }
                    "SUCCESS: Do Not Disturb turned ${if (enable) "ON" else "OFF"}."
                } catch (e: Exception) {
                    "ERROR: Could not change Do Not Disturb mode: ${e.message}"
                }
            }

            "silent", "ring", "ringer" -> {
                val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    ?: return "ERROR: Audio service unavailable."
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && nm != null && !nm.isNotificationPolicyAccessGranted && enable) {
                    return try {
                        audioManager.ringerMode = AudioManager.RINGER_MODE_VIBRATE
                        "SUCCESS: Phone switched to Vibrate mode (grant DND access for full Silent)."
                    } catch (_: Exception) {
                        val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(intent)
                        "PERMISSION_REQUIRED: Opened DND access settings so Rafel can enable Silent mode."
                    }
                }
                try {
                    audioManager.ringerMode = if (enable) AudioManager.RINGER_MODE_SILENT else AudioManager.RINGER_MODE_NORMAL
                    "SUCCESS: Phone ringer set to ${if (enable) "Silent" else "Normal"} mode."
                } catch (se: SecurityException) {
                    openSystemSettings("sound")
                    "Opened Sound settings to change ringer mode."
                }
            }

            "bluetooth", "bt" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    openSystemSettings("bluetooth")
                    "SUCCESS: Opened Bluetooth settings so you can turn Bluetooth ${if (enable) "ON" else "OFF"}."
                } else {
                    val hasBtPerm = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                    val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                    @Suppress("DEPRECATION")
                    val adapter = btManager?.adapter
                    if (hasBtPerm && adapter != null) {
                        try {
                            @Suppress("DEPRECATION", "MissingPermission")
                            val ok = if (enable) adapter.enable() else adapter.disable()
                            if (ok) {
                                "SUCCESS: Bluetooth turned ${if (enable) "ON" else "OFF"}."
                            } else {
                                openSystemSettings("bluetooth")
                                "Opened Bluetooth settings."
                            }
                        } catch (_: Exception) {
                            openSystemSettings("bluetooth")
                            "Opened Bluetooth settings."
                        }
                    } else {
                        openSystemSettings("bluetooth")
                        "Opened Bluetooth settings."
                    }
                }
            }

            "wifi", "wi-fi" -> {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val panelIntent = Intent(Settings.Panel.ACTION_WIFI).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        if (panelIntent.resolveActivity(context.packageManager) != null) {
                            context.startActivity(panelIntent)
                            return "SUCCESS: Opened Wi-Fi quick control panel."
                        }
                    }
                } catch (_: Exception) {}
                openSystemSettings("wifi")
            }

            "hotspot", "tethering" -> {
                try {
                    val tetherIntent = Intent(Intent.ACTION_MAIN).apply {
                        setClassName("com.android.settings", "com.android.settings.TetherSettings")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (tetherIntent.resolveActivity(context.packageManager) != null) {
                        context.startActivity(tetherIntent)
                        return "SUCCESS: Opened Hotspot & Tethering settings."
                    }
                } catch (_: Exception) {}
                try {
                    val wirelessIntent = Intent(Settings.ACTION_WIRELESS_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(wirelessIntent)
                    "SUCCESS: Opened Network & Hotspot settings."
                } catch (e: Exception) {
                    openSystemSettings("main")
                }
            }

            "autorotate", "auto_rotate", "auto-rotate", "rotate", "rotation" -> {
                try {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.System.canWrite(context)) {
                        Settings.System.putInt(
                            context.contentResolver,
                            Settings.System.ACCELEROMETER_ROTATION,
                            if (enable) 1 else 0
                        )
                        "SUCCESS: Auto-rotate turned ${if (enable) "ON" else "OFF"}."
                    } else {
                        openSystemSettings("display")
                        "Opened Display settings to change Auto-rotate (Modify System Settings permission not granted)."
                    }
                } catch (e: Exception) {
                    openSystemSettings("display")
                    "Opened Display settings to change Auto-rotate."
                }
            }

            else -> openSystemSettings(normSetting)
        }
    }

    /**
     * Capability 2B: Control active media playback via standard Media KeyEvents.
     */
    fun controlMedia(action: String): String {
        val norm = action.lowercase(Locale.ROOT).trim()
        val keyCode = when (norm) {
            "pause", "play", "resume", "play_pause", "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next", "skip", "forward" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev", "back" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return "ERROR: Unknown media action '$action'. Use pause, play, resume, next, previous, or stop."
        }
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return "ERROR: Audio service unavailable."

        return try {
            val downEvent = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
            val upEvent = KeyEvent(KeyEvent.ACTION_UP, keyCode)
            audioManager.dispatchMediaKeyEvent(downEvent)
            audioManager.dispatchMediaKeyEvent(upEvent)
            when (norm) {
                "pause" -> "SUCCESS: Paused media playback."
                "play", "resume" -> "SUCCESS: Resumed media playback."
                "next", "skip", "forward" -> "SUCCESS: Skipped to next track."
                "previous", "prev", "back" -> "SUCCESS: Returned to previous track."
                "stop" -> "SUCCESS: Stopped media playback."
                else -> "SUCCESS: Media command '$norm' dispatched."
            }
        } catch (e: Exception) {
            "ERROR: Could not control media playback: ${e.message}"
        }
    }

    /**
     * Capability 3: Read real-time battery, storage, and network status.
     */
    fun getDeviceStatus(type: String = "all"): String {
        val norm = type.lowercase(Locale.ROOT).trim().ifBlank { "all" }
        val parts = mutableListOf<String>()

        if (norm == "battery" || norm == "all") {
            parts.add(readBatteryStatus())
        }
        if (norm == "storage" || norm == "all") {
            parts.add(readStorageStatus())
        }
        if (norm == "network" || norm == "all") {
            parts.add(readNetworkStatus())
        }
        if (parts.isEmpty()) {
            parts.add(readBatteryStatus())
            parts.add(readStorageStatus())
            parts.add(readNetworkStatus())
        }
        return "DEVICE_STATUS:\n${parts.joinToString("\n")}"
    }

    private fun readBatteryStatus(): String {
        return try {
            val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val pctFromIntent = if (batteryIntent != null) {
                val level = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = batteryIntent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt() else -1
            } else -1
            val pctFromBm = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            val pct = when {
                pctFromIntent in 0..100 -> pctFromIntent
                pctFromBm in 0..100 -> pctFromBm
                else -> -1
            }
            val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            val pctLabel = if (pct >= 0) "$pct%" else "Unknown"
            val chargeLabel = if (charging) "Charging" else "Discharging"
            "Battery: $pctLabel ($chargeLabel)"
        } catch (e: Exception) {
            "Battery: Unavailable (${e.message})"
        }
    }

    private fun readStorageStatus(): String {
        return try {
            val stat = StatFs(Environment.getDataDirectory().path)
            val availBytes = stat.availableBytes
            val totalBytes = stat.totalBytes
            val availGb = availBytes / (1024.0 * 1024.0 * 1024.0)
            val totalGb = totalBytes / (1024.0 * 1024.0 * 1024.0)
            String.format(Locale.US, "Storage: %.1f GB free of %.1f GB", availGb, totalGb)
        } catch (e: Exception) {
            "Storage: Unavailable (${e.message})"
        }
    }

    private fun readNetworkStatus(): String {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return "Network: Unavailable"
            val activeNetwork = cm.activeNetwork
            val caps = if (activeNetwork != null) cm.getNetworkCapabilities(activeNetwork) else null
            if (caps == null) {
                "Network: Offline"
            } else when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Network: Connected via Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Network: Connected via Ethernet"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> {
                    val cellLabel = resolveCellularGeneration()
                    "Network: Connected via $cellLabel"
                }
                else -> "Network: Online"
            }
        } catch (e: Exception) {
            "Network: Unknown (${e.message})"
        }
    }

    private fun resolveCellularGeneration(): String {
        return try {
            val hasPhoneState = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_PHONE_STATE
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasPhoneState) return "Mobile Data"
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return "Mobile Data"
            @Suppress("MissingPermission")
            val netType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) tm.dataNetworkType else tm.networkType
            when (netType) {
                TelephonyManager.NETWORK_TYPE_NR -> "5G Cellular"
                TelephonyManager.NETWORK_TYPE_LTE -> "4G LTE Cellular"
                TelephonyManager.NETWORK_TYPE_HSPAP,
                TelephonyManager.NETWORK_TYPE_HSPA,
                TelephonyManager.NETWORK_TYPE_UMTS -> "3G Cellular"
                else -> "Mobile Data"
            }
        } catch (_: Exception) {
            "Mobile Data"
        }
    }

    /**
     * Capability 5: Screen text extraction & navigation gestures.
     */
    fun readScreenText(): String = RafelAccessibilityService.readVisibleScreenText()

    fun accessibilityGesture(action: String): String = RafelAccessibilityService.performNavigationOrScroll(action)

    /**
     * Capability 7: Read recent call logs and store the latest named caller for follow-up context.
     */
    suspend fun getRecentCalls(filter: String? = "all", limit: Int = 5): String = withContext(Dispatchers.IO) {
        val hasCallLog = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CALL_LOG
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasCallLog) {
            return@withContext "PERMISSION_DENIED: READ_CALL_LOG permission is required to check recent calls. Please grant Call Logs permission in Settings."
        }

        val normFilter = filter?.lowercase(Locale.ROOT)?.trim().orEmpty().ifBlank { "all" }
        val safeLimit = limit.coerceIn(1, 20)
        val selection = when (normFilter) {
            "missed" -> "${CallLog.Calls.TYPE} = ${CallLog.Calls.MISSED_TYPE}"
            "incoming" -> "${CallLog.Calls.TYPE} = ${CallLog.Calls.INCOMING_TYPE}"
            "outgoing" -> "${CallLog.Calls.TYPE} = ${CallLog.Calls.OUTGOING_TYPE}"
            else -> null
        }

        val entries = mutableListOf<String>()
        var latestNamedContact: String? = null
        val fmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())

        try {
            val projection = arrayOf(
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.NUMBER,
                CallLog.Calls.TYPE,
                CallLog.Calls.DATE
            )
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                selection,
                null,
                "${CallLog.Calls.DATE} DESC"
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(CallLog.Calls.CACHED_NAME)
                val numIdx = cursor.getColumnIndex(CallLog.Calls.NUMBER)
                val typeIdx = cursor.getColumnIndex(CallLog.Calls.TYPE)
                val dateIdx = cursor.getColumnIndex(CallLog.Calls.DATE)

                while (cursor.moveToNext() && entries.size < safeLimit) {
                    val cachedName = if (nameIdx >= 0) cursor.getString(nameIdx)?.trim() else null
                    val number = if (numIdx >= 0) cursor.getString(numIdx)?.trim() else null
                    val callTypeInt = if (typeIdx >= 0) cursor.getInt(typeIdx) else 0
                    val dateMs = if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L

                    val displayLabel = when {
                        !cachedName.isNullOrBlank() -> cachedName
                        !number.isNullOrBlank() -> number
                        else -> "Unknown"
                    }
                    if (latestNamedContact == null && !cachedName.isNullOrBlank()) {
                        latestNamedContact = cachedName
                    } else if (latestNamedContact == null && !number.isNullOrBlank()) {
                        latestNamedContact = number
                    }

                    val typeLabel = when (callTypeInt) {
                        CallLog.Calls.INCOMING_TYPE -> "Incoming"
                        CallLog.Calls.OUTGOING_TYPE -> "Outgoing"
                        CallLog.Calls.MISSED_TYPE -> "Missed"
                        CallLog.Calls.REJECTED_TYPE -> "Rejected"
                        else -> "Call"
                    }
                    val dateStr = if (dateMs > 0L) fmt.format(Date(dateMs)) else "Recent"
                    entries.add("${entries.size + 1}. $displayLabel ($typeLabel, $dateStr)")
                }
            }
        } catch (e: Exception) {
            RafelLogger.logError("Failed reading CallLog", e)
            return@withContext "ERROR: Could not read call logs: ${e.message}"
        }

        if (!latestNamedContact.isNullOrBlank()) {
            updateLastActiveContact(latestNamedContact)
        }

        if (entries.isEmpty()) {
            "EMPTY: No ${if (normFilter == "all") "recent" else normFilter} calls found."
        } else {
            "RECENT_CALLS ($normFilter):\n${entries.joinToString("\n")}"
        }
    }

    fun setDrivingMode(enabled: Boolean): String {
        VoiceConfig.setDrivingModeEnabled(context, enabled)
        return if (enabled) {
            "SUCCESS: Driving / Bike Mode ON. Incoming messages and calls will be announced hands-free."
        } else {
            "SUCCESS: Driving / Bike Mode OFF."
        }
    }

    fun readClipboard(): String {
        return when (val res = ClipboardHelper.readClipboard(context)) {
            is ClipboardReadResult.Success -> "CLIPBOARD_TEXT: ${res.text}"
            is ClipboardReadResult.Empty -> "CLIPBOARD_EMPTY: Clipboard me abhi koi text nahi hai."
            is ClipboardReadResult.Restricted -> "CLIPBOARD_RESTRICTED: ${res.reason}"
        }
    }

    fun writeClipboard(text: String): String {
        return ClipboardHelper.writeClipboard(context, text)
    }

    fun deepLinkAction(app: String, action: String = "search", query: String): String {
        return AppLauncherTool(context).deepLinkAction(app, action, query)
    }

    fun getTodayCalendarSummary(): String {
        val hasCalendar = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CALENDAR
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasCalendar) {
            return "Calendar: Permission not granted (grant Read Calendar for schedule)."
        }
        return try {
            val now = System.currentTimeMillis()
            val endCal = Calendar.getInstance().apply {
                timeInMillis = now
                set(Calendar.HOUR_OF_DAY, 23)
                set(Calendar.MINUTE, 59)
                set(Calendar.SECOND, 59)
            }
            val projection = arrayOf(
                CalendarContract.Events.TITLE,
                CalendarContract.Events.DTSTART
            )
            val selection = "${CalendarContract.Events.DTSTART} >= ? AND ${CalendarContract.Events.DTSTART} <= ? AND ${CalendarContract.Events.DELETED} != 1"
            val selectionArgs = arrayOf(now.toString(), endCal.timeInMillis.toString())
            val events = mutableListOf<String>()
            val timeFmt = SimpleDateFormat("hh:mm a", Locale.getDefault())
            context.contentResolver.query(
                CalendarContract.Events.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                "${CalendarContract.Events.DTSTART} ASC"
            )?.use { cursor ->
                val titleIdx = cursor.getColumnIndex(CalendarContract.Events.TITLE)
                val startIdx = cursor.getColumnIndex(CalendarContract.Events.DTSTART)
                while (cursor.moveToNext() && events.size < 5) {
                    val title = if (titleIdx >= 0) cursor.getString(titleIdx)?.trim() else null
                    val startMs = if (startIdx >= 0) cursor.getLong(startIdx) else 0L
                    if (!title.isNullOrBlank()) {
                        val tStr = if (startMs > 0L) timeFmt.format(Date(startMs)) else "Today"
                        events.add("$title ($tStr)")
                    }
                }
            }
            if (events.isEmpty()) {
                "Calendar: Aaj koi upcoming event nahi hai."
            } else {
                "Calendar (${events.size}): ${events.joinToString("; ")}"
            }
        } catch (e: Exception) {
            "Calendar: Unavailable (${e.message})"
        }
    }

    suspend fun getDailyBriefing(): String = withContext(Dispatchers.IO) {
        val calendarSummary = getTodayCalendarSummary()
        val reminders = runCatching {
            RafelMemoryDatabase.getInstance(context).memoryDao()
                .getUpcomingReminders(System.currentTimeMillis())
        }.getOrDefault(emptyList())
        val reminderSummary = if (reminders.isEmpty()) {
            "Reminders: Koi pending reminder nahi hai."
        } else {
            val fmt = SimpleDateFormat("hh:mm a", Locale.getDefault())
            "Reminders (${reminders.size}): " + reminders.take(4).joinToString("; ") {
                "${it.title} (${fmt.format(Date(it.triggerAtMillis))})"
            }
        }
        val unreadMsgs = RafelNotificationListenerService.getRecentMessages(limit = 3)
        val msgSummary = if (unreadMsgs.isEmpty()) {
            "Messages: Koi naya unread message nahi hai."
        } else {
            "Unread Messages (${unreadMsgs.size}): " + unreadMsgs.joinToString("; ") {
                "${it.senderName} (${it.platform.displayName}): ${it.previewText.take(45)}"
            }
        }
        val battery = readBatteryStatus()
        val network = readNetworkStatus()
        val isOnline = !network.contains("Offline", ignoreCase = true)
        val weatherHint = if (isOnline) {
            "Weather: Online — agar aaj ka mausam jaanna hai to Google Search se live weather bata sakti hoon."
        } else {
            "Weather: Offline mode — live weather check karne ke liye internet chahiye."
        }
        "DAILY_BRIEFING:\n- $calendarSummary\n- $reminderSummary\n- $msgSummary\n- $battery | $network\n- $weatherHint"
    }
}
