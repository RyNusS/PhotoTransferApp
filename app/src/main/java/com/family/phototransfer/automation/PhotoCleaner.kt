package com.family.phototransfer.automation

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File

private const val TAG = "PhotoCleaner"

/** 삭제 대상 요약 */
data class CleanPreview(
    val count: Int,
    val bytes: Long,
    val oldestMillis: Long,
    val newestMillis: Long
)

/** 삭제 결과 */
data class CleanResult(val deleted: Int, val failed: Int, val bytes: Long)

/**
 * 수신 기기(Pixel)에 쌓인 사진·동영상 정리.
 *
 * 대상은 "지금 설치된 PTapp 이 직접 받아서 저장한 파일"뿐이다:
 * - Pictures 폴더 바로 아래의 사진, Movies 폴더 바로 아래의 동영상
 * - 그중에서도 이 앱이 만든 파일만 (안드로이드가 기록해 둔 "만든 앱" 정보로 구분)
 *
 * 다른 앱이 만든 파일이나 예전에 설치했던 PTapp 이 받은 파일은 건드리지 않는다.
 * 자기가 만든 파일만 지우므로 별도 저장소 권한이 필요 없고, 다른 파일을 잘못 지울 위험이 없다.
 *
 * "받은 시각"이 기준 시각보다 이른 파일만 지운다. 기준 시각은 호출하는 쪽
 * ([AccountSwitchScheduler])이 "두 계정 모두 백업 완료가 확인된 시각"으로 정한다.
 */
object PhotoCleaner {

    /** 삭제 기능 점검용 파일 이름 머리글 */
    const val TEST_PREFIX = "_ptapp_delete_test"

    private data class Item(val uri: Uri, val path: String, val size: Long, val receivedMillis: Long)

    /** "만든 앱" 정보는 Android 10 부터 있다. 그 이전 기기에서는 삭제 기능을 쓰지 않는다 */
    val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    fun preview(context: Context, cutoffMillis: Long): CleanPreview {
        val items = query(context).filter { it.receivedMillis < cutoffMillis && isTestFile(it).not() }
        return CleanPreview(
            count = items.size,
            bytes = items.sumOf { it.size },
            oldestMillis = items.minOfOrNull { it.receivedMillis } ?: 0L,
            newestMillis = items.maxOfOrNull { it.receivedMillis } ?: 0L
        )
    }

    /** 받은 시각이 [cutoffMillis] 보다 이른 파일을 지운다 */
    fun clean(context: Context, cutoffMillis: Long): CleanResult =
        deleteItems(context, query(context).filter { it.receivedMillis < cutoffMillis })

    /**
     * 삭제 기능 점검: 점검용 작은 파일을 하나 만든 뒤, 점검용 파일만 지워 본다.
     * 실제 사진·동영상은 건드리지 않는다.
     */
    fun selfTest(context: Context): CleanResult {
        createTestFile(context)
        return deleteItems(context, query(context).filter { isTestFile(it) })
    }

    private fun isTestFile(item: Item): Boolean = File(item.path).name.startsWith(TEST_PREFIX)

    private fun createTestFile(context: Context) {
        if (supported.not()) return
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, TEST_PREFIX + "_" + System.currentTimeMillis() + ".jpg")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES)
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                context.contentResolver.openOutputStream(uri)?.use { it.write(ByteArray(16)) }
            }
        } catch (e: Exception) {
            Log.w(TAG, "점검용 파일 만들기 실패: ${e.message}")
        }
    }

    private fun deleteItems(context: Context, items: List<Item>): CleanResult {
        var deleted = 0
        var failed = 0
        var bytes = 0L
        for (item in items) {
            val ok = try {
                context.contentResolver.delete(item.uri, null, null) > 0
            } catch (e: Exception) {
                Log.w(TAG, "삭제 실패: ${item.path} (${e.javaClass.simpleName})")
                false
            }
            if (ok) {
                deleted++
                bytes += item.size
            } else {
                failed++
            }
        }
        Log.i(TAG, "삭제 ${deleted}개, 실패 ${failed}개")
        return CleanResult(deleted, failed, bytes)
    }

    /** 이 앱이 만든 파일 중 Pictures 바로 아래의 사진 + Movies 바로 아래의 동영상 */
    private fun query(context: Context): List<Item> {
        if (supported.not()) return emptyList()
        val pictures = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        val movies = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        return queryDir(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, pictures) +
            queryDir(context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, movies)
    }

    private fun queryDir(context: Context, collection: Uri, dir: File): List<Item> {
        val result = mutableListOf<Item>()
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED
        )
        try {
            context.contentResolver.query(
                collection, projection,
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME + " = ?",
                arrayOf(context.packageName), null
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val dataCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val addedCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                val modifiedCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                while (c.moveToNext()) {
                    val path = c.getString(dataCol) ?: continue
                    val file = File(path)
                    // 폴더 바로 아래의 파일만 (하위 폴더 제외)
                    if (file.parentFile?.absolutePath != dir.absolutePath) continue
                    // 받은 시각: 목록에 추가된 시각과 파일 수정 시각 중 늦은 쪽 (늦을수록 덜 지워지는 안전한 쪽)
                    val received = maxOf(c.getLong(addedCol), c.getLong(modifiedCol)) * 1000L
                    result += Item(
                        uri = ContentUris.withAppendedId(collection, c.getLong(idCol)),
                        path = path,
                        size = c.getLong(sizeCol),
                        receivedMillis = received
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "파일 목록 조회 실패", e)
        }
        return result
    }
}
