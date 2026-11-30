package com.example.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.lang.ref.WeakReference

/**
 * Accessibility Service for Rafel Assistant.
 * Provides accessibility capabilities for screen navigation.
 * Note: Automated sending of messages without explicit user tap is disabled by design.
 * Message preview is shown and the user must manually tap Send in WhatsApp / messaging apps.
 */
class RafelAccessibilityService : AccessibilityService() {

    companion object {
        // Disabled: No automatic message sending or auto-clicking
        val shouldAutoClick = false
        var targetAppName = "whatsapp"
        @Volatile
        private var instanceRef: WeakReference<RafelAccessibilityService>? = null

        val instance: RafelAccessibilityService?
            get() = instanceRef?.get()

        fun dispatchGestureClick(x: Float, y: Float): Boolean {
            val inst = instance ?: return false
            val path = Path()
            path.moveTo(x, y)
            path.lineTo(x, y)

            val builder = GestureDescription.Builder()
            builder.addStroke(GestureDescription.StrokeDescription(path, 0, 50))
            val gesture = builder.build()

            return inst.dispatchGesture(gesture, null, null)
        }

        fun clickTextOnScreen(text: String): Boolean {
            val inst = instance ?: return false
            val root = inst.rootInActiveWindow ?: return false
            val nodes = root.findAccessibilityNodeInfosByText(text)
            for (node in nodes) {
                var current: AccessibilityNodeInfo? = node
                while (current != null) {
                    val bounds = Rect()
                    current.getBoundsInScreen(bounds)
                    if (!bounds.isEmpty && (current.isClickable || current == node)) {
                        val x = bounds.centerX().toFloat()
                        val y = bounds.centerY().toFloat()
                        if (dispatchGestureClick(x, y)) return true
                    }
                    current = current.parent
                }
            }
            return false
        }

        fun hasTextOnScreen(text: String): Boolean {
            val inst = instance ?: return false
            val root = inst.rootInActiveWindow ?: return false
            val matches = root.findAccessibilityNodeInfosByText(text)
            if (matches.any { it.isVisibleToUser }) return true
            val visibleDump = extractTextFromNode(root)
            return visibleDump.contains(text, ignoreCase = true)
        }

        suspend fun waitForTextOnScreen(text: String, timeoutMs: Long = 3000L): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(300L, 15000L)
            while (System.currentTimeMillis() <= deadline) {
                if (hasTextOnScreen(text)) return true
                kotlinx.coroutines.delay(250L)
            }
            return false
        }

        fun typeTextOnScreen(text: String): Boolean {
            val inst = instance ?: return false
            val root = inst.rootInActiveWindow ?: return false
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: findFirstEditableNode(root, 0)
                ?: return false
            val args = android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }

        private fun findFirstEditableNode(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (node == null || depth > 25) return null
            if (node.isEditable && node.isVisibleToUser && !node.isPassword) return node
            for (i in 0 until node.childCount) {
                val found = findFirstEditableNode(node.getChild(i), depth + 1)
                if (found != null) return found
            }
            return null
        }

        /**
         * Reads visible text from the active window without MediaProjection,
         * explicitly excluding password fields (`isPassword == true`).
         */
        fun readVisibleScreenText(): String {
            val inst = instance
                ?: return "ACCESSIBILITY_OFF: Accessibility Service is OFF. Turn ON 'Rafel Automation' in Android Accessibility Settings to read screen text."
            val root = inst.rootInActiveWindow
                ?: return "EMPTY: Active window content is currently unavailable."
            val extracted = extractTextFromNode(root)
            return if (extracted.isBlank()) {
                "EMPTY: No readable text found on the current screen."
            } else {
                "SCREEN_TEXT:\n$extracted"
            }
        }

        fun extractTextFromNode(root: AccessibilityNodeInfo?): String {
            if (root == null) return ""
            val lines = mutableListOf<String>()
            val seen = HashSet<String>()
            collectNodeText(root, lines, seen, depth = 0, maxChars = 3500, currentChars = intArrayOf(0))
            return lines.joinToString("\n")
        }

        private fun collectNodeText(
            node: AccessibilityNodeInfo?,
            out: MutableList<String>,
            seen: HashSet<String>,
            depth: Int,
            maxChars: Int,
            currentChars: IntArray
        ) {
            if (node == null || depth > 30 || currentChars[0] >= maxChars) return
            if (node.isPassword) return
            if (!node.isVisibleToUser) {
                // Still inspect children only if container itself isn't hiding everything; wait—skip invisible branches cleanly
                return
            }

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            for (candidate in listOf(text, desc)) {
                if (candidate.isNotBlank() && seen.add(candidate)) {
                    out.add(candidate)
                    currentChars[0] += candidate.length + 1
                    if (currentChars[0] >= maxChars) return
                }
            }

            val count = node.childCount
            for (i in 0 until count) {
                if (currentChars[0] >= maxChars) break
                val child = node.getChild(i)
                collectNodeText(child, out, seen, depth + 1, maxChars, currentChars)
            }
        }

