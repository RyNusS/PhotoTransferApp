package com.family.phototransfer.ui.settings

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.family.phototransfer.automation.AccountSwitchScheduler
import com.family.phototransfer.automation.AutomationState
import com.family.phototransfer.automation.DiagnosticReport
import com.family.phototransfer.automation.PhotosAccessibilityService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val PaPrimaryBlue   = Color(0xFF2D6BE4)
private val PaSuccessGreen  = Color(0xFF00C853)
private val PaErrorRed      = Color(0xFFFF4444)
private val PaTextPrimary   = Color(0xFFFFFFFF)
private val PaTextSecondary = Color(0xFF8B9BB4)

private fun formatTime(millis: Long): String =
    SimpleDateFormat("MM/dd HH:mm", Locale.KOREA).format(Date(millis))

/**
 * 설정 화면의 "구글포토 자동화" 구역.
 * - 접근성 서비스 켜기 안내 + 구글포토 화면 점검
 * - 계정 전환 예약(01시·13시), 수동 테스트, 실행 기록
 */
@Composable
fun PhotosAutomationSection() {
    val context = LocalContext.current
    val connected by PhotosAccessibilityService.connected.collectAsState()
    val running by PhotosAccessibilityService.running.collectAsState()
    val report by PhotosAccessibilityService.report.collectAsState()
    val auto by AccountSwitchScheduler.state.collectAsState()

    SettingsSection(title = "구글포토 자동화 (수신 기기)") {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (connected) Icons.Default.CheckCircle else Icons.Default.Warning,
                    null,
                    tint = if (connected) PaSuccessGreen else PaErrorRed,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        if (connected) "접근성 서비스 켜짐" else "접근성 서비스 꺼짐",
                        color = PaTextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium
                    )
                    Text(
                        "구글포토 화면의 버튼을 좌표가 아닌 이름으로 찾아 누르기 위해 필요합니다",
                        color = PaTextSecondary, fontSize = 11.sp
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            if (connected) {
                Button(
                    onClick = { PhotosAccessibilityService.instance?.runDiagnostic() },
                    enabled = running.not(),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = PaPrimaryBlue)
                ) {
                    Text(if (running) "작업 중... (구글포토가 잠시 열립니다)" else "구글포토 화면 점검")
                }
                Text(
                    "구글포토를 열어 필요한 버튼을 찾을 수 있는지 확인합니다. " +
                        "계정 창을 열었다 닫기만 하며 계정 전환이나 삭제는 하지 않습니다.",
                    color = PaTextSecondary, fontSize = 11.sp,
                    modifier = Modifier.padding(top = 6.dp)
                )
            } else {
                Button(
                    onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = PaPrimaryBlue)
                ) {
                    Text("접근성 설정 열기")
                }
                Text(
                    "설정 화면에서 \"Photo Transfer 구글포토 자동화\"를 찾아 켜 주세요.",
                    color = PaTextSecondary, fontSize = 11.sp,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }

            report?.let { DiagnosticResult(it) }

            Spacer(Modifier.height(16.dp))
            HorizontalDivider(color = PaTextSecondary.copy(alpha = 0.25f))
            Spacer(Modifier.height(12.dp))

            AccountSwitchContent(auto, connected, running)

            if (auto.accountsReady) {
                Spacer(Modifier.height(16.dp))
                HorizontalDivider(color = PaTextSecondary.copy(alpha = 0.25f))
                Spacer(Modifier.height(12.dp))
                CleanContent(auto)
            }
        }
    }
}

private fun formatSize(bytes: Long): String =
    if (bytes >= 1024L * 1024 * 1024) String.format(Locale.US, "%.1fGB", bytes / (1024.0 * 1024 * 1024))
    else String.format(Locale.US, "%.0fMB", bytes / (1024.0 * 1024))

