package tk.glucodata.mod.calreminder

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import tk.glucodata.R

/**
 * JugglucoNGmod, calibration reminder: the one notification (channel `mod_calreminder`). The reminder has "Later, 2 h",
 * "Not today" and "Settings"; a tap opens the app and leaves it on screen, so a calibration typed within the hour turns
 * it, silently, into the result ("fine" / "difference"). It goes by itself after an hour. Nothing personal in the log.
 * With the app's notifications or our channel off nothing is posted and nothing is counted as shown.
 */
object CalReminderNotifier {

    const val CHANNEL = "mod_calreminder"
    internal const val ID = 1_947_101

    /** "Show an example": its own id, so it never replaces (or, swiped, ends) a real reminder on screen. */
    internal const val ID_SAMPLE = 1_947_102

    internal const val ACTION_LATER = "tk.glucodata.mod.calreminder.LATER"
    internal const val ACTION_NOT_TODAY = "tk.glucodata.mod.calreminder.NOT_TODAY"
    internal const val ACTION_GONE = "tk.glucodata.mod.calreminder.GONE"

    /** Posts the reminder; false - not shown (notifications or channel off, refused). */
    fun postReminder(context: Context, d: CalDecision.Remind, mmol: Double, sample: Boolean = false): Boolean {
        val app = context.applicationContext
        val now = fmt(mmol)
        val text = when (d.kind) {
            CalKind.CHECK -> if (d.daysSince < 0) app.getString(R.string.mod_calrem_check_none, now)
            else app.resources.getQuantityString(R.plurals.mod_calrem_check, d.daysSince, d.daysSince, now)
            CalKind.LEVEL -> app.getString(
                when (d.level) {
                    CalLevel.LOW -> R.string.mod_calrem_level_low
                    CalLevel.MID -> R.string.mod_calrem_level_mid
                    CalLevel.HIGH -> R.string.mod_calrem_level_high
                },
                now,
            )
            CalKind.SECOND -> app.getString(R.string.mod_calrem_second, now)
        }
        val shown = if (sample) app.getString(R.string.mod_calrem_sample_prefix) + text else text
        if (!sample) cancel(app) // a result still up would make the new reminder come silently (only-alert-once)
        return post(app, app.getString(R.string.mod_calrem_title), shown, buttons = !sample, silent = false,
            id = if (sample) ID_SAMPLE else ID)
    }

    /** The same notification turned, silently, into the result of a calibration typed while it was up. */
    fun postResult(context: Context, r: CalResult): Boolean {
        val app = context.applicationContext
        val s = CalReminderStore.settings(app)
        val text = when (r) {
            is CalResult.Fine -> app.getString(R.string.mod_calrem_fine, fmt(r.screenMmol), fmt(r.fingerMmol))
            is CalResult.Off -> {
                val diff = fmtDiff(abs(r.screenMmol - r.fingerMmol))
                when {
                    !s.secondPoint -> app.getString(R.string.mod_calrem_off_plain, diff, fmt(r.screenMmol), fmt(r.fingerMmol))
                    r.other == CalLevel.LOW ->
                        app.getString(R.string.mod_calrem_off_low, diff, fmt(r.screenMmol), fmt(r.fingerMmol))
                    else -> app.getString(R.string.mod_calrem_off_high, diff, fmt(r.screenMmol), fmt(r.fingerMmol))
                }
            }
            else -> return false
        }
        return post(app, app.getString(R.string.mod_calrem_title_result), text, buttons = false, silent = true, id = ID)
    }

    fun cancel(context: Context) {
        try {
            context.applicationContext.getSystemService(NotificationManager::class.java)?.cancel(ID)
        } catch (_: Throwable) {
        }
    }

    internal fun minuteOfDay(): Int {
        val c = Calendar.getInstance()
        return c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
    }

    /** A glucose value in the person's unit: 6,2 (mmol/L, local decimal sign) or 112 (mg/dL). */
    internal fun fmt(mmol: Double): String =
        if (CalReminderInputs.isMmol()) String.format(Locale.getDefault(), "%.1f", mmol)
        else (mmol * CalReminderPolicy.MGDL_PER_MMOL).roundToInt().toString()