        fun performNavigationOrScroll(action: String): String {
            val inst = instance
                ?: return "ACCESSIBILITY_OFF: Accessibility Service is OFF. Turn ON 'Rafel Automation' in Android Accessibility Settings."

            return when (action.lowercase().trim()) {
                "back" -> {
                    if (inst.performGlobalAction(GLOBAL_ACTION_BACK)) "SUCCESS: Navigated back."
                    else "ERROR: Failed to navigate back."
                }
                "home" -> {
                    if (inst.performGlobalAction(GLOBAL_ACTION_HOME)) "SUCCESS: Navigated to home screen."
                    else "ERROR: Failed to navigate home."
                }
                "recents" -> {
                    if (inst.performGlobalAction(GLOBAL_ACTION_RECENTS)) "SUCCESS: Opened recent apps."
                    else "ERROR: Failed to open recent apps."
                }
                "notifications" -> {
                    if (inst.performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)) "SUCCESS: Opened notification panel."
                    else "ERROR: Failed to open notification panel."
                }
                "quick_settings" -> {
                    if (inst.performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)) "SUCCESS: Opened quick settings."
                    else "ERROR: Failed to open quick settings."
                }
                "scroll_down", "down" -> performScroll(inst, forward = true)
                "scroll_up", "up" -> performScroll(inst, forward = false)
                else -> "ERROR: Unknown accessibility gesture '$action'."
            }
        }

        private fun performScroll(inst: AccessibilityService, forward: Boolean): String {
            val root = inst.rootInActiveWindow
            val nodeAction = if (forward) {
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            } else {
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }

            if (root != null) {
                val scrollable = findScrollableNode(root, depth = 0)
                if (scrollable != null && scrollable.performAction(nodeAction)) {
                    return if (forward) "SUCCESS: Scrolled down." else "SUCCESS: Scrolled up."
                }
                if (root.performAction(nodeAction)) {
                    return if (forward) "SUCCESS: Scrolled down." else "SUCCESS: Scrolled up."
                }
            }

            // Gesture swipe fallback for Compose/custom lists
            val metrics = inst.resources.displayMetrics
            val cx = metrics.widthPixels / 2f
            val startY = if (forward) metrics.heightPixels * 0.72f else metrics.heightPixels * 0.30f
            val endY = if (forward) metrics.heightPixels * 0.28f else metrics.heightPixels * 0.74f
            val path = Path().apply {
                moveTo(cx, startY)
                lineTo(cx, endY)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 260))
                .build()
            return if (inst.dispatchGesture(gesture, null, null)) {
                if (forward) "SUCCESS: Scrolled down." else "SUCCESS: Scrolled up."
            } else {
                "ERROR: Unable to scroll current screen."
            }
        }

        private fun findScrollableNode(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (node == null || depth > 25) return null
            if (node.isScrollable && node.isVisibleToUser) return node
            for (i in 0 until node.childCount) {
                val found = findScrollableNode(node.getChild(i), depth + 1)
                if (found != null) return found
            }
            return null
        }

        /**
         * Optional Send button tap ONLY when explicitly confirmed by the user (`confirmed == true`).
         */
        fun tapSendButtonIfConfirmed(confirmed: Boolean): String {
            if (!confirmed) {
                return "DENIED: Send button tap requires explicit user confirmation."
            }
            val inst = instance
                ?: return "ACCESSIBILITY_OFF: Accessibility Service is OFF."
            val root = inst.rootInActiveWindow
                ?: return "EMPTY: Active screen unavailable."
            val candidates = listOf("Send", "भेजें")
            for (label in candidates) {
                val nodes = root.findAccessibilityNodeInfosByText(label)
                for (node in nodes) {
                    if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return "SUCCESS: Tapped '$label' button as explicitly confirmed."
                    }
                    var parent = node.parent
                    while (parent != null) {
                        if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            return "SUCCESS: Tapped '$label' button as explicitly confirmed."
                        }
                        parent = parent.parent
                    }
                }
            }
            return "NOT_FOUND: Could not find a clickable Send button on screen."
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
        Log.d("RafelAccessibility", "Rafel Accessibility Service Connected")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instanceRef?.clear()
        instanceRef = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instanceRef?.clear()
        instanceRef = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Explicitly disabled: Automatic clicking of Send button in WhatsApp is disabled.
        // User must manually preview and tap Send to ensure safety and consent.
    }

    override fun onInterrupt() {
        Log.d("RafelAccessibility", "Rafel Accessibility Service Interrupted")
    }
}