@Composable
private fun CleanContent(auto: AutomationState) {
    val context = LocalContext.current
    var confirm by remember { mutableStateOf(false) }

    Text("자동 삭제 (주 1회)", color = PaTextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    Text(
        "두 계정 모두 \"백업 완료\"가 확인된 시각보다 먼저 받은 사진·동영상만 지웁니다. " +
            "이 앱이 받은 파일만 지우며, 확인되지 않으면 지우지 않습니다.",
        color = PaTextSecondary, fontSize = 11.sp
    )
    Spacer(Modifier.height(6.dp))
    Text(
        "백업 완료 확인 — ${auto.emailAm}: " +
            (if (auto.doneAmMillis > 0L) formatTime(auto.doneAmMillis) else "아직 없음"),
        color = PaTextPrimary, fontSize = 12.sp
    )
    Text(
        "백업 완료 확인 — ${auto.emailPm}: " +
            (if (auto.donePmMillis > 0L) formatTime(auto.donePmMillis) else "아직 없음"),
        color = PaTextPrimary, fontSize = 12.sp
    )
    Text(
        if (auto.cutoffMillis > 0L) "삭제 기준: ${formatTime(auto.cutoffMillis)} 이전에 받은 파일"
        else "삭제 기준: 아직 없음 (두 계정이 각각 12시간씩 백업을 마친 뒤부터 가능)",
        color = PaTextPrimary, fontSize = 12.sp
    )
    if (auto.lastDeleteMillis > 0L) {
        Text("마지막 삭제: ${formatTime(auto.lastDeleteMillis)}", color = PaTextSecondary, fontSize = 11.sp)
    }

    Spacer(Modifier.height(6.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text("주 1회 자동 삭제", color = PaTextPrimary, fontSize = 13.sp)
            Text(
                "마지막 삭제 후 7일이 지나면 계정 전환 뒤에 이어서 실행합니다.",
                color = PaTextSecondary, fontSize = 11.sp
            )
        }
        Switch(
            checked = auto.deleteEnabled,
            onCheckedChange = { AccountSwitchScheduler.setDeleteEnabled(context, it) }
        )
    }

    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = { AccountSwitchScheduler.previewClean(context) },
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(10.dp)
        ) {
            Text("삭제 대상 확인", fontSize = 13.sp)
        }
        OutlinedButton(
            onClick = { confirm = true },
            enabled = auto.cutoffMillis > 0L && auto.cleaning.not(),
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(10.dp)
        ) {
            Text(if (auto.cleaning) "삭제 중..." else "지금 삭제", fontSize = 13.sp)
        }
    }
    auto.preview?.let { p ->
        Text(
            if (p.count == 0) "삭제 대상: 없음"
            else "삭제 대상: ${p.count}개, ${formatSize(p.bytes)} " +
                "(${formatTime(p.oldestMillis)} ~ ${formatTime(p.newestMillis)} 에 받은 파일)",
            color = PaTextPrimary, fontSize = 12.sp,
            modifier = Modifier.padding(top = 6.dp)
        )
    }
    TextButton(onClick = { AccountSwitchScheduler.runCleanSelfTest(context) }) {
        Text("삭제 기능 점검 (점검용 파일만 만들었다 지움)", fontSize = 12.sp)
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("지금 삭제할까요?") },
            text = {
                Text(
                    "${formatTime(auto.cutoffMillis)} 이전에 받은 사진·동영상을 이 기기에서 지웁니다. " +
                        "지운 파일은 되돌릴 수 없습니다. (구글포토에 올라간 사본은 그대로 남습니다)"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    AccountSwitchScheduler.cleanNow(context)
                }) { Text("삭제") }
            },
            dismissButton = {
                TextButton(onClick = { confirm = false }) { Text("취소") }
            }
        )
    }
}

