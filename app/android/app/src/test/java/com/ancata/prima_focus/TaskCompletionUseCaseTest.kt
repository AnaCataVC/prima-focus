package com.ancata.prima_focus

import com.ancata.prima_focus.data.local.dao.SessionDao
import com.ancata.prima_focus.data.local.dao.TaskDao
import com.ancata.prima_focus.data.local.entity.SessionEntity
import com.ancata.prima_focus.data.local.entity.TaskEntity
import com.ancata.prima_focus.domain.PriorityEngine
import com.ancata.prima_focus.domain.TaskCompletionUseCase
import com.ancata.prima_focus.domain.reconcileRecurringTasks
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskCompletionUseCaseTest {

    private class FakeTaskDao : TaskDao {
        val tasks = mutableMapOf<String, TaskEntity>()
        var lastCompletedTask: TaskEntity? = null
        var spawnedNextTask: TaskEntity? = null

        override fun getPendingTasksOrderedByPriority() = throw UnsupportedOperationException()
        override suspend fun getPendingTasksListNow(): List<TaskEntity> = getPendingTasksListNowBlocking()
        fun getPendingTasksListNowBlocking(): List<TaskEntity> = tasks.values.filter { it.status == "pending" && !it.isDeleted }
        override fun getAllTasks(): List<TaskEntity> = tasks.values.toList()
        override fun getActiveTasks(): List<TaskEntity> = tasks.values.filter { !it.isDeleted }
        override fun getCompletedTasksWithSessions() = throw UnsupportedOperationException()
        override fun deleteCompletedTasks() {}
        override suspend fun getTopTaskNow(): TaskEntity? = tasks.values.firstOrNull { it.status == "pending" && !it.isDeleted }
        override suspend fun getTopThreeTasksNow(): List<TaskEntity> = tasks.values.filter { it.status == "pending" && !it.isDeleted }.take(3)
        override fun getTaskById(taskId: String): TaskEntity? = tasks[taskId]
        override fun insertTask(task: TaskEntity) { tasks[task.taskId] = task }
        override fun insertTasks(tasks: List<TaskEntity>) { tasks.forEach { insertTask(it) } }
        override fun updateTask(task: TaskEntity) {
            tasks[task.taskId] = task
            lastCompletedTask = task
        }
        override fun updateTasks(tasks: List<TaskEntity>) {
            tasks.forEach { updateTask(it) }
        }
        override fun softDeleteTask(taskId: String, deletedAt: Long, updatedAt: Long) {
            tasks[taskId]?.let { tasks[taskId] = it.copy(isDeleted = true, deletedAt = deletedAt, updatedAt = updatedAt) }
        }
        override fun softDeleteTasksByGroupId(groupId: String, deletedAt: Long, updatedAt: Long) {
            tasks.values.filter { it.recurrenceGroupId == groupId }.forEach {
                tasks[it.taskId] = it.copy(isDeleted = true, deletedAt = deletedAt, updatedAt = updatedAt)
            }
        }
        override fun purgeOldTombstones(cutoffTimestamp: Long) {
            tasks.entries.removeIf { it.value.isDeleted && (it.value.deletedAt ?: 0L) < cutoffTimestamp }
        }
        override fun deleteTask(taskId: String) { tasks.remove(taskId) }
        override fun deleteTasksByGroupId(groupId: String) {}
        override fun clearAllTasks() { tasks.clear() }
        override fun completeAndSpawnNext(completed: TaskEntity, next: TaskEntity) {
            updateTask(completed)
            insertTask(next)
            spawnedNextTask = next
        }
        override fun restoreTasksAtomic(tasks: List<TaskEntity>, clearExisting: Boolean) {}
        override fun getCompletedRecurringTasks(): List<TaskEntity> =
            tasks.values.filter { it.status == "completed" && !it.isDeleted && it.recurrence != null }
        override fun hasPendingInGroup(groupId: String): Boolean =
            tasks.values.any {
                it.recurrenceGroupId == groupId &&
                    (it.status == "pending" || it.status == "in_progress") &&
                    !it.isDeleted
            }
    }

    private class FakeSessionDao : SessionDao {
        val sessions = mutableListOf<SessionEntity>()
        override fun getAllSessions(): List<SessionEntity> = sessions
        override fun getActiveSessions(): List<SessionEntity> = sessions.filter { !it.isDeleted }
        override fun getSessionsForTask(taskId: String): Flow<List<SessionEntity>> = flowOf(sessions.filter { it.taskId == taskId && !it.isDeleted })
        override fun insertSession(session: SessionEntity) { sessions.add(session) }
        override fun insertSessions(sessions: List<SessionEntity>) { this.sessions.addAll(sessions) }
        override fun softDeleteSession(sessionId: String, deletedAt: Long, updatedAt: Long) {
            val idx = sessions.indexOfFirst { it.sessionId == sessionId }
            if (idx != -1) sessions[idx] = sessions[idx].copy(isDeleted = true, deletedAt = deletedAt, updatedAt = updatedAt)
        }
        override fun softDeleteSessionsForTask(taskId: String, deletedAt: Long, updatedAt: Long) {
            sessions.indices.filter { sessions[it].taskId == taskId }.forEach {
                sessions[it] = sessions[it].copy(isDeleted = true, deletedAt = deletedAt, updatedAt = updatedAt)
            }
        }
        override fun purgeOldTombstones(cutoffTimestamp: Long) {
            sessions.removeIf { it.isDeleted && (it.deletedAt ?: 0L) < cutoffTimestamp }
        }
        override fun restoreSessionsForTask(taskId: String, updatedAt: Long) {
            sessions.indices.filter { sessions[it].taskId == taskId }.forEach {
                sessions[it] = sessions[it].copy(isDeleted = false, deletedAt = null, updatedAt = updatedAt)
            }
        }
        override fun deleteSessionsForTask(taskId: String) {}
        override fun deleteOrphanedSessions() {}
        override fun clearAllSessions() { sessions.clear() }
    }

    @Test
    fun `execute marks task as completed and logs session`() = runBlocking {
        val taskDao = FakeTaskDao()
        val sessionDao = FakeSessionDao()
        val useCase = TaskCompletionUseCase(taskDao, sessionDao)

        val task = TaskEntity(
            taskId = "task_1",
            title = "Test Task",
            description = null,
            category = "trabajo",
            subcategory = null,
            categoryWeight = 2.0,
            date = "2026-08-21",
            time = null,
            estimatedMinutes = 30,
            isProject = false,
            status = "pending",
            createdAt = 1000L,
            updatedAt = 1000L,
            meta = null,
            postponedReason = null,
            recurrence = null,
            recurrenceGroupId = null
        )
        taskDao.insertTask(task)

        val result = useCase.execute("task_1", feeling = 4, result = "completada con éxito")

        assertTrue(result)
        assertEquals("completed", taskDao.getTaskById("task_1")?.status)
        assertEquals(1, sessionDao.sessions.size)
        assertEquals(4, sessionDao.sessions.first().feeling)
        assertEquals("completada con éxito", sessionDao.sessions.first().result)
    }

    @Test
    fun `execute on recurring task spawns next occurrence`() = runBlocking {
        val taskDao = FakeTaskDao()
        val sessionDao = FakeSessionDao()
        val useCase = TaskCompletionUseCase(taskDao, sessionDao)

        val task = TaskEntity(
            taskId = "rec_task_1",
            title = "Daily Standup",
            description = null,
            category = "trabajo",
            subcategory = null,
            categoryWeight = 2.0,
            date = "2026-08-20",
            time = null,
            estimatedMinutes = 15,
            isProject = false,
            status = "pending",
            createdAt = 1000L,
            updatedAt = 1000L,
            meta = null,
            postponedReason = null,
            recurrence = "DAILY",
            recurrenceGroupId = "rec_task_1"
        )
        taskDao.insertTask(task)

        val result = useCase.execute("rec_task_1", feeling = 3, result = "Completada desde widget", today = java.time.LocalDate.of(2026, 8, 20))

        assertTrue(result)
        assertEquals("completed", taskDao.getTaskById("rec_task_1")?.status)
        assertNotNull(taskDao.spawnedNextTask)
        assertEquals("pending", taskDao.spawnedNextTask?.status)
        assertEquals("Daily Standup", taskDao.spawnedNextTask?.title)
        assertEquals("2026-08-21", taskDao.spawnedNextTask?.date)
    }

    @Test
    fun `execute returns false if task already completed (idempotency)`() = runBlocking {
        val taskDao = FakeTaskDao()
        val sessionDao = FakeSessionDao()
        val useCase = TaskCompletionUseCase(taskDao, sessionDao)

        val task = TaskEntity(
            taskId = "task_already_done",
            title = "Done Task",
            description = null,
            category = "salud",
            subcategory = null,
            categoryWeight = 2.0,
            date = null,
            time = null,
            estimatedMinutes = null,
            isProject = false,
            status = "completed",
            createdAt = 1000L,
            updatedAt = 1000L,
            meta = null,
            postponedReason = null,
            recurrence = null,
            recurrenceGroupId = null
        )
        taskDao.insertTask(task)

        val result = useCase.execute("task_already_done")
        assertFalse(result)
        assertEquals(0, sessionDao.sessions.size)
    }

    @Test
    fun `execute logs feeling ratings 1, 3, 5 accurately for feedback review`() = runBlocking {
        val taskDao = FakeTaskDao()
        val sessionDao = FakeSessionDao()
        val useCase = TaskCompletionUseCase(taskDao, sessionDao)

        val task1 = TaskEntity(
            taskId = "task_bad",
            title = "Hard Task",
            description = null,
            category = "trabajo",
            subcategory = null,
            categoryWeight = 2.0,
            date = "2026-08-25",
            time = null,
            estimatedMinutes = 20,
            isProject = false,
            status = "pending",
            createdAt = 1000L,
            updatedAt = 1000L,
            meta = null,
            postponedReason = null,
            recurrence = null,
            recurrenceGroupId = null
        )
        taskDao.insertTask(task1)
        useCase.execute("task_bad", feeling = 1, result = "completed")
        assertEquals(1, sessionDao.sessions.last().feeling)

        val task2 = task1.copy(taskId = "task_good")
        taskDao.insertTask(task2)
        useCase.execute("task_good", feeling = 5, result = "completed")
        assertEquals(5, sessionDao.sessions.last().feeling)
    }

    @Test
    fun `isFutureScheduled correctly separates future recurring tasks from today and unscheduled backlog`() {
        val today = java.time.LocalDate.of(2026, 8, 25)

        // Today / relative
        assertFalse(com.ancata.prima_focus.utils.TimeUtils.isFutureScheduled("Hoy", today))
        assertFalse(com.ancata.prima_focus.utils.TimeUtils.isFutureScheduled("2026-08-25", today))

        // Overdue / past
        assertFalse(com.ancata.prima_focus.utils.TimeUtils.isFutureScheduled("2026-08-20", today))

        // Unscheduled backlog (null date) MUST remain visible (false for future)
        assertFalse(com.ancata.prima_focus.utils.TimeUtils.isFutureScheduled(null, today))

        // Tomorrow / relative future
        assertTrue(com.ancata.prima_focus.utils.TimeUtils.isFutureScheduled("Mañana", today))
        assertTrue(com.ancata.prima_focus.utils.TimeUtils.isFutureScheduled("El siguiente lunes", today))

        // ISO future date (e.g. newly spawned daily recurring instance)
        assertTrue(com.ancata.prima_focus.utils.TimeUtils.isFutureScheduled("2026-08-26", today))
        assertTrue(com.ancata.prima_focus.utils.TimeUtils.isFutureScheduled("2026-09-01", today))
    }

    @Test
    fun `execute increments syncVersion on completion for LWW consistency`() = kotlinx.coroutines.runBlocking {
        val taskDao = FakeTaskDao()
        val sessionDao = FakeSessionDao()
        val useCase = TaskCompletionUseCase(taskDao, sessionDao)

        val task = TaskEntity(
            taskId = "sync_ver_task",
            title = "Test Task",
            category = "trabajo",
            subcategory = null,
            categoryWeight = 2.0,
            date = null,
            time = null,
            hasTime = false,
            timeUrgency = 0.0,
            priorityScore = 50.0,
            estimatedMinutes = 15,
            isProject = false,
            status = "pending",
            createdAt = 1000L,
            updatedAt = 1000L,
            meta = null,
            postponedReason = null,
            recurrence = null,
            recurrenceGroupId = null,
            syncVersion = 3L
        )
        taskDao.insertTask(task)

        useCase.execute("sync_ver_task", feeling = 4, result = "completed")

        val completed = taskDao.lastCompletedTask
        assertNotNull(completed)
        assertEquals("completed", completed!!.status)
        assertEquals(4L, completed.syncVersion)
    }

    private fun medicationTask(date: String, missedPolicy: String? = null) = TaskEntity(
        taskId = "med_1",
        title = "Tomar medicamento",
        category = "salud",
        subcategory = "medicación",
        categoryWeight = 4.0,
        date = date,
        createdAt = 1000L,
        updatedAt = 1000L,
        recurrence = "DAILY",
        recurrenceGroupId = "med_1",
        missedPolicy = missedPolicy
    )

    @Test
    fun `completing a daily task missed for 3 days spawns today, not another overdue occurrence`() = runBlocking {
        val taskDao = FakeTaskDao()
        val today = java.time.LocalDate.of(2026, 9, 25)
        taskDao.insertTask(medicationTask(date = "2026-09-22"))

        TaskCompletionUseCase(taskDao, FakeSessionDao(), skipMissedByDefault = true)
            .execute("med_1", today = today)

        assertEquals("2026-09-25", taskDao.spawnedNextTask?.date)
    }

    @Test
    fun `completing today's daily occurrence with skip enabled spawns tomorrow`() = runBlocking {
        val taskDao = FakeTaskDao()
        val today = java.time.LocalDate.of(2026, 9, 25)
        taskDao.insertTask(medicationTask(date = "2026-09-25"))

        TaskCompletionUseCase(taskDao, FakeSessionDao(), skipMissedByDefault = true)
            .execute("med_1", today = today)

        assertEquals("2026-09-26", taskDao.spawnedNextTask?.date)
    }

    @Test
    fun `per-task ACCUMULATE policy overrides the global skip default`() = runBlocking {
        val taskDao = FakeTaskDao()
        val today = java.time.LocalDate.of(2026, 9, 25)
        taskDao.insertTask(medicationTask(date = "2026-09-22", missedPolicy = "ACCUMULATE"))

        TaskCompletionUseCase(taskDao, FakeSessionDao(), skipMissedByDefault = true)
            .execute("med_1", today = today)

        assertEquals("2026-09-23", taskDao.spawnedNextTask?.date)
    }

    @Test
    fun `per-task SKIP policy overrides a global accumulate default`() = runBlocking {
        val taskDao = FakeTaskDao()
        val today = java.time.LocalDate.of(2026, 9, 25)
        taskDao.insertTask(medicationTask(date = "2026-09-22", missedPolicy = "SKIP"))

        TaskCompletionUseCase(taskDao, FakeSessionDao(), skipMissedByDefault = false)
            .execute("med_1", today = today)

        assertEquals("2026-09-25", taskDao.spawnedNextTask?.date)
    }

    @Test
    fun `next occurrence id is deterministic for the same series and date`() = runBlocking {
        val today = java.time.LocalDate.of(2026, 9, 25)
        val phoneDao = FakeTaskDao().apply { insertTask(medicationTask(date = "2026-09-25")) }
        val tabletDao = FakeTaskDao().apply { insertTask(medicationTask(date = "2026-09-25")) }

        TaskCompletionUseCase(phoneDao, FakeSessionDao()).execute("med_1", today = today)
        TaskCompletionUseCase(tabletDao, FakeSessionDao()).execute("med_1", today = today)

        assertNotNull(phoneDao.spawnedNextTask)
        assertEquals(phoneDao.spawnedNextTask?.taskId, tabletDao.spawnedNextTask?.taskId)
    }

    @Test
    fun `uncomplete reopens a completed task and bumps syncVersion`() = runBlocking {
        val taskDao = FakeTaskDao()
        val useCase = TaskCompletionUseCase(taskDao, FakeSessionDao())
        taskDao.insertTask(medicationTask(date = "2026-09-25").copy(recurrence = null, status = "completed", syncVersion = 2L))

        assertTrue(useCase.uncomplete("med_1"))
        assertEquals("pending", taskDao.getTaskById("med_1")?.status)
        assertEquals(3L, taskDao.getTaskById("med_1")?.syncVersion)
        assertFalse(useCase.uncomplete("med_1"))
    }

    @Test
    fun `sync merge tombstones a pending duplicate of the same recurring occurrence`() {
        val taskDao = FakeTaskDao()
        val local = medicationTask(date = "2026-09-26").copy(taskId = "local-random-id", syncVersion = 1L, updatedAt = 1000L)
        taskDao.insertTask(local)
        val remote = local.copy(taskId = "remote-random-id", syncVersion = 2L, updatedAt = 2000L)

        val result = taskDao.syncMergeTasksAtomic(listOf(remote)) { it }

        assertEquals(1, result.inserted)
        assertTrue(taskDao.getTaskById("local-random-id")!!.isDeleted)
        assertFalse(taskDao.getTaskById("remote-random-id")!!.isDeleted)
        assertEquals(1, taskDao.getPendingTasksListNowBlocking().size)
    }

    @Test
    fun `reconcileRecurringTasks dismisses overdue SKIP task and spawns today occurrence`() {
        val taskDao = FakeTaskDao()
        val today = java.time.LocalDate.of(2026, 9, 25)
        taskDao.insertTask(medicationTask(date = "2026-09-22"))

        val changed = reconcileRecurringTasks(
            taskDao = taskDao,
            skipMissedByDefault = true,
            priorityEngine = PriorityEngine(),
            today = today,
            now = 5000L
        )

        assertTrue(changed)
        assertTrue(taskDao.getTaskById("med_1")!!.isDeleted)
        val pending = taskDao.getPendingTasksListNowBlocking()
        assertEquals(1, pending.size)
        assertEquals("2026-09-25", pending.first().date)
        assertEquals("med_1", pending.first().recurrenceGroupId)
    }

    @Test
    fun `reconcileRecurringTasks keeps overdue ACCUMULATE task intact`() {
        val taskDao = FakeTaskDao()
        val today = java.time.LocalDate.of(2026, 9, 25)
        taskDao.insertTask(medicationTask(date = "2026-09-22", missedPolicy = "ACCUMULATE"))

        val changed = reconcileRecurringTasks(
            taskDao = taskDao,
            skipMissedByDefault = true,
            priorityEngine = PriorityEngine(),
            today = today,
            now = 5000L
        )

        assertFalse(changed)
        assertFalse(taskDao.getTaskById("med_1")!!.isDeleted)
        assertEquals(1, taskDao.getPendingTasksListNowBlocking().size)
    }

    @Test
    fun `reconcileRecurringTasks dismisses overdue task without duplicating when current occurrence already exists`() {
        val taskDao = FakeTaskDao()
        val today = java.time.LocalDate.of(2026, 9, 25)
        taskDao.insertTask(medicationTask(date = "2026-09-22"))
        taskDao.insertTask(medicationTask(date = "2026-09-25").copy(taskId = "med_today"))

        val changed = reconcileRecurringTasks(
            taskDao = taskDao,
            skipMissedByDefault = true,
            priorityEngine = PriorityEngine(),
            today = today,
            now = 5000L
        )

        assertTrue(changed)
        assertTrue(taskDao.getTaskById("med_1")!!.isDeleted)
        val pending = taskDao.getPendingTasksListNowBlocking()
        assertEquals(listOf("med_today"), pending.map { it.taskId })
    }

    @Test
    fun `reconcileRecurringTasks collapses multiple overdue occurrences of same group into one current task`() {
        val taskDao = FakeTaskDao()
        val today = java.time.LocalDate.of(2026, 9, 25)
        taskDao.insertTask(medicationTask(date = "2026-09-20").copy(taskId = "med_old_1"))
        taskDao.insertTask(medicationTask(date = "2026-09-22").copy(taskId = "med_old_2"))

        val changed = reconcileRecurringTasks(
            taskDao = taskDao,
            skipMissedByDefault = true,
            priorityEngine = PriorityEngine(),
            today = today,
            now = 5000L
        )

        assertTrue(changed)
        assertTrue(taskDao.getTaskById("med_old_1")!!.isDeleted)
        assertTrue(taskDao.getTaskById("med_old_2")!!.isDeleted)
        val pending = taskDao.getPendingTasksListNowBlocking()
        assertEquals(1, pending.size)
        assertEquals("2026-09-25", pending.first().date)
    }
}
