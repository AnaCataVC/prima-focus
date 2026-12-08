package com.ancata.prima_focus.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.ancata.prima_focus.data.local.PrimaFocusDatabase
import com.ancata.prima_focus.data.prefs.UserPreferences
import com.ancata.prima_focus.domain.PriorityEngine
import com.ancata.prima_focus.domain.reconcileRecurringTasks
import com.ancata.prima_focus.widget.WidgetUpdater

/**
 * Daily safety-net worker that ensures recurring tasks are never permanently orphaned
 * and overdue recurring tasks with SKIP policy are dismissed and rolled over.
 *
 * Idempotency guarantee: deterministic occurrence ids and soft-delete tombstones prevent
 * duplicate insertions even if the worker is scheduled multiple times.
 */
class RecurrenceReconciliationWorker(
    private val context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        return try {
            val taskDao = PrimaFocusDatabase.getDatabase(context).taskDao()
            val priorityEngine = PriorityEngine()
            val skipMissedByDefault = UserPreferences.getInstance(context).skipMissedOccurrences

            val changed = reconcileRecurringTasks(taskDao, skipMissedByDefault, priorityEngine)
            if (changed) WidgetUpdater.refreshAll(context)
            Result.success()
        } catch (e: Exception) {
            Log.e("RecurrenceWorker", "Recurrence reconciliation failed", e)
            Result.retry()
        }
    }
}
