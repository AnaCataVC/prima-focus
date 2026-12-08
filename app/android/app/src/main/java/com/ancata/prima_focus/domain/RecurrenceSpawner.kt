package com.ancata.prima_focus.domain

import com.ancata.prima_focus.core.model.MissedPolicy
import com.ancata.prima_focus.data.local.dao.TaskDao
import com.ancata.prima_focus.data.local.entity.TaskEntity
import com.ancata.prima_focus.utils.RecurrenceCalculator
import java.time.LocalDate

/**
 * Builds the next pending occurrence of a recurring task, or null if the task does not recur
 * or its rule cannot produce a next date. Shared by the on-complete path and the daily
 * reconciliation worker so both spawn identical rows (same deterministic id).
 */
fun buildNextOccurrence(
    task: TaskEntity,
    skipMissedByDefault: Boolean,
    priorityEngine: PriorityEngine,
    today: LocalDate = LocalDate.now(),
    now: Long = System.currentTimeMillis()
): TaskEntity? {
    val rule = task.recurrence ?: return null
    val baseDate = task.date?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: today
    val skipMissed = MissedPolicy.shouldSkip(task.missedPolicy, skipMissedByDefault)
    val nextDate = RecurrenceCalculator.computeNextDate(rule, baseDate, today, skipMissed) ?: return null
    val groupId = task.recurrenceGroupId ?: task.taskId

    return priorityEngine.calculatePriority(
        task.copy(
            taskId = RecurrenceCalculator.instanceId(groupId, nextDate),
            date = nextDate.toString(),
            status = "pending",
            manualBoost = 0.0,
            postponedReason = null,
            recurrenceGroupId = groupId,
            createdAt = now,
            updatedAt = now,
            isDeleted = false,
            deletedAt = null,
            syncVersion = 1L
        )
    )
}

/**
 * Reconciles recurring tasks in two passes:
 * 1. Dismisses (soft-deletes) overdue pending/in_progress recurring tasks whose effective
 *    missed-occurrence policy is SKIP, and spawns their next valid occurrence if the group
 *    does not already have a current or future pending occurrence.
 * 2. Safety-net: for completed recurring tasks with no pending occurrence in their group,
 *    spawns the next occurrence.
 *
 * Returns true if any task was modified or inserted.
 */
fun reconcileRecurringTasks(
    taskDao: TaskDao,
    skipMissedByDefault: Boolean,
    priorityEngine: PriorityEngine,
    today: LocalDate = LocalDate.now(),
    now: Long = System.currentTimeMillis()
): Boolean {
    var changed = false
    val activeTasks = taskDao.getActiveTasks()
    val pendingByGroup = activeTasks
        .filter { it.status == "pending" || it.status == "in_progress" }
        .groupBy { it.recurrenceGroupId ?: it.taskId }
    val spawnedGroups = mutableSetOf<String>()

    for (task in activeTasks) {
        if (task.status != "pending" && task.status != "in_progress") continue
        if (task.recurrence == null) continue
        if (!MissedPolicy.shouldSkip(task.missedPolicy, skipMissedByDefault)) continue

        val taskDate = task.date?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: continue
        if (!taskDate.isBefore(today)) continue

        taskDao.softDeleteTask(task.taskId, deletedAt = now, updatedAt = now)
        changed = true

        val groupId = task.recurrenceGroupId ?: task.taskId
        val hasCurrentOrFuturePending = groupId in spawnedGroups ||
            pendingByGroup[groupId]?.any { other ->
                if (other.taskId == task.taskId) return@any false
                val otherDate = other.date?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                otherDate == null || !otherDate.isBefore(today)
            } == true

        if (!hasCurrentOrFuturePending) {
            val nextTask = buildNextOccurrence(task, skipMissedByDefault, priorityEngine, today, now)
            if (nextTask != null && taskDao.getTaskById(nextTask.taskId) == null) {
                taskDao.insertTask(nextTask)
                spawnedGroups.add(groupId)
            }
        }
    }

    for (task in taskDao.getCompletedRecurringTasks()) {
        val groupId = task.recurrenceGroupId ?: task.taskId
        if (groupId in spawnedGroups || taskDao.hasPendingInGroup(groupId)) continue

        val nextTask = buildNextOccurrence(task, skipMissedByDefault, priorityEngine, today, now) ?: continue
        if (taskDao.getTaskById(nextTask.taskId) != null) continue
        taskDao.insertTask(nextTask)
        spawnedGroups.add(groupId)
        changed = true
    }

    return changed
}
