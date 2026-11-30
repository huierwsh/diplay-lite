package com.shilapi.diplay.lite.update

import android.content.Context
import com.shilapi.diplay.lite.BuildConfig

internal object UpdateConfig {
    const val REPO_OWNER = "wangliunian"
    const val REPO_NAME = "diplay-lite"

    const val API_LATEST = "https://gitee.com/api/v5/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
    const val RELEASE_PAGE = "https://gitee.com/$REPO_OWNER/$REPO_NAME/releases"

    const val EXPECTED_CERT_SHA256 = "21703B447A96BCB57D30EFFA7E80910795631DD70525BD35D5F6B4A91F2201AE"

    const val CONNECT_TIMEOUT_MILLIS = 10_000
    const val READ_TIMEOUT_MILLIS = 20_000
    const val CHECK_TOTAL_MILLIS = 20_000L
    const val MAX_JSON_BYTES = 64 * 1024

    const val DOWNLOAD_CONNECT_TIMEOUT_MILLIS = 10_000
    const val DOWNLOAD_READ_TIMEOUT_MILLIS = 30_000
    const val DOWNLOAD_TOTAL_MILLIS = 10 * 60_000L
    const val DOWNLOAD_STALL_MILLIS = 30_000L
    const val MAX_APK_BYTES = 100L * 1024 * 1024

    const val APK_PACKAGE_NAME = BuildConfig.APPLICATION_ID

    fun updateDir(context: Context): java.io.File =
        (context.getExternalFilesDir("update") ?: java.io.File(context.filesDir, "update")).apply { mkdirs() }
}
