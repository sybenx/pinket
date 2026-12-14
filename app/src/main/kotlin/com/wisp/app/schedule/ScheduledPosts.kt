package com.wisp.app.schedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.wisp.app.nostr.NostrEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.TimeUnit

/** A post signed ahead of time. [event]'s created_at is the moment it should go out; [relays] is where to. */
@Serializable
data class ScheduledPost(val event: NostrEvent, val relays: List<String>)

/**
 * Posts this phone sends by itself at a chosen time; no outside service holds them. Each one is kept on disk until
 * a relay has taken it. Two things wake the app: an alarm, which is punctual even while the phone is asleep, and a
 * background job, which survives a restart, waits for a connection and tries again when sending fails.
 */
object ScheduledPosts {
    private const val TAG = "ScheduledPosts"
    private const val PREFS = "scheduled_posts"
    internal const val KEY_ID = "id"
    private val json = Json { ignoreUnknownKeys = true }

    private val _changes = MutableStateFlow(0)
    /** Goes up whenever the saved posts change. */
    val changes: StateFlow<Int> = _changes

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Saves and arms the post. False when it could not be saved, in which case nothing is scheduled. */
    fun add(context: Context, post: ScheduledPost): Boolean {
        if (post.relays.isEmpty()) return false
        if (!prefs(context).edit().putString(post.event.id, json.encodeToString(post)).commit()) return false
        arm(context, post)
        _changes.value++
        return true
    }

    fun get(context: Context, id: String): ScheduledPost? = prefs(context).getString(id, null)?.let(::decode)

    /** Soonest first. With [pubkey], only that account's posts. */
    fun list(context: Context, pubkey: String? = null): List<ScheduledPost> =
        prefs(context).all.values.mapNotNull { (it as? String)?.let(::decode) }
            .filter { pubkey == null || it.event.pubkey == pubkey }
            .sortedBy { it.event.created_at }

    /** Takes a post off the schedule, whether it was sent or called off. */
    fun remove(context: Context, id: String) {
        prefs(context).edit().remove(id).commit()
        alarmManager(context)?.cancel(alarmIntent(context, id))
        _changes.value++
    }

    fun cancel(context: Context, id: String) {
        remove(context, id)
        WorkManager.getInstance(context).cancelUniqueWork(workName(id))
    }

    /** Alarms are lost when the phone restarts, so every app start sets them again. */
    fun resume(context: Context) {
        for (post in list(context)) arm(context, post)
    }

    private fun decode(text: String): ScheduledPost? = try {
        json.decodeFromString<ScheduledPost>(text)
    } catch (e: Exception) {
        Log.w(TAG, "could not read a saved post: ${e.message}")
        null
    }

    private fun arm(context: Context, post: ScheduledPost) {
        val id = post.event.id
        val delay = (post.event.created_at * 1000 - System.currentTimeMillis()).coerceAtLeast(0)
        enqueue(context, id, delay, ExistingWorkPolicy.KEEP)
        if (delay == 0L) return
        val alarms = alarmManager(context) ?: return
        val at = post.event.created_at * 1000
        val intent = alarmIntent(context, id)
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()
        if (exact) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
        else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
    }

    internal fun sendNow(context: Context, id: String) = enqueue(context, id, 0, ExistingWorkPolicy.REPLACE)

    private fun enqueue(context: Context, id: String, delayMs: Long, policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequestBuilder<ScheduledPostWorker>()
            .setInputData(workDataOf(KEY_ID to id))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .apply {
                if (delayMs > 0) setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                // Older Androids would need a visible notification for this; they start jobs promptly anyway.
                else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                }
            }
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(workName(id), policy, request)
    }

    private fun workName(id: String) = "scheduled-post-$id"
    private fun alarmManager(context: Context) = context.getSystemService(AlarmManager::class.java)

    private fun alarmIntent(context: Context, id: String): PendingIntent = PendingIntent.getBroadcast(
        context, 0,
        // The address tells the alarms of different posts apart.
        Intent(context, ScheduledPostReceiver::class.java).setData(Uri.parse("pinket-post:$id")).putExtra(KEY_ID, id),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
}

/** The alarm went off: hand the post to a job that sends it, which may outlive this short call. */
class ScheduledPostReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        intent.getStringExtra(ScheduledPosts.KEY_ID)?.let { ScheduledPosts.sendNow(context, it) }
    }
}