@Composable
private fun AccountSwitchContent(auto: AutomationState, connected: Boolean, running: Boolean) {
    val context = LocalContext.current

    Text("계정 전환", color = PaTextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    Spacer(Modifier.height(6.dp))

    if (auto.accountsReady.not()) {
        Text(
            "계정이 아직 등록되지 않았습니다. 위의 [구글포토 화면 점검]을 한 번 실행하면 " +
                "구글포토에 로그인된 두 계정이 자동으로 등록됩니다.",
            color = PaTextSecondary, fontSize = 11.sp
        )
        return
    }

    Text("01시 → ${auto.emailAm}", color = PaTextPrimary, fontSize = 12.sp)
    Text("13시 → ${auto.emailPm}", color = PaTextPrimary, fontSize = 12.sp)
    Row {
        TextButton(onClick = { AccountSwitchScheduler.swapAccounts(context) }) {
            Text("순서 바꾸기", fontSize = 12.sp)
        }
        TextButton(onClick = { AccountSwitchScheduler.clearAccounts(context) }) {
            Text("계정 다시 등록", fontSize = 12.sp)
        }
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text("자동 계정 전환 (01시·13시)", color = PaTextPrimary, fontSize = 13.sp)
            Text(
                if (auto.enabled) "다음 실행: ${formatTime(auto.nextRunMillis)}"
                else "기존 매크로를 끈 뒤에 켜 주세요. 둘이 동시에 동작하면 서로 엉킵니다.",
                color = PaTextSecondary, fontSize = 11.sp
            )
        }
        Switch(
            checked = auto.enabled,
            onCheckedChange = { AccountSwitchScheduler.setEnabled(context, it) }
        )
    }

    Spacer(Modifier.height(8.dp))
    OutlinedButton(
        onClick = { AccountSwitchScheduler.runNow(context) },
        enabled = connected && running.not(),
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp)
    ) {
        Text("지금 다른 계정으로 전환 (테스트)")
    }
    Text(
        "지금 로그인된 계정이 아닌 쪽으로 실제로 전환합니다. 한 번 더 누르면 원래 계정으로 돌아옵니다.",
        color = PaTextSecondary, fontSize = 11.sp,
        modifier = Modifier.padding(top = 6.dp)
    )

    if (auto.logs.isNotEmpty()) {
        Spacer(Modifier.height(12.dp))
        Text("최근 실행 기록", color = PaTextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        auto.logs.take(8).forEach { log ->
            Row(modifier = Modifier.padding(vertical = 3.dp)) {
                Text(
                    if (log.ok) "✓" else "✗",
                    color = if (log.ok) PaSuccessGreen else PaErrorRed,
                    fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.width(20.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(formatTime(log.timeMillis), color = PaTextSecondary, fontSize = 10.sp)
                    Text(log.message, color = PaTextPrimary, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun DiagnosticResult(report: DiagnosticReport) {
    val time = remember(report.timeMillis) {
        SimpleDateFormat("MM/dd HH:mm:ss", Locale.KOREA).format(Date(report.timeMillis))
    }
    Spacer(Modifier.height(14.dp))
    Text(
        if (report.allOk) "점검 결과: 모두 정상 ($time)" else "점검 결과: 확인 필요 ($time)",
        color = if (report.allOk) PaSuccessGreen else PaErrorRed,
        fontSize = 13.sp, fontWeight = FontWeight.SemiBold
    )
    report.error?.let {
        Text("오류: $it", color = PaErrorRed, fontSize = 11.sp)
    }
    Spacer(Modifier.height(6.dp))
    report.items.forEach { item ->
        Row(modifier = Modifier.padding(vertical = 3.dp)) {
            Text(
                if (item.ok) "✓" else "✗",
                color = if (item.ok) PaSuccessGreen else PaErrorRed,
                fontSize = 13.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.width(20.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(item.label, color = PaTextPrimary, fontSize = 12.sp)
                Text(item.detail, color = PaTextSecondary, fontSize = 11.sp)
            }
        }
    }
    report.dumpPath?.let {
        Text(
            "화면 구조 기록: $it",
            color = PaTextSecondary, fontSize = 10.sp,
            modifier = Modifier.padding(top = 6.dp)
        )
    }
}
