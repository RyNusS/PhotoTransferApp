package com.family.phototransfer.automation

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Environment
import android.os.StatFs
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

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
    val logs: List<RunLog> = emptyList(),
    /** 주 1회 자동 삭제 사용 여부 */
    val deleteEnabled: Boolean = false,
    /** 각 계정의 "백업 완료"가 마지막으로 확인된 시각 (0 = 아직 없음) */
    val doneAmMillis: Long = 0L,
    val donePmMillis: Long = 0L,
    /** 이 시각보다 먼저 받은 파일만 삭제 대상 (0 = 아직 삭제 불가) */
    val cutoffMillis: Long = 0L,
    val lastDeleteMillis: Long = 0L,
    /** [삭제 대상 확인]을 눌렀을 때의 결과 */
    val preview: CleanPreview? = null,
    val cleaning: Boolean = false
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
 * 구글포토 계정 전환 예약 + 주 1회 자동 삭제.
 *
 * 계정 전환
 * - 매일 01시에 [AutomationState.emailAm], 13시에 [AutomationState.emailPm] 계정으로 전환
 * - 실패하면 30분 뒤 다시 시도 (구간당 최대 3번)
 * - 재부팅 등으로 예약 시각을 놓쳤으면 앱이 다시 켜진 5분 뒤에 따라잡는다
 * - 계정 이메일은 소스 코드에 넣지 않고 기기 안에만 저장한다
 *
 * 자동 삭제 (잘못 지우면 되돌릴 수 없으므로 조건을 보수적으로 둔다)
 * - 계정을 바꾸기 직전에, 그때까지 쓰던 계정이 "백업 완료"인지 확인해 시각을 기록한다.
 *   단, 그 계정을 6시간 이상 쓴 뒤의 확인만 인정한다 (전환 직후의 "백업 완료"는 새 파일을 아직 못 본 것일 수 있음)
 * - 두 계정 모두 확인된 시각 중 이른 쪽에서 1시간을 뺀 시각 = 기준 시각. 그보다 먼저 받은 파일만 지운다
 * - 마지막 삭제 후 7일이 지나면 예약 실행 뒤에 이어서 삭제한다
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
    private const val KEY_DELETE_ENABLED = "delete_enabled"
    private const val KEY_LAST_DELETE = "last_delete"
    private const val KEY_BACKUP_DONE_PREFIX = "backup_done_"
    private const val KEY_ACTIVE_SINCE_PREFIX = "active_since_"

    private const val REQ_SLOT = 9101
    private const val REQ_RETRY = 9102

    private const val HOUR_MS = 60L * 60 * 1000
    private const val SLOT_MS = 12 * HOUR_MS
    private const val RETRY_DELAY_MS = 30L * 60 * 1000
    private const val CATCH_UP_DELAY_MS = 5L * 60 * 1000
    private const val MAX_RETRY = 3
    private const val MAX_LOGS = 30

    /** 이 시간 이상 백업 계정으로 쓴 뒤의 "백업 완료"만 인정 */
    private const val MIN_ACTIVE_MS = 6 * HOUR_MS
    /** 기준 시각에서 빼는 여유 */
    private const val CUTOFF_MARGIN_MS = HOUR_MS
    /** 자동 삭제 간격: 7일 (예약 시각의 몇 분 차이로 한 주 밀리지 않도록 2시간 여유) */
    private const val DELETE_INTERVAL_MS = 7 * 24 * HOUR_MS - 2 * HOUR_MS

    val state = MutableStateFlow(AutomationState())

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
            recordObservation(app, result)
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
            recordObservation(app, result)
            if (result.ok) {
                p.edit().putLong(KEY_DONE_SLOT, slot).apply()
                addLog(app, true, result.message)
            } else {
                onFailed(app, slot, result.message)
            }
            maybeWeeklyClean(app)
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

    // ── 백업 완료 기록 / 자동 삭제 ──────────────────────────────────

    private fun key(prefix: String, email: String): String = prefix + email.trim().lowercase(Locale.US)

    /** 전환 작업에서 관찰한 내용을 기록: 어느 계정을 언제부터 썼는지, 백업 완료가 확인됐는지 */
    private fun recordObservation(context: Context, result: StepResult) {
        val p = prefs(context)
        val now = System.currentTimeMillis()
        val editor = p.edit()
        val seen = result.observedEmail
        if (seen != null) {
            val since = p.getLong(key(KEY_ACTIVE_SINCE_PREFIX, seen), 0L)
            if (since == 0L) {
                // 언제부터 쓴 계정인지 모름 -> 지금부터 센다 (이번 확인은 인정하지 않음)
                editor.putLong(key(KEY_ACTIVE_SINCE_PREFIX, seen), now)
            } else if (result.observedBackupDone && now - since >= MIN_ACTIVE_MS) {
                editor.putLong(key(KEY_BACKUP_DONE_PREFIX, seen), now)
            }
        }
        val to = result.switchedTo
        if (to != null) editor.putLong(key(KEY_ACTIVE_SINCE_PREFIX, to), now)
        editor.apply()
        refresh(context)
    }

    private fun computeCutoff(p: SharedPreferences): Long {
        val am = p.getString(KEY_EMAIL_AM, "") ?: ""
        val pm = p.getString(KEY_EMAIL_PM, "") ?: ""
        if (am.isBlank() || pm.isBlank()) return 0L
        val doneAm = p.getLong(key(KEY_BACKUP_DONE_PREFIX, am), 0L)
        val donePm = p.getLong(key(KEY_BACKUP_DONE_PREFIX, pm), 0L)
        if (doneAm == 0L || donePm == 0L) return 0L
        return minOf(doneAm, donePm) - CUTOFF_MARGIN_MS
    }

    fun setDeleteEnabled(context: Context, value: Boolean) {
        val app = context.applicationContext
        prefs(app).edit().putBoolean(KEY_DELETE_ENABLED, value).apply()
        refresh(app)
    }

    /** 지금 지우면 무엇이 지워지는지 계산만 한다 */
    fun previewClean(context: Context) {
        val app = context.applicationContext
        val cutoff = computeCutoff(prefs(app))
        ioScope.launch {
            val preview = if (cutoff > 0L) PhotoCleaner.preview(app, cutoff) else CleanPreview(0, 0L, 0L, 0L)
            state.value = state.value.copy(preview = preview)
        }
    }

    /** 수동 삭제 (설정 화면에서 확인을 누른 경우) */
    fun cleanNow(context: Context) {
        runClean(context.applicationContext, "[수동] ")
    }

    private fun maybeWeeklyClean(context: Context) {
        val p = prefs(context)
        if (p.getBoolean(KEY_DELETE_ENABLED, false).not()) return
        if (System.currentTimeMillis() - p.getLong(KEY_LAST_DELETE, 0L) < DELETE_INTERVAL_MS) return
        if (computeCutoff(p) == 0L) return   // 두 계정의 백업 완료가 아직 확인되지 않음 -> 다음 기회에
        runClean(context, "")
    }

    private fun runClean(context: Context, label: String) {
        val p = prefs(context)
        val cutoff = computeCutoff(p)
        if (cutoff == 0L) {
            addLog(context, false, label + "삭제 안 함: 두 계정의 백업 완료가 아직 확인되지 않음")
            return
        }
        if (PhotoCleaner.supported.not()) {
            addLog(context, false, label + "삭제 안 함: 이 기기(Android 10 미만)에서는 지원하지 않음")
            return
        }
        if (state.value.cleaning) return
        state.value = state.value.copy(cleaning = true)
        ioScope.launch {
            val result = try {
                PhotoCleaner.clean(context, cutoff)
            } catch (e: Exception) {
                Log.e(TAG, "삭제 오류", e)
                null
            }
            if (result == null) {
                addLog(context, false, label + "삭제 중 오류")
            } else {
                p.edit().putLong(KEY_LAST_DELETE, System.currentTimeMillis()).apply()
                addLog(
                    context, result.failed == 0,
                    label + "삭제 ${result.deleted}개 (${formatSize(result.bytes)}), 실패 ${result.failed}개 " +
                        "— ${formatTime(cutoff)} 이전에 받은 파일"
                )
            }
            state.value = state.value.copy(cleaning = false, preview = null)
        }
    }

    /** 삭제 기능 점검: 점검용 파일을 만들었다가 지워 본다 (실제 사진·동영상은 건드리지 않음) */
    fun runCleanSelfTest(context: Context) {
        val app = context.applicationContext
        ioScope.launch {
            val r = PhotoCleaner.selfTest(app)
            addLog(
                app, r.failed == 0 && r.deleted > 0,
                "[삭제 점검] 점검용 파일 ${r.deleted}개 삭제, 실패 ${r.failed}개"
            )
        }
    }

    private fun formatSize(bytes: Long): String =
        if (bytes >= 1024L * 1024 * 1024) String.format(Locale.US, "%.1fGB", bytes / (1024.0 * 1024 * 1024))
        else String.format(Locale.US, "%.0fMB", bytes / (1024.0 * 1024))

    private fun formatTime(millis: Long): String =
        SimpleDateFormat("MM/dd HH:mm", Locale.KOREA).format(Date(millis))

    // ── 외부 점검용 상태 ────────────────────────────────────────────

    private val EMAIL_IN_TEXT = Regex("([A-Za-z0-9._%+-]{1,3})[A-Za-z0-9._%+-]*@([A-Za-z0-9.-]+)")

    /** 이메일을 앞 3글자만 남기고 가린다 (상태 조회는 터널을 켜면 인터넷에서도 보일 수 있음) */
    private fun maskEmails(text: String): String =
        EMAIL_IN_TEXT.replace(text) { m -> m.groupValues[1] + "***@" + m.groupValues[2] }

    /**
     * 집 서버의 점검 스크립트가 읽어 가는 현재 상태 (JSON).
     * 비밀 값은 넣지 않고, 계정 이메일은 가려서 넣는다.
     */
    fun statusJson(context: Context, versionName: String, versionCode: Int): String {
        val app = context.applicationContext
        val p = prefs(app)
        val now = System.currentTimeMillis()
        val enabled = p.getBoolean(KEY_ENABLED, false)
        val am = p.getString(KEY_EMAIL_AM, "") ?: ""
        val pm = p.getString(KEY_EMAIL_PM, "") ?: ""

        val logs = JSONArray()
        readLogs(p).take(8).forEach { log ->
            logs.put(
                JSONObject()
                    .put("time", log.timeMillis)
                    .put("ok", log.ok)
                    .put("message", maskEmails(log.message))
            )
        }
        val free = try {
            StatFs(Environment.getExternalStorageDirectory().path).availableBytes
        } catch (e: Exception) {
            -1L
        }
        return JSONObject()
            .put("app", "PhotoTransfer")
            .put("version", versionName)
            .put("version_code", versionCode)
            .put("now", now)
            .put("accessibility_connected", PhotosAccessibilityService.connected.value)
            .put("automation_running", PhotosAccessibilityService.running.value)
            .put("accounts_ready", am.isNotBlank() && pm.isNotBlank())
            .put("switch_enabled", enabled)
            .put("next_run", if (enabled) currentSlotStart(now) + SLOT_MS else 0L)
            .put("current_slot", currentSlotStart(now))
            .put("done_slot", p.getLong(KEY_DONE_SLOT, 0L))
            .put("account_am", maskEmails(am))
            .put("account_pm", maskEmails(pm))
            .put("backup_done_am", if (am.isBlank()) 0L else p.getLong(key(KEY_BACKUP_DONE_PREFIX, am), 0L))
            .put("backup_done_pm", if (pm.isBlank()) 0L else p.getLong(key(KEY_BACKUP_DONE_PREFIX, pm), 0L))
            .put("delete_enabled", p.getBoolean(KEY_DELETE_ENABLED, false))
            .put("delete_cutoff", computeCutoff(p))
            .put("last_delete", p.getLong(KEY_LAST_DELETE, 0L))
            .put("free_bytes", free)
            .put("logs", logs)
            .toString()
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
        val am = p.getString(KEY_EMAIL_AM, "") ?: ""
        val pm = p.getString(KEY_EMAIL_PM, "") ?: ""
        val old = state.value
        state.value = AutomationState(
            enabled = enabled,
            emailAm = am,
            emailPm = pm,
            nextRunMillis = if (enabled) currentSlotStart(System.currentTimeMillis()) + SLOT_MS else 0L,
            logs = readLogs(p),
            deleteEnabled = p.getBoolean(KEY_DELETE_ENABLED, false),
            doneAmMillis = if (am.isBlank()) 0L else p.getLong(key(KEY_BACKUP_DONE_PREFIX, am), 0L),
            donePmMillis = if (pm.isBlank()) 0L else p.getLong(key(KEY_BACKUP_DONE_PREFIX, pm), 0L),
            cutoffMillis = computeCutoff(p),
            lastDeleteMillis = p.getLong(KEY_LAST_DELETE, 0L),
            preview = old.preview,
            cleaning = old.cleaning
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
