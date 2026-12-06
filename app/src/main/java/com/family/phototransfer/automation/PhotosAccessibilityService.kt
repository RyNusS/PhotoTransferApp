package com.family.phototransfer.automation

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.family.phototransfer.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG = "PhotosA11y"

/**
 * 구글포토 화면에서 찾아야 하는 요소들의 "내부 ID".
 *
 * 좌표가 아니라 이 ID(와 글자)로 버튼을 찾기 때문에 버튼 위치가 바뀌어도 동작한다.
 * 구글이 ID 자체를 바꾸면 [점검] 결과에 "못 찾음"으로 표시되므로 여기만 고치면 된다.
 * (2026-12-03, 구글포토 8.2.1 / Pixel 1 Android 10 에서 확인한 값)
 */
object PhotosUi {
    const val PKG = "com.google.android.apps.photos"

    /** 메인 화면 우측 상단 프로필 사진 (누르면 계정 창이 열림) */
    const val ID_ACCOUNT_DISC = "selected_account_disc"
    /** 계정 창: 현재 로그인된 계정의 이메일 */
    const val ID_CURRENT_EMAIL = "og_compact_header_secondary_text"
    /** 계정 창: 계정 목록 펼치기/접기 영역 */
    const val ID_ACCOUNT_HEADER = "og_bento_account_management_header_container"
    /** 계정 창: 전환 가능한 다른 계정 한 줄 */
    const val ID_OTHER_ACCOUNT_ROW = "og_bento_available_account_root"
    /** 계정 창: 다른 계정 줄 안의 이메일 */
    const val ID_OTHER_ACCOUNT_EMAIL = "og_secondary_account_information"
    /** 계정 창: 카드 제목 / 부제목 ("백업" / "백업 완료") */
    const val ID_CARD_TITLE = "og_bento_card_title"
    const val ID_CARD_SUBTITLE = "og_bento_card_subtitle"

    const val TEXT_BACKUP = "백업"
    const val TEXT_BACKUP_DONE = "백업 완료"
    /** 프로필 버튼 설명에 이 글자가 있으면 지금 계정은 백업 계정이 아니다 */
    const val TEXT_BACKUP_OFF = "사용 중지"
    /** 백업 계정 변경 확인 창의 버튼 */
    const val TEXT_SWITCH_CONFIRM = "전환"
}

/** 점검 항목 한 줄 */
data class CheckItem(val label: String, val ok: Boolean, val detail: String)

/** 점검 결과 */
data class DiagnosticReport(
    val timeMillis: Long,
    val items: List<CheckItem>,
    val dumpPath: String?,
    val error: String?
) {
    val allOk: Boolean get() = error == null && items.isNotEmpty() && items.all { it.ok }
}

/** 작업 결과 (성공 여부 + 사람이 읽을 설명) */
data class StepResult(
    val ok: Boolean,
    val message: String,
    /** 전환하기 전에 로그인돼 있던 계정 */
    val observedEmail: String? = null,
    /** 전환하기 전, 그 계정의 백업이 "백업 완료" 상태였는지 (15초 간격으로 두 번 확인) */
    val observedBackupDone: Boolean = false,
    /** 실제로 계정을 바꿨다면 바꾼 계정 */
    val switchedTo: String? = null
)

/**
 * 구글포토 화면을 읽고 조작하기 위한 접근성 서비스.
 *
 * - 화면 점검: 필요한 버튼을 찾을 수 있는지 확인 + 화면 구조 기록
 * - 계정 전환: 프로필 버튼 -> 계정 창 -> 원하는 이메일이 적힌 줄 누르기
 */
class PhotosAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: PhotosAccessibilityService? = null
            private set

        /** 접근성 서비스가 켜져 있는지 */
        val connected = MutableStateFlow(false)
        /** 점검/전환이 진행 중인지 */
        val running = MutableStateFlow(false)
        /** 마지막 점검 결과 */
        val report = MutableStateFlow<DiagnosticReport?>(null)

        private val EMAIL_REGEX = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        connected.value = true
        Log.i(TAG, "접근성 서비스 연결됨")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        connected.value = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        connected.value = false
        scope.cancel()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 화면 변화 이벤트는 사용하지 않는다 (필요할 때 직접 화면을 읽음)
    }

    override fun onInterrupt() {}

    // ── 계정 전환 ───────────────────────────────────────────────────

    /**
     * 구글포토 계정을 전환한다.
     *
     * @param target 전환할 계정 이메일. null 이면 [candidates] 중 "지금 계정이 아닌 쪽"으로 전환
     * @param candidates 등록된 두 계정
     * @param backToApp 끝난 뒤 PTapp 화면으로 돌아올지 (수동 테스트용). 예약 실행은 구글포토를 띄워 둔다
     */
    fun runAccountSwitch(
        target: String?,
        candidates: List<String>,
        backToApp: Boolean,
        onDone: (StepResult) -> Unit
    ) {
        if (running.value) {
            onDone(StepResult(false, "다른 작업이 진행 중이라 건너뜀"))
            return
        }
        running.value = true
        scope.launch {
            val wakeLock = wakeScreen()
            obsEmail = null
            obsDone = false
            switched = null
            obsDetail = ""
            val raw = try {
                switchAccount(target, candidates)
            } catch (e: Exception) {
                Log.e(TAG, "계정 전환 오류", e)
                StepResult(false, "오류: " + (e.message ?: e.javaClass.simpleName))
            }
            // 전환 전에 본 백업 상태를 기록 문구에 남긴다 (원격에서 원인을 볼 수 있게)
            val note = if (obsDetail.isBlank()) "" else " [전환 전 " + (if (obsDone) "백업 완료 확인" else "백업 완료 미확인") + ": " + obsDetail + "]"
            val result = raw.copy(
                message = raw.message + note,
                observedEmail = obsEmail, observedBackupDone = obsDone, switchedTo = switched
            )
            try {
                if (wakeLock.isHeld) wakeLock.release()
            } catch (_: Exception) {
            }
            running.value = false
            onDone(result)
            if (backToApp) returnToApp()
        }
    }

    // 한 번의 전환 작업 동안 관찰한 내용 (runAccountSwitch 가 결과에 담아 돌려준다)
    private var obsEmail: String? = null
    private var obsDone: Boolean = false
    private var switched: String? = null
    private var obsDetail: String = ""

    /**
     * 지금 로그인된 계정의 백업이 끝났는지 확인한다 (자동 삭제의 안전 조건으로 쓰임).
     * 잠깐 보이는 옛 표시에 속지 않도록 15초 간격으로 두 번 모두 "백업 완료"여야 하고,
     * 이 계정이 백업 계정이 아닌 경우("백업 사용 중지")는 완료로 치지 않는다.
     */
    private suspend fun observeBackupDone(root: AccessibilityNodeInfo): Boolean {
        val disc = findById(root, PhotosUi.ID_ACCOUNT_DISC).firstOrNull()?.contentDescription?.toString() ?: ""
        if (disc.contains(PhotosUi.TEXT_BACKUP_OFF)) {
            obsDetail = "이 계정은 백업 계정이 아님"
            return false
        }
        // 1) 메인 화면 표시로 확인 (보일 때만. 메인 화면에는 이 표시가 없을 때가 많다)
        if (mainBackupText(root) == PhotosUi.TEXT_BACKUP_DONE) {
            delay(15_000)
            val again = waitForPhotos(3_000)
            if (again != null && mainBackupText(again) == PhotosUi.TEXT_BACKUP_DONE) {
                obsDetail = "메인 화면 '백업 완료'"
                return true
            }
        }
        // 2) 계정 창의 백업 카드로 확인 ("백업 / 백업 완료"). 2026-12-05 부터 메인 화면 표시가
        //    보이지 않아 백업 완료가 기록되지 않았기 때문에 추가했다.
        return try {
            observeBackupCard()
        } catch (e: Exception) {
            obsDetail = "백업 카드 확인 중 오류"
            false
        } finally {
            backToMain()
        }
    }

    /** 계정 창을 열어 백업 카드가 15초 간격으로 두 번 모두 "백업 / 백업 완료"인지 본다 */
    private suspend fun observeBackupCard(): Boolean {
        var root = waitForPhotos(5_000) ?: return false
        if (findById(root, PhotosUi.ID_CURRENT_EMAIL).isEmpty()) {
            val discNode = findById(root, PhotosUi.ID_ACCOUNT_DISC).firstOrNull() ?: return false
            if (clickNode(discNode).not()) return false
            delay(3_000)
            root = waitForPhotos(5_000) ?: return false
        }
        val want = PhotosUi.TEXT_BACKUP + " / " + PhotosUi.TEXT_BACKUP_DONE
        val first = backupCardState(root)
        obsDetail = "백업 카드 '" + (first ?: "못 찾음") + "'"
        if (first != want) return false
        delay(15_000)
        root = waitForPhotos(5_000) ?: return false
        val second = backupCardState(root)
        obsDetail = "백업 카드 '" + (second ?: "못 찾음") + "'"
        return second == want
    }

    private suspend fun switchAccount(target: String?, candidates: List<String>): StepResult {
        var root = openPhotosMain() ?: return StepResult(false, "구글포토 화면을 열지 못함")

        val current = currentEmail(root)
            ?: return StepResult(false, "현재 계정을 읽지 못함 (프로필 버튼을 찾지 못함)")

        obsEmail = current
        obsDone = observeBackupDone(root)
        root = waitForPhotos(3_000) ?: root

        val goal = target
            ?: candidates.firstOrNull { it.equals(current, ignoreCase = true).not() }
            ?: return StepResult(false, "전환할 계정이 등록되지 않음")

        if (goal.equals(current, ignoreCase = true)) {
            // 보는 계정은 이미 맞음 -> 백업 계정만 확인
            val backup = ensureBackupAccount(goal)
            if (backup.ok.not()) return StepResult(false, "이미 $goal 계정이지만 ${backup.message}")
            val state = waitForPhotos(3_000)?.let { mainBackupText(it) } ?: "알 수 없음"
            return StepResult(true, "이미 $goal 계정, ${backup.message} (백업 상태: $state)")
        }

        // 1) 계정 창 열기
        val disc = findById(root, PhotosUi.ID_ACCOUNT_DISC).firstOrNull()
            ?: return StepResult(false, "프로필 버튼을 찾지 못함")
        if (clickNode(disc).not()) return StepResult(false, "프로필 버튼을 누르지 못함")
        delay(3_000)
        root = waitForPhotos(5_000) ?: return StepResult(false, "계정 창을 읽지 못함")

        // 2) 원하는 계정 줄 찾기 (목록이 접혀 있으면 펼침)
        var row = findAccountRowById(root, goal)
        if (row == null) {
            val header = findById(root, PhotosUi.ID_ACCOUNT_HEADER).firstOrNull()
            if (header != null && clickNode(header)) {
                delay(2_000)
                root = waitForPhotos(5_000) ?: root
                row = findAccountRowById(root, goal)
            }
        }
        // ID 가 바뀌었을 때를 대비한 2차 방법: 목록을 펼친 뒤에도 못 찾았을 때만 이메일 글자로 찾는다
        if (row == null) row = findAccountRowByText(root, goal)
        if (row == null) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            return StepResult(false, "계정 창에서 $goal 을 찾지 못함")
        }

        // 3) 누르고, 실제로 바뀌었는지 확인
        if (clickNode(row).not()) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            return StepResult(false, "$goal 줄을 누르지 못함")
        }
        var now: String? = null
        var latest: AccessibilityNodeInfo? = null
        for (i in 0 until 15) {
            delay(2_000)
            latest = waitForPhotos(3_000)
            now = latest?.let { currentEmail(it) }
            if (now != null && now.equals(goal, ignoreCase = true)) break
        }
        // 계정 창이 아직 열려 있으면 닫는다
        if (latest != null && findById(latest, PhotosUi.ID_CURRENT_EMAIL).isNotEmpty()) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            delay(2_000)
            latest = waitForPhotos(3_000) ?: latest
        }
        if (now == null || now.equals(goal, ignoreCase = true).not()) {
            return StepResult(false, "전환을 눌렀지만 확인 실패 (현재: ${now ?: "알 수 없음"})")
        }
        switched = goal

        // 4) 백업 계정도 같은 계정으로 맞춘다 (보는 계정과 백업 계정은 따로 설정됨)
        val backup = ensureBackupAccount(goal)
        if (backup.ok.not()) {
            return StepResult(false, "$goal 로 전환은 됐지만 ${backup.message}")
        }
        val state = waitForPhotos(3_000)?.let { mainBackupText(it) } ?: "알 수 없음"
        return StepResult(true, "$current → $goal 전환 완료, ${backup.message} (백업 상태: $state)")
    }

    /**
     * 백업 계정을 [goal] 로 맞춘다.
     *
     * 구글포토는 "보고 있는 계정"과 "백업하는 계정"이 따로라서, 계정만 바꾸면
     * 계정 창에 "다른 계정으로 백업 중"이라고 뜨고 이전 계정으로 계속 백업된다.
     * 경로: 계정 창 -> 백업 카드 -> 백업 설정 -> 계정 줄 -> 원하는 계정 -> [전환]
     */
    private suspend fun ensureBackupAccount(goal: String): StepResult {
        var root = waitForPhotos(5_000) ?: return StepResult(false, "백업 계정 확인 실패 (화면을 읽지 못함)")

        // 계정 창 열기
        if (findById(root, PhotosUi.ID_CURRENT_EMAIL).isEmpty()) {
            val disc = findById(root, PhotosUi.ID_ACCOUNT_DISC).firstOrNull()
                ?: return StepResult(false, "백업 계정 확인 실패 (프로필 버튼을 찾지 못함)")
            if (clickNode(disc).not()) return StepResult(false, "백업 계정 확인 실패 (프로필 버튼을 누르지 못함)")
            delay(3_000)
            root = waitForPhotos(5_000) ?: return StepResult(false, "백업 계정 확인 실패 (계정 창을 읽지 못함)")
        }

        // 백업 카드: 제목이 "백업"이면 보는 계정으로 백업 중, "다른 계정으로 백업 중"이면 불일치
        val card = findById(root, PhotosUi.ID_CARD_TITLE)
            .firstOrNull { it.text?.toString()?.contains(PhotosUi.TEXT_BACKUP) == true }
        if (card == null) {
            backToMain()
            return StepResult(false, "백업 계정 확인 실패 (계정 창에서 백업 카드를 찾지 못함)")
        }
        if (card.text?.toString() == PhotosUi.TEXT_BACKUP) {
            backToMain()
            return StepResult(true, "백업 계정 일치")
        }

        // 백업 설정 화면으로
        if (clickNode(card).not()) {
            backToMain()
            return StepResult(false, "백업 계정 변경 실패 (백업 카드를 누르지 못함)")
        }
        delay(4_000)
        root = waitForPhotos(5_000) ?: return StepResult(false, "백업 계정 변경 실패 (백업 설정 화면을 읽지 못함)")

        val accountRow = findEmailNodes(root).firstOrNull()
        if (accountRow == null) {
            backToMain()
            return StepResult(false, "백업 계정 변경 실패 (백업 설정에서 계정 줄을 찾지 못함)")
        }
        if (accountRow.text?.toString().equals(goal, ignoreCase = true)) {
            backToMain()
            return StepResult(true, "백업 계정 일치")
        }

        // 계정 선택 창 열기 -> 원하는 계정 누르기
        if (clickNode(accountRow).not()) {
            backToMain()
            return StepResult(false, "백업 계정 변경 실패 (계정 줄을 누르지 못함)")
        }
        delay(3_000)
        root = waitForPhotos(5_000) ?: return StepResult(false, "백업 계정 변경 실패 (계정 선택 창을 읽지 못함)")
        val choice = findEmailNodes(root).firstOrNull { it.text?.toString().equals(goal, ignoreCase = true) }
        if (choice == null || clickNode(choice).not()) {
            backToMain()
            return StepResult(false, "백업 계정 변경 실패 (선택 창에서 $goal 을 찾지 못함)")
        }
        delay(3_000)
        root = waitForPhotos(5_000) ?: return StepResult(false, "백업 계정 변경 실패 (확인 창을 읽지 못함)")

        // "백업을 이 계정으로 전환하시겠어요?" -> [전환]
        val confirm = findExactText(root, PhotosUi.TEXT_SWITCH_CONFIRM).firstOrNull()
        if (confirm != null) {
            clickNode(confirm)
            delay(4_000)
            root = waitForPhotos(5_000) ?: root
        }

        // 실제로 바뀌었는지 확인
        var changed = false
        for (i in 0 until 5) {
            val shown = findEmailNodes(root).firstOrNull()?.text?.toString()
            if (shown != null && shown.equals(goal, ignoreCase = true)) {
                changed = true
                break
            }
            delay(2_000)
            root = waitForPhotos(3_000) ?: root
        }
        backToMain()
        return if (changed) StepResult(true, "백업 계정도 $goal 로 변경")
        else StepResult(false, "백업 계정 변경을 눌렀지만 확인 실패")
    }

    /** 뒤로 가기를 눌러 구글포토 메인 화면(계정 창이 닫힌 상태)으로 돌아간다 */
    private suspend fun backToMain() {
        for (i in 0 until 5) {
            val root = waitForPhotos(2_000) ?: return   // 구글포토 밖으로 나갔으면 멈춤
            val onMain = findById(root, PhotosUi.ID_ACCOUNT_DISC).isNotEmpty() &&
                findById(root, PhotosUi.ID_CURRENT_EMAIL).isEmpty()
            if (onMain) return
            performGlobalAction(GLOBAL_ACTION_BACK)
            delay(1_500)
        }
    }

    // ── 점검 ────────────────────────────────────────────────────────

    /**
     * 구글포토를 열어 메인 화면과 계정 창의 구조를 파일로 기록하고,
     * 자동화에 필요한 요소를 찾을 수 있는지 확인한다.
     * 계정 전환이나 삭제는 하지 않는다 (계정 창을 열었다 닫기만 함).
     */
    fun runDiagnostic() {
        if (running.value) return
        running.value = true
        scope.launch {
            val items = mutableListOf<CheckItem>()
            val dump = StringBuilder()
            var error: String? = null
            try {
                diagnose(items, dump)
            } catch (e: Exception) {
                Log.e(TAG, "점검 오류", e)
                error = e.message ?: e.javaClass.simpleName
            }
            val path = saveDump(dump.toString())
            report.value = DiagnosticReport(System.currentTimeMillis(), items, path, error)
            running.value = false
            returnToApp()
        }
    }

    private suspend fun diagnose(items: MutableList<CheckItem>, dump: StringBuilder) {
        var root = openPhotosMain()
        if (root == null) {
            items += CheckItem("구글포토 실행", false, "구글포토 화면이 뜨지 않았습니다")
            return
        }
        items += CheckItem("구글포토 실행", true, "화면 확인됨")

        // 1) 메인 화면
        dump.append("===== 메인 화면 =====\n")
        dumpNode(root, 0, dump)

        val disc = findById(root, PhotosUi.ID_ACCOUNT_DISC).firstOrNull()
        items += CheckItem(
            "프로필 버튼 찾기", disc != null,
            disc?.contentDescription?.toString()?.replace("\n", " ") ?: "못 찾음 (ID 변경 가능성)"
        )
        val mainBackup = findByText(root, PhotosUi.TEXT_BACKUP).firstOrNull()
        items += CheckItem(
            "메인 화면 백업 상태 읽기", mainBackup != null,
            mainBackup?.text?.toString() ?: "백업 상태 글자가 보이지 않음"
        )
        if (disc == null) return

        // 2) 계정 창 열기
        val clicked = clickNode(disc)
        items += CheckItem("프로필 버튼 누르기", clicked, if (clicked) "누름" else "누를 수 없음")
        if (clicked.not()) return
        delay(3_000)
        root = waitForPhotos(5_000)
        if (root == null) {
            items += CheckItem("계정 창 열기", false, "계정 창 화면을 읽지 못했습니다")
            return
        }
        dump.append("\n===== 계정 창 =====\n")
        dumpNode(root, 0, dump)

        val current = findById(root, PhotosUi.ID_CURRENT_EMAIL).firstOrNull()?.text?.toString()
        items += CheckItem("현재 계정 읽기", current != null, current ?: "못 찾음")

        var others = otherAccountEmails(root)
        if (others.isEmpty()) {
            // 계정 목록이 접혀 있으면 펼친다
            val header = findById(root, PhotosUi.ID_ACCOUNT_HEADER).firstOrNull()
            if (header != null && clickNode(header)) {
                delay(2_000)
                root = waitForPhotos(5_000) ?: root
                dump.append("\n===== 계정 창 (목록 펼친 뒤) =====\n")
                dumpNode(root, 0, dump)
                others = otherAccountEmails(root)
            }
        }
        items += CheckItem(
            "전환할 다른 계정 찾기", others.isNotEmpty(),
            if (others.isEmpty()) "못 찾음" else others.joinToString(", ")
        )

        // 계정이 아직 등록되지 않았으면 지금 읽은 두 계정을 등록해 둔다
        if (current != null && others.size == 1) {
            AccountSwitchScheduler.registerAccountsIfEmpty(this, current, others[0])
        }

        val backupState = backupCardState(root)
        items += CheckItem(
            "계정 창 백업 상태 읽기", backupState != null,
            backupState ?: "백업 카드를 찾지 못함"
        )

        // 3) 계정 창 닫기 (아무것도 바꾸지 않음)
        performGlobalAction(GLOBAL_ACTION_BACK)
        delay(1_500)
    }

    // ── 화면 읽기 도우미 ────────────────────────────────────────────

    /** 화면이 꺼져 있으면 켠다 (화면 잠금 "없음" 전제). 작업이 끝나면 풀어 준다 */
    private fun wakeScreen(): PowerManager.WakeLock {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        @Suppress("DEPRECATION")
        val lock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "phototransfer:photos_automation"
        )
        lock.acquire(5 * 60 * 1000L)
        return lock
    }

    /** 구글포토를 열고 메인 화면(계정 창이 닫힌 상태)이 될 때까지 기다린다 */
    private suspend fun openPhotosMain(): AccessibilityNodeInfo? {
        val launch = packageManager.getLaunchIntentForPackage(PhotosUi.PKG) ?: return null
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launch)

        var root = waitForPhotos(20_000) ?: return null
        delay(3_000)
        root = waitForPhotos(5_000) ?: root

        // 계정 창이나 백업 설정 화면이 열린 채로 뜨는 경우(이전 작업이 중간에 끊긴 흔적)에는
        // 메인 화면이 나올 때까지 뒤로 가기
        if (findById(root, PhotosUi.ID_ACCOUNT_DISC).isEmpty() ||
            findById(root, PhotosUi.ID_CURRENT_EMAIL).isNotEmpty()
        ) {
            backToMain()
            delay(1_000)
            val after = waitForPhotos(5_000)
            if (after != null) {
                root = after
            } else {
                // 뒤로 가기로 구글포토 밖까지 나간 경우 다시 실행
                startActivity(launch)
                root = waitForPhotos(20_000) ?: return null
                delay(3_000)
                root = waitForPhotos(5_000) ?: root
            }
        }
        return root
    }

    /** 구글포토 화면이 맨 앞에 올 때까지 기다린다 */
    private suspend fun waitForPhotos(timeoutMs: Long): AccessibilityNodeInfo? {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < end) {
            val r = rootInActiveWindow
            if (r != null && r.packageName?.toString() == PhotosUi.PKG) return r
            delay(500)
        }
        return null
    }

    /** 현재 로그인된 계정 이메일. 계정 창이 열려 있으면 창에서, 아니면 프로필 버튼 설명에서 읽는다 */
    private fun currentEmail(root: AccessibilityNodeInfo): String? {
        findById(root, PhotosUi.ID_CURRENT_EMAIL).firstOrNull()?.text?.toString()?.let { return it }
        val desc = findById(root, PhotosUi.ID_ACCOUNT_DISC).firstOrNull()
            ?.contentDescription?.toString() ?: return null
        return EMAIL_REGEX.find(desc)?.value
    }

    /** 메인 화면 좌측 상단의 백업 상태 글자 */
    private fun mainBackupText(root: AccessibilityNodeInfo): String =
        findByText(root, PhotosUi.TEXT_BACKUP).firstOrNull()?.text?.toString() ?: "알 수 없음"

    /** 계정 창에서 원하는 이메일이 적힌 "다른 계정" 줄 */
    private fun findAccountRowById(root: AccessibilityNodeInfo, email: String): AccessibilityNodeInfo? =
        findById(root, PhotosUi.ID_OTHER_ACCOUNT_ROW).firstOrNull { row ->
            row.findAccessibilityNodeInfosByViewId(
                PhotosUi.PKG + ":id/" + PhotosUi.ID_OTHER_ACCOUNT_EMAIL
            ).orEmpty().any { it.text?.toString().equals(email, ignoreCase = true) }
        }

    /**
     * 이메일 글자로 계정 줄 찾기 (ID 가 바뀌었을 때의 대비책).
     * 같은 이메일이 "현재 계정" 표시와 "다른 계정으로 백업 중" 카드에도 나오므로 그 둘은 제외한다.
     * (제외하지 않으면 백업 카드를 눌러 엉뚱한 화면으로 들어간다)
     */
    private fun findAccountRowByText(root: AccessibilityNodeInfo, email: String): AccessibilityNodeInfo? =
        findExactText(root, email).firstOrNull {
            val id = it.viewIdResourceName ?: ""
            id.endsWith(PhotosUi.ID_CURRENT_EMAIL).not() && id.endsWith(PhotosUi.ID_CARD_SUBTITLE).not()
        }

    private fun findById(root: AccessibilityNodeInfo, id: String): List<AccessibilityNodeInfo> =
        root.findAccessibilityNodeInfosByViewId(PhotosUi.PKG + ":id/" + id).orEmpty()

    /**
     * 글자로 요소 찾기. 시스템 제공 검색(findAccessibilityNodeInfosByText)은 구글포토 메인 화면처럼
     * 새 방식(Compose)으로 그려진 영역의 글자를 찾지 못하므로, 화면 구조를 직접 훑어서 찾는다.
     */
    private fun findByText(root: AccessibilityNodeInfo, text: String): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        collectByText(root, text, 0, found)
        return found
    }

    private fun collectByText(
        node: AccessibilityNodeInfo?, text: String, depth: Int,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        if (node == null || depth > 60) return
        if (node.text?.toString()?.contains(text, ignoreCase = true) == true) out += node
        for (i in 0 until node.childCount) {
            collectByText(node.getChild(i), text, depth + 1, out)
        }
    }

    /** 글자가 정확히 일치하는 요소 찾기 */
    private fun findExactText(root: AccessibilityNodeInfo, text: String): List<AccessibilityNodeInfo> =
        findByText(root, text).filter { it.text?.toString()?.trim().equals(text, ignoreCase = true) }

    /** 글자가 이메일 주소인 요소들 (화면에 보이는 순서대로) */
    private fun findEmailNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> =
        findByText(root, "@").filter { EMAIL_REGEX.matches(it.text?.toString()?.trim() ?: "") }

    /** 계정 창에 보이는 "다른 계정"들의 이메일 */
    private fun otherAccountEmails(root: AccessibilityNodeInfo): List<String> =
        findById(root, PhotosUi.ID_OTHER_ACCOUNT_ROW).mapNotNull { row ->
            row.findAccessibilityNodeInfosByViewId(
                PhotosUi.PKG + ":id/" + PhotosUi.ID_OTHER_ACCOUNT_EMAIL
            ).orEmpty().firstOrNull()?.text?.toString()
        }

    /** 계정 창의 "백업" 카드 부제목 (예: "백업 완료") */
    private fun backupCardState(root: AccessibilityNodeInfo): String? {
        val title = findById(root, PhotosUi.ID_CARD_TITLE)
            .firstOrNull { it.text?.toString()?.contains(PhotosUi.TEXT_BACKUP) == true } ?: return null
        val card = title.parent ?: return null
        val subtitle = card.findAccessibilityNodeInfosByViewId(
            PhotosUi.PKG + ":id/" + PhotosUi.ID_CARD_SUBTITLE
        ).orEmpty().firstOrNull()?.text?.toString() ?: ""
        return (title.text?.toString() ?: "") + " / " + subtitle
    }

    /** 요소를 누른다. 자신이 누를 수 없는 요소면 누를 수 있는 부모를 찾아 올라간다 */
    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        var hops = 0
        while (n != null && hops < 6) {
            if (n.isClickable) return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            n = n.parent
            hops++
        }
        return false
    }

    private fun dumpNode(node: AccessibilityNodeInfo?, depth: Int, sb: StringBuilder) {
        if (node == null || depth > 60) return
        val rect = Rect()
        node.getBoundsInScreen(rect)
        sb.append("  ".repeat(depth))
            .append(node.className?.toString()?.substringAfterLast('.') ?: "?")
            .append(" | id=").append(node.viewIdResourceName?.substringAfter(":id/") ?: "")
            .append(" | text=").append(node.text?.toString()?.replace("\n", " ") ?: "")
            .append(" | desc=").append(node.contentDescription?.toString()?.replace("\n", " ") ?: "")
            .append(" | click=").append(node.isClickable)
            .append(" | ").append(rect.toShortString())
            .append('\n')
        for (i in 0 until node.childCount) {
            dumpNode(node.getChild(i), depth + 1, sb)
        }
    }

    /** 화면 구조 기록을 파일로 저장 (최근 10개만 보관) */
    private fun saveDump(text: String): String? {
        if (text.isBlank()) return null
        return try {
            val dir = File(getExternalFilesDir(null), "ui_dumps")
            dir.mkdirs()
            val name = "photos_ui_" +
                SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".txt"
            val file = File(dir, name)
            file.writeText(text)
            dir.listFiles()?.sortedByDescending { it.name }?.drop(10)?.forEach { it.delete() }
            file.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "기록 저장 실패", e)
            null
        }
    }

    /** 작업이 끝나면 PTapp 화면으로 돌아온다 */
    private fun returnToApp() {
        try {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            )
        } catch (e: Exception) {
            Log.w(TAG, "앱으로 돌아오기 실패: ${e.message}")
        }
    }
}
