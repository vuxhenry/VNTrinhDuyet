package com.vntrinhduyet.tv.ota

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.Window
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.vntrinhduyet.tv.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class OtaReleaseInfo(
    val version: String,
    val versionCode: Int,
    val apkUrl: String,
    val changelog: String
)

/**
 * Checks for OTA updates from https://github.com/vuxhenry/MyApps (VNTrinhDuyet/version.json),
 * downloads the signed APK with progress feedback, and launches Android package installation.
 */
object OtaUpdateManager {

    const val VERSION_JSON_URL =
        "https://raw.githubusercontent.com/vuxhenry/MyApps/main/VNTrinhDuyet/version.json"

    fun getCurrentVersionName(context: Context): String {
        return runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"
        }.getOrDefault("1.0.0")
    }

    fun getCurrentVersionCode(context: Context): Long {
        return runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            PackageInfoCompat.getLongVersionCode(info)
        }.getOrDefault(1L)
    }

    suspend fun fetchLatestRelease(): Result<OtaReleaseInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val url = URL("$VERSION_JSON_URL?t=${System.currentTimeMillis()}")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 12_000
                readTimeout = 12_000
                useCaches = false
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", "VNTrinhDuyet-TV")
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code")
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                OtaReleaseInfo(
                    version = json.optString("version", "1.0.0"),
                    versionCode = json.optInt("versionCode", 1),
                    apkUrl = json.optString("apkUrl", ""),
                    changelog = json.optString("changelog", "")
                )
            } finally {
                conn.disconnect()
            }
        }
    }

    fun checkForUpdate(
        context: Context,
        scope: CoroutineScope,
        silentIfUpToDate: Boolean
    ) {
        scope.launch {
            if (!silentIfUpToDate) {
                Toast.makeText(context, "Đang kiểm tra bản cập nhật mới…", Toast.LENGTH_SHORT).show()
            }
            val result = fetchLatestRelease()
            result.onSuccess { release ->
                val currentCode = getCurrentVersionCode(context)
                if (release.versionCode > currentCode && release.apkUrl.isNotBlank()) {
                    showUpdateDialog(context, scope, release)
                } else if (!silentIfUpToDate) {
                    Toast.makeText(
                        context,
                        "Bạn đang dùng phiên bản mới nhất (v${getCurrentVersionName(context)}).",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }.onFailure { err ->
                if (!silentIfUpToDate) {
                    Toast.makeText(
                        context,
                        "Không thể kiểm tra cập nhật: ${err.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun showUpdateDialog(
        context: Context,
        scope: CoroutineScope,
        release: OtaReleaseInfo
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val dialog = Dialog(context, R.style.Theme_VNTrinhDuyetTV_Dialog)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(context, R.drawable.bg_tv_dialog)
            setPadding(dp(24), dp(22), dp(24), dp(22))
            layoutParams = LinearLayout.LayoutParams(dp(540), LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val tvTitle = TextView(context).apply {
            text = "Có bản cập nhật mới: v${release.version}"
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 19f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }

        val tvInfo = TextView(context).apply {
            text = "Phiên bản hiện tại: v${getCurrentVersionName(context)}\n\n${release.changelog.ifBlank { "Cải thiện hiệu năng và sửa lỗi." }}"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 14f
            setPadding(0, dp(12), 0, dp(14))
        }

        val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(8)
            ).apply { bottomMargin = dp(8) }
        }

        val tvProgress = TextView(context).apply {
            text = ""
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 13f
            visibility = View.GONE
            setPadding(0, 0, 0, dp(10))
        }

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }

        val btnLater = AppCompatButton(context).apply {
            text = "Để sau"
            isAllCaps = false
            setTextColor(Color.parseColor("#F8FAFC"))
            background = ContextCompat.getDrawable(context, R.drawable.bg_tv_button)
            isFocusable = true
            setPadding(dp(18), 0, dp(18), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(42)
            ).apply { marginEnd = dp(10) }
            setOnClickListener { dialog.dismiss() }
        }

        val btnUpdate = AppCompatButton(context).apply {
            text = "Cập nhật ngay"
            isAllCaps = false
            setTextColor(Color.parseColor("#F8FAFC"))
            background = ContextCompat.getDrawable(context, R.drawable.bg_tv_button)
            isFocusable = true
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(42)
            )
        }

        btnUpdate.setOnClickListener {
            btnUpdate.isEnabled = false
            btnLater.isEnabled = false
            progressBar.visibility = View.VISIBLE
            tvProgress.visibility = View.VISIBLE
            tvProgress.text = "Đang tải bản cập nhật…"

            scope.launch {
                val downloadResult = downloadApk(context, release.apkUrl) { percent ->
                    tvProgress.post {
                        progressBar.progress = percent
                        tvProgress.text = "Đang tải bản cập nhật: $percent%"
                    }
                }
                downloadResult.onSuccess { apkFile ->
                    dialog.dismiss()
                    installApk(context, apkFile)
                }.onFailure { err ->
                    btnUpdate.isEnabled = true
                    btnLater.isEnabled = true
                    tvProgress.text = "Lỗi tải cập nhật: ${err.message}"
                }
            }
        }

        btnRow.addView(btnLater)
        btnRow.addView(btnUpdate)
        container.addView(tvTitle)
        container.addView(tvInfo)
        container.addView(progressBar)
        container.addView(tvProgress)
        container.addView(btnRow)

        dialog.setContentView(container)
        dialog.show()
        btnUpdate.requestFocus()
    }

    private suspend fun downloadApk(
        context: Context,
        apkUrl: String,
        onProgress: (Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val otaDir = File(context.cacheDir, "ota").apply { mkdirs() }
            val outFile = File(otaDir, "VNTrinhDuyet-update.apk")
            if (outFile.exists()) outFile.delete()

            val conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "VNTrinhDuyet-TV")
            }
            try {
                if (conn.responseCode !in 200..299) {
                    throw IllegalStateException("HTTP ${conn.responseCode}")
                }
                val totalBytes = conn.contentLengthLong
                BufferedInputStream(conn.inputStream, 16 * 1024).use { input ->
                    FileOutputStream(outFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var downloaded = 0L
                        var lastPct = -1
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (totalBytes > 0) {
                                val pct = ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                        output.flush()
                    }
                }
                onProgress(100)
                outFile
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun installApk(context: Context, apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            Toast.makeText(
                context,
                "Vui lòng cấp quyền 'Cài đặt ứng dụng không xác định' cho VN Trình Duyệt TV rồi thử lại.",
                Toast.LENGTH_LONG
            ).show()
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(settingsIntent) }
            return
        }

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
    }
}
