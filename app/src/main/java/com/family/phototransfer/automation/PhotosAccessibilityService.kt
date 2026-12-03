package com.family.phototransfer.automation

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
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

/**
 * 구글포토 화면을 읽고 조작하기 위한 접근성 서비스.
 *
 * 1단계(현재): 화면 구조 기록 + 핵심 버튼을 찾을 수 있는지 점검
 * 이후 단계: 계정 전환, 백업 완료 확인
 */
class PhotosAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: PhotosAccessibilityService? = null
            private set

        /** 접근성 서비스가 켜져 있는지 */
        val connected = MutableStateFlow(false)
        /** 점검이 진행 중인지 */
        val running = MutableStateFlow(false)
        /** 마지막 점검 결과 */
        val report = MutableStateFlow<DiagnosticReport?>(null)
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
        val launch = packageManager.getLaunchIntentForPackage(PhotosUi.PKG)
        if (launch == null) {
            items += CheckItem("구글포토 실행", false, "구글포토 앱을 찾을 수 없습니다")
            return
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launch)

        var root = waitForPhotos(15_000)
        if (root == null) {
            items += CheckItem("구글포토 실행", false, "15초 안에 구글포토 화면이 뜨지 않았습니다")
            return
        }
        items += CheckItem("구글포토 실행", true, "화면 확인됨")
        delay(3_000)
        root = waitForPhotos(5_000) ?: root

        // 계정 창이 이미 열려 있는 상태로 뜨는 경우(이전 사용 흔적)에는 한 번 닫고 시작
        if (findById(root, PhotosUi.ID_CURRENT_EMAIL).isNotEmpty()) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            delay(2_000)
            root = waitForPhotos(5_000) ?: root
        }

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
        if (!clicked) return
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
        if (node.text?.toString()?.contains(text) == true) out += node
        for (i in 0 until node.childCount) {
            collectByText(node.getChild(i), text, depth + 1, out)
        }
    }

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
            .firstOrNull { it.text?.toString() == PhotosUi.TEXT_BACKUP } ?: return null
        val card = title.parent ?: return null
        return card.findAccessibilityNodeInfosByViewId(
            PhotosUi.PKG + ":id/" + PhotosUi.ID_CARD_SUBTITLE
        ).orEmpty().firstOrNull()?.text?.toString()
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

    /** 점검이 끝나면 PTapp 화면으로 돌아온다 */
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
