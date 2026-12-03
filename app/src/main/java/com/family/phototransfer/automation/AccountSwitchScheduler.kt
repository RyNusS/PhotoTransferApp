package com.family.phototransfer.automation

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Calendar

private const val TAG = "AccountSwitch"

/** 실행 기록 한 줄 */
data class RunLog(val timeMillis: Long, val ok: Boolean, val message: String)

/** 설정 화면에 보여 줄 자동화 상태 */
data class AutomationState(
    val enabled: Boolean = false,
    /** 01시에 전환할 계정 */
    val emailAm: String = "",
    /** 13시에 전환할 계정 */
    val emailPm: String = "",
    val nextRunMillis: Long = 0L,
    val logs: List<RunLog> = emptyList()
) {
    val accountsReady: Boolean get() = emailAm.isNotBlank() && emailPm.isNotBlank()
}

/** 예약 시각(01시·13시) 또는 재시도 시각에 호출된다 */
class AccountSwitchAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        AccountSwitchScheduler.onAlarm(context.applicationContext)
    }
}

/**
 * 구글포토 계정 전환 예약.
 *
 * - 매일 01시에 [AutomationState.emailAm], 13시에 [AutomationState.emailPm] 계정으로 전환
 * - 실패하면 30분 뒤 다시 시도 (구간당 최대 3번)
 * - 재부팅 등으로 예약 시각을 놓쳤으면 앱이 다시 켜진 5분 뒤에 따라잡는다
 * - 계정 이메일은 소스 코드에 넣지 않고 기기 안에만 저장한다
 */
object AccountSwitchScheduler {

    const val HOUR_AM = 1
    const val HOUR_PM = 13

    private const val PREFS = "photos_automation"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_EMAIL_AM = "email_am"
    private const val KEY_EMAIL_PM = "email_pm"
    private const val KEY_LOGS = "logs"
    private const val KEY_DONE_SLOT = "done_slot"
    private const val KEY_RETRY_SLOT = "retry_slot"
    private const val KEY_RETRY_COUNT = "retry_count"

    private const val REQ_SLOT = 9101
    private const val REQ_RETRY = 9102

    private const val SLOT_MS = 12L * 60 * 60 * 1000
    private const val RETRY_DELAY_MS = 30L * 60 * 1000
    private const val CATCH_UP_DELAY_MS = 5L * 60 * 1000
    private const val MAX_RETRY = 3
    private const val MAX_LOGS = 30

    val state = MutableStateFlow(AutomationState())

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 앱 프로세스가 켜질 때마다 호출 (부팅 직후 포함) */
    fun init(context: Context) {
        val app = context.applicationContext
        refresh(app)
        if (state.value.enabled) {
            scheduleNextSlot(app)
            val slot = currentSlotStart(System.currentTimeMillis())
            if (prefs(app).getLong(KEY_DONE_SLOT, 0L) < slot) {
                // 예약 시각을 놓친 상태 -> 기기가 안정된 뒤 따라잡기
                setAlarm(app, REQ_RETRY, System.currentTimeMillis() + CATCH_UP_DELAY_MS)
            }
        }
    }

    fun setEnabled(context: Context, value: Boolean) {
        val app = context.applicationContext
        val p = prefs(app)
        p.edit().putBoolean(KEY_ENABLED, value).apply()
        if (value) {
            // 켠 시점의 구간은 "이미 처리됨"으로 두고, 다음 01시/13시부터 시작한다
            p.edit().putLong(KEY_DONE_SLOT, currentSlotStart(System.currentTimeMillis())).apply()
            scheduleNextSlot(app)
        } else {
            cancelAlarm(app, REQ_SLOT)
            cancelAlarm(app, REQ_RETRY)
        }
        refresh(app)
    }

    /** 점검에서 읽은 두 계정을 등록 (이미 등록돼 있으면 그대로 둠) */
    fun registerAccountsIfEmpty(context: Context, current: String, other: String) {
        val app = context.applicationContext
        val p = prefs(app)
        if (p.getString(KEY_EMAIL_AM, "").isNullOrBlank() || p.getString(KEY_EMAIL_PM, "").isNullOrBlank()) {
            p.edit().putString(KEY_EMAIL_AM, current).putString(KEY_EMAIL_PM, other).apply()
            refresh(app)
        }
    }

    /** 01시 계정과 13시 계정을 서로 바꾼다 */
    fun swapAccounts(context: Context) {
        val app = context.applicationContext
        val p = prefs(app)
        val am = p.getString(KEY_EMAIL_AM, "") ?: ""
        val pm = p.getString(KEY_EMAIL_PM, "") ?: ""
        p.edit().putString(KEY_EMAIL_AM, pm).putString(KEY_EMAIL_PM, am).apply()
        refresh(app)
    }

    /** 등록된 계정을 지운다 (다음 점검 때 다시 등록됨) */
    fun clearAccounts(context: Context) {
        val app = context.applicationContext
        prefs(app).edit().remove(KEY_EMAIL_AM).remove(KEY_EMAIL_PM).apply()
        refresh(app)
    }

    /** 수동 테스트: 지금 계정이 아닌 쪽으로 바로 전환 */
    fun runNow(context: Context) {
        val app = context.applicationContext
        val s = state.value
        val service = PhotosAccessibilityService.instance
        if (service == null) {
            addLog(app, false, "[테스트] 접근성 서비스가 꺼져 있음")
            return
        }
        service.runAccountSwitch(null, listOf(s.emailAm, s.emailPm), true) { result ->
            addLog(app, result.ok, "[테스트] " + result.message)
        }
    }

