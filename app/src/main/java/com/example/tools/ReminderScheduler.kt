package com.example.tools

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.example.memory.MemoryManager
import com.example.voice.RafelLogger
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ReminderScheduler(private val context: Context) {

    private val appContext = context.applicationContext
    private val memoryManager = MemoryManager.getInstance(appContext)

    suspend fun saveNote(content: String): String {
        val clean = content.trim()
        if (clean.isBlank()) {
            return "ERROR: Note content cannot be empty."
        }
        val saved = memoryManager.saveNote(clean)
        return if (saved != null) {
            "SUCCESS: Note saved (id=${saved.id}): \"$clean\""
        } else {
            "ERROR: Could not save note."
        }
    }

    suspend fun getNotes(query: String? = null): String {
        val notes = memoryManager.getNotes(query)
        if (notes.isEmpty()) {
            return if (query.isNullOrBlank()) {
                "EMPTY: You don't have any saved notes yet."
            } else {
                "EMPTY: No notes found matching \"$query\"."
            }
        }
        val formatter = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())
        val formatted = notes.take(8).mapIndexed { idx, note ->
            "${idx + 1}. ${note.content} (${formatter.format(Date(note.createdAt))})"
        }.joinToString("\n")
        return "NOTES (${notes.size}):\n$formatted"
    }

    suspend fun scheduleReminder(
        title: String,
        triggerAtMillis: Long? = null,
        delayMinutes: Int? = null
    ): String {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank()) {
            return "ERROR: Please specify what to remind you about."
        }
        val now = System.currentTimeMillis()
        val resolvedTriggerMs = when {
            triggerAtMillis != null && triggerAtMillis > now -> triggerAtMillis
            delayMinutes != null && delayMinutes > 0 -> now + (delayMinutes * 60_000L)
            else -> now + (15 * 60_000L)
        }

        val entity = memoryManager.saveReminder(cleanTitle, resolvedTriggerMs)
            ?: return "ERROR: Could not persist reminder."

        val intent = Intent(appContext, ReminderReceiver::class.java).apply {
            putExtra(ReminderReceiver.EXTRA_REMINDER_ID, entity.id)
            putExtra(ReminderReceiver.EXTRA_REMINDER_TITLE, entity.title)
        }
        val requestCode = (entity.id % Int.MAX_VALUE).toInt()
        val pendingIntent = PendingIntent.getBroadcast(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        var schedulingNote = ""
        if (alarmManager != null) {
            try {
                val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    alarmManager.canScheduleExactAlarms()
                } else {
                    true
                }
                if (canExact) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        alarmManager.setExactAndAllowWhileIdle(
                            AlarmManager.RTC_WAKEUP,
                            resolvedTriggerMs,
                            pendingIntent
                        )
                    } else {
                        alarmManager.setExact(AlarmManager.RTC_WAKEUP, resolvedTriggerMs, pendingIntent)
                    }
                } else {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        alarmManager.setAndAllowWhileIdle(
                            AlarmManager.RTC_WAKEUP,
                            resolvedTriggerMs,
                            pendingIntent
                        )
                    } else {
                        alarmManager.set(AlarmManager.RTC_WAKEUP, resolvedTriggerMs, pendingIntent)
                    }
                    schedulingNote = " (inexact window — exact alarm permission not granted)"
                }
            } catch (se: SecurityException) {
                RafelLogger.logError("Exact alarm blocked, falling back to setAndAllowWhileIdle", se)
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, resolvedTriggerMs, pendingIntent)
                    } else {
                        alarmManager.set(AlarmManager.RTC_WAKEUP, resolvedTriggerMs, pendingIntent)
                    }
                } catch (_: Exception) {}
                schedulingNote = " (approximate schedule)"
            } catch (e: Exception) {
                RafelLogger.logError("AlarmManager reminder scheduling error", e)
            }
        }

        val timeFormatted = SimpleDateFormat("hh:mm a, dd MMM", Locale.getDefault())
            .format(Date(resolvedTriggerMs))
        return "SUCCESS: Reminder set for $timeFormatted: \"$cleanTitle\"$schedulingNote."
    }

    suspend fun scheduleRecurringTask(
        title: String,
        hour: Int,
        minute: Int,
        actionType: String = "briefing",
        actionPayload: String = "",
        isDaily: Boolean = true
    ): com.example.memory.ScheduledTaskEntity? {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank()) return null
        val safeHour = hour.coerceIn(0, 23)
        val safeMinute = minute.coerceIn(0, 59)
        val dao = com.example.memory.RafelMemoryDatabase.getInstance(appContext).memoryDao()
        val entity = com.example.memory.ScheduledTaskEntity(
            title = cleanTitle,
            actionType = actionType.ifBlank { "briefing" },
            actionPayload = actionPayload.trim(),
            hour = safeHour,
            minute = safeMinute,
            isDaily = isDaily,
            isEnabled = true
        )
        val id = dao.insertScheduledTask(entity)
        val saved = entity.copy(id = id)
        scheduleTaskAlarm(saved)
        return saved
    }

    fun scheduleTaskAlarm(task: com.example.memory.ScheduledTaskEntity, nowMillis: Long = System.currentTimeMillis()): Long {
        val nextTrigger = computeNextDailyTriggerMillis(task.hour, task.minute, nowMillis)
        val intent = Intent(appContext, TaskAlarmReceiver::class.java).apply {
            putExtra(TaskAlarmReceiver.EXTRA_TASK_ID, task.id)
            putExtra(TaskAlarmReceiver.EXTRA_TASK_TITLE, task.title)
            putExtra(TaskAlarmReceiver.EXTRA_TASK_ACTION_TYPE, task.actionType)
            putExtra(TaskAlarmReceiver.EXTRA_TASK_PAYLOAD, task.actionPayload)
            putExtra(TaskAlarmReceiver.EXTRA_TASK_IS_DAILY, task.isDaily)
        }
        val requestCode = TASK_ALARM_REQUEST_OFFSET + (task.id % 50000).toInt()
        val pendingIntent = PendingIntent.getBroadcast(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return nextTrigger
        try {
            val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                alarmManager.canScheduleExactAlarms()
            } else true
            if (canExact && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextTrigger, pendingIntent)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextTrigger, pendingIntent)
            } else {
                alarmManager.set(AlarmManager.RTC_WAKEUP, nextTrigger, pendingIntent)
            }
        } catch (se: SecurityException) {
            RafelLogger.logError("Task alarm exact scheduling blocked, using inexact fallback", se)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextTrigger, pendingIntent)
                } else {
                    alarmManager.set(AlarmManager.RTC_WAKEUP, nextTrigger, pendingIntent)
                }
            } catch (_: Exception) {}
        } catch (e: Exception) {
            RafelLogger.logError("Task alarm scheduling failed", e)
        }
        return nextTrigger
    }

    fun cancelTaskAlarm(taskId: Long) {
        val intent = Intent(appContext, TaskAlarmReceiver::class.java)
        val requestCode = TASK_ALARM_REQUEST_OFFSET + (taskId % 50000).toInt()
        val pendingIntent = PendingIntent.getBroadcast(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        if (pendingIntent != null && alarmManager != null) {
            alarmManager.cancel(pendingIntent)
            pendingIntent.cancel()
        }
    }

    suspend fun toggleScheduledTask(taskId: Long, enabled: Boolean) {
        val dao = com.example.memory.RafelMemoryDatabase.getInstance(appContext).memoryDao()
        dao.setScheduledTaskEnabled(taskId, enabled)
        if (enabled) {
            dao.getScheduledTaskById(taskId)?.let { scheduleTaskAlarm(it) }
        } else {
            cancelTaskAlarm(taskId)
        }
    }

    suspend fun deleteScheduledTask(taskId: Long) {
        cancelTaskAlarm(taskId)
        val dao = com.example.memory.RafelMemoryDatabase.getInstance(appContext).memoryDao()
        dao.deleteScheduledTask(taskId)
    }

    companion object {
        private const val TASK_ALARM_REQUEST_OFFSET = 55000

        fun computeNextDailyTriggerMillis(
            hour: Int,
            minute: Int,
            nowMillis: Long = System.currentTimeMillis()
        ): Long {
            val cal = java.util.Calendar.getInstance().apply {
                timeInMillis = nowMillis
                set(java.util.Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
                set(java.util.Calendar.MINUTE, minute.coerceIn(0, 59))
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }
            if (cal.timeInMillis <= nowMillis) {
                cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
            }
            return cal.timeInMillis
        }
    }
}
