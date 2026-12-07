package com.lingospan.app

import android.content.ContentValues
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

class BridgeJsInterface(
    private val activity: MainActivity,
    private val otaManager: OtaUpdateManager
) {
    private val ioExecutor = Executors.newSingleThreadExecutor()

    @JavascriptInterface
    fun setRecordingState(active: Boolean, title: String?) {
        activity.runOnUiThread {
            activity.onRecordingStateChanged(active, title.orEmpty())
        }
    }

    @JavascriptInterface
    fun setSystemBarTheme(light: Boolean) {
        activity.runOnUiThread {
            activity.applySystemBarTheme(light)
        }
    }

    @JavascriptInterface
    fun checkForUpdates(userInitiated: Boolean) {
        otaManager.checkForUpdates(userInitiated)
    }

    @JavascriptInterface
    fun getVersionInfo(): String {
        val batteryTag = if (activity.isBatteryOptimizationIgnored()) "防休眠已啟用" else "建議允許不受電池最佳化限制"
        return "APK v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE}) · Web ${otaManager.getWebVersionLabel()} · $batteryTag"
    }

    @JavascriptInterface
    fun isBatteryOptimizationIgnored(): Boolean {
        return activity.isBatteryOptimizationIgnored()
    }

    @JavascriptInterface
    fun moveToBackground() {
        activity.runOnUiThread { activity.moveTaskToBack(true) }
    }

    @JavascriptInterface
    fun getMicPermission(): String {
        return activity.micPermissionState()
    }

    @JavascriptInterface
    fun requestMicPermission() {
        activity.runOnUiThread { activity.requestMicPermission() }
    }

    @JavascriptInterface
    fun openAppSettings() {
        activity.runOnUiThread { activity.openAppPermissionSettings() }
    }

    @JavascriptInterface
    fun requestBatteryWhitelist() {
        activity.runOnUiThread {
            activity.requestBatteryOptimizationExemption()
        }
    }

    @JavascriptInterface
    fun saveBase64File(filename: String, mimeType: String, base64Data: String, shareAfter: Boolean) {
        ioExecutor.execute {
            try {
                val safeName = filename.replace(Regex("[\\\\/:*?\"<>|]+"), "_").ifBlank { "lingospan-export" }
                val cleanMime = mimeType.ifBlank { "application/octet-stream" }
                val bytes = Base64.decode(base64Data, Base64.DEFAULT)

                // Always keep a shareable copy in cacheDir/exports for FileProvider
                val exportDir = File(activity.cacheDir, "exports").apply { mkdirs() }
                val shareFile = File(exportDir, safeName)
                FileOutputStream(shareFile).use { it.write(bytes) }

                // Also persist to public Downloads/LingoSpan folder (best effort)
                var savedToDownloads = false
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val values = ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                            put(MediaStore.MediaColumns.MIME_TYPE, cleanMime)
                            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/LingoSpan")
                        }
                        val uri = activity.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        if (uri != null) {
                            activity.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                            savedToDownloads = true
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        val dlDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "LingoSpan").apply { mkdirs() }
                        FileOutputStream(File(dlDir, safeName)).use { it.write(bytes) }
                        savedToDownloads = true
                    }
                } catch (_: Throwable) {
                    savedToDownloads = false
                }

                activity.runOnUiThread {
                    if (shareAfter) {
                        val contentUri = FileProvider.getUriForFile(
                            activity,
                            "${BuildConfig.APPLICATION_ID}.fileprovider",
                            shareFile
                        )
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = cleanMime
                            putExtra(Intent.EXTRA_STREAM, contentUri)
                            putExtra(Intent.EXTRA_SUBJECT, safeName)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        activity.startActivity(Intent.createChooser(shareIntent, "分享"))
                    } else if (savedToDownloads) {
                        Toast.makeText(activity, "已存至「下載/LingoSpan/$safeName」", Toast.LENGTH_LONG).show()
                    } else {
                        // Could not write to public storage: fall back to the share sheet so the file is not lost
                        val contentUri = FileProvider.getUriForFile(
                            activity,
                            "${BuildConfig.APPLICATION_ID}.fileprovider",
                            shareFile
                        )
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = cleanMime
                            putExtra(Intent.EXTRA_STREAM, contentUri)
                            putExtra(Intent.EXTRA_SUBJECT, safeName)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        activity.startActivity(Intent.createChooser(shareIntent, "無法直接存入下載資料夾，請選擇儲存位置"))
                    }
                }
            } catch (err: Throwable) {
                activity.runOnUiThread {
                    Toast.makeText(activity, "匯出失敗：${err.message ?: err}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