    private fun fmtDiff(mmol: Double): String = fmt(mmol)

    private fun post(
        app: Context,
        title: String,
        text: String,
        buttons: Boolean,
        silent: Boolean,
        id: Int,
    ): Boolean {
        val nm = app.getSystemService(NotificationManager::class.java) ?: return false
        // off: the caller notes it once (a check every 5 minutes must not fill the log)
        if (!nm.areNotificationsEnabled()) return false
        ensureChannel(app)
        if (nm.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val tap = app.packageManager.getLaunchIntentForPackage(app.packageName)?.let {
            PendingIntent.getActivity(app, id, it, flags)
        }
        val b = NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.novalue)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setOnlyAlertOnce(true)
            .setSilent(silent)
            .setAutoCancel(false)
            .setTimeoutAfter(CalReminderPolicy.PENDING_MS)
        if (id == ID) b.setDeleteIntent(PendingIntent.getBroadcast(app, ID + 3, receiverIntent(app, ACTION_GONE), flags))
        if (tap != null) b.setContentIntent(tap)
        if (buttons) {
            b.addAction(0, app.getString(R.string.mod_calrem_later),
                PendingIntent.getBroadcast(app, ID + 1, receiverIntent(app, ACTION_LATER), flags))
            b.addAction(0, app.getString(R.string.mod_calrem_not_today),
                PendingIntent.getBroadcast(app, ID + 2, receiverIntent(app, ACTION_NOT_TODAY), flags))
            CalReminderSettingsActivity.intentIfDeclared(app)?.let {
                b.addAction(0, app.getString(R.string.mod_calrem_settings),
                    PendingIntent.getActivity(app, ID + 4, it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags))
            }
        }
        return try {
            nm.notify(id, b.build())
            true
        } catch (e: SecurityException) {
            CalReminderLog.w("notification refused (${e.javaClass.simpleName})")
            false
        }
    }

    private fun receiverIntent(app: Context, action: String): Intent =
        Intent(app, CalReminderReceiver::class.java).setAction(action)

    internal fun ensureChannel(app: Context) {
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, app.getString(R.string.mod_calrem_channel_name), NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = app.getString(R.string.mod_calrem_channel_description) },
        )
    }
}

/**
 * The reminder's buttons and its swipe: "Later, 2 h", "Not today" (until the window opens again), gone (swiped - no
 * longer waiting for a calibration; since 07.12 not answered, so it may come again - [CalReminderRepeat]). Only our
 * own PendingIntents reach it (not exported).
 */
class CalReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        try {
            val app = context.applicationContext
            val sensor = CalReminderStore.currentState(app).sensor
            val now = System.currentTimeMillis()
            when (intent?.action) {
                CalReminderNotifier.ACTION_LATER -> {
                    CalReminderStore.update(app, sensor) { CalReminderPolicy.later(it, now) }
                    CalReminderNotifier.cancel(app)
                    CalReminderLog.i("later")
                }
                CalReminderNotifier.ACTION_NOT_TODAY -> {
                    val s = CalReminderStore.settings(app)
                    CalReminderStore.update(app, sensor) {
                        CalReminderPolicy.notToday(s, it, now, CalReminderNotifier.minuteOfDay())
                    }
                    CalReminderNotifier.cancel(app)
                    CalReminderLog.i("not today")
                }
                CalReminderNotifier.ACTION_GONE -> {
                    // no longer waiting for a calibration; not answered - it may come again (07.12, CalReminderRepeat)
                    val s = CalReminderStore.settings(app)
                    CalReminderStore.update(app, sensor) { CalReminderRepeat.unanswered(s, it) }
                    CalReminderLog.i("swiped")
                }
            }
        } catch (t: Throwable) {
            CalReminderLog.w("button failed (${t.javaClass.simpleName})")
        }
    }
}
