package com.family.phototransfer

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.family.phototransfer.automation.AccountSwitchScheduler
import com.family.phototransfer.util.DeviceCare
import com.family.phototransfer.util.NotificationHelper
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class PhotoTransferApp : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    override fun onCreate() {
        super.onCreate()
        // 알림 채널 등록 (앱 시작 시 1회)
        NotificationHelper.createChannel(this)
        // 저전력 수신 설정 로드 + 재부팅 기록 + 1분 간격 동작 기록
        DeviceCare.init(this)
        // 구글포토 계정 전환 예약 복원 (재부팅 후에도 01시·13시 알람 유지)
        AccountSwitchScheduler.init(this)
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()
}