    /** 예약/재시도 알람이 울렸을 때 */
    fun onAlarm(context: Context) {
        val app = context.applicationContext
        refresh(app)
        val s = state.value
        if (s.enabled.not()) return
        scheduleNextSlot(app)

        val p = prefs(app)
        val slot = currentSlotStart(System.currentTimeMillis())
        if (p.getLong(KEY_DONE_SLOT, 0L) >= slot) return   // 이 구간은 이미 성공

        val target = if (hourOf(slot) == HOUR_AM) s.emailAm else s.emailPm
        if (target.isBlank()) {
            addLog(app, false, "계정이 등록되지 않음 (화면 점검을 먼저 실행하세요)")
            return
        }
        val service = PhotosAccessibilityService.instance
        if (service == null) {
            onFailed(app, slot, "접근성 서비스가 꺼져 있음")
            return
        }
        service.runAccountSwitch(target, listOf(s.emailAm, s.emailPm), false) { result ->
            if (result.ok) {
                p.edit().putLong(KEY_DONE_SLOT, slot).apply()
                addLog(app, true, result.message)
            } else {
                onFailed(app, slot, result.message)
            }
        }
    }

    private fun onFailed(context: Context, slot: Long, message: String) {
        val p = prefs(context)
        val count = if (p.getLong(KEY_RETRY_SLOT, 0L) == slot) p.getInt(KEY_RETRY_COUNT, 0) else 0
        if (count < MAX_RETRY) {
            p.edit().putLong(KEY_RETRY_SLOT, slot).putInt(KEY_RETRY_COUNT, count + 1).apply()
            setAlarm(context, REQ_RETRY, System.currentTimeMillis() + RETRY_DELAY_MS)
            addLog(context, false, "$message → 30분 뒤 재시도 (${count + 1}/$MAX_RETRY)")
        } else {
            addLog(context, false, "$message → 재시도 횟수 초과, 다음 예약 시각까지 대기")
        }
    }

    // ── 기록 ────────────────────────────────────────────────────────

    fun addLog(context: Context, ok: Boolean, message: String) {
        val app = context.applicationContext
        Log.i(TAG, (if (ok) "성공: " else "실패: ") + message)
        val line = System.currentTimeMillis().toString() + "\t" + (if (ok) "1" else "0") + "\t" +
            message.replace("\n", " ").replace("\t", " ")
        val p = prefs(app)
        val lines = (listOf(line) + (p.getString(KEY_LOGS, "") ?: "").split("\n"))
            .filter { it.isNotBlank() }.take(MAX_LOGS)
        p.edit().putString(KEY_LOGS, lines.joinToString("\n")).apply()
        refresh(app)
    }

    private fun readLogs(p: SharedPreferences): List<RunLog> =
        (p.getString(KEY_LOGS, "") ?: "").split("\n").mapNotNull { line ->
            val parts = line.split("\t")
            val time = parts.getOrNull(0)?.toLongOrNull()
            if (time == null || parts.size < 3) null
            else RunLog(time, parts[1] == "1", parts[2])
        }

    private fun refresh(context: Context) {
        val p = prefs(context)
        val enabled = p.getBoolean(KEY_ENABLED, false)
        state.value = AutomationState(
            enabled = enabled,
            emailAm = p.getString(KEY_EMAIL_AM, "") ?: "",
            emailPm = p.getString(KEY_EMAIL_PM, "") ?: "",
            nextRunMillis = if (enabled) currentSlotStart(System.currentTimeMillis()) + SLOT_MS else 0L,
            logs = readLogs(p)
        )
    }

    // ── 시각 계산 / 알람 ────────────────────────────────────────────

    /** 주어진 시각이 속한 구간의 시작 시각 (그날 01시, 그날 13시, 또는 전날 13시) */
    fun currentSlotStart(now: Long): Long {
        val c = Calendar.getInstance()
        c.timeInMillis = now
        val hour = c.get(Calendar.HOUR_OF_DAY)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        when {
            hour >= HOUR_PM -> c.set(Calendar.HOUR_OF_DAY, HOUR_PM)
            hour >= HOUR_AM -> c.set(Calendar.HOUR_OF_DAY, HOUR_AM)
            else -> {
                c.add(Calendar.DAY_OF_YEAR, -1)
                c.set(Calendar.HOUR_OF_DAY, HOUR_PM)
            }
        }
        return c.timeInMillis
    }

    private fun hourOf(millis: Long): Int {
        val c = Calendar.getInstance()
        c.timeInMillis = millis
        return c.get(Calendar.HOUR_OF_DAY)
    }

    private fun scheduleNextSlot(context: Context) {
        setAlarm(context, REQ_SLOT, currentSlotStart(System.currentTimeMillis()) + SLOT_MS)
    }

    private fun pendingIntent(context: Context, requestCode: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context, requestCode,
            Intent(context, AccountSwitchAlarmReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun setAlarm(context: Context, requestCode: Int, atMillis: Long) {
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pendingIntent(context, requestCode)
        try {
            alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
        } catch (e: SecurityException) {
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
        }
    }

    private fun cancelAlarm(context: Context, requestCode: Int) {
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarm.cancel(pendingIntent(context, requestCode))
    }
}
