package com.kadaliao.kaixinguo.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import android.widget.Toast
import com.kadaliao.kaixinguo.DebugCategory
import com.kadaliao.kaixinguo.DebugCenter

class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val sessionId = intent.getIntExtra(EXTRA_SESSION_ID, -1)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        val otherPackage = intent.getStringExtra(PackageInstaller.EXTRA_OTHER_PACKAGE_NAME).orEmpty()
        val developerVerificationReason = intent.getStringExtra(
            "android.content.pm.extra.DEVELOPER_VERIFICATION_FAILURE_REASON",
        ).orEmpty()
        Log.i(
            "KaixinguoUpdater",
            "PackageInstaller callback: manufacturer=${Build.MANUFACTURER}, model=${Build.MODEL}, " +
                "sdk=${Build.VERSION.SDK_INT}, sessionId=$sessionId, status=$status, " +
                "message=$message, otherPackage=$otherPackage, " +
                "developerVerificationReason=$developerVerificationReason, " +
                "extras=${intent.extras?.keySet()?.sorted()?.joinToString()}",
        )
        DebugCenter.recordCritical(DebugCategory.UPDATE_INSTALL, "install_callback sessionId=" + sessionId + " status=" + status + " otherPkg=" + otherPackage + " message=" + message)
        val detailMessage = AppUpdater.installStatusDetail(message, otherPackage, developerVerificationReason)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmation != null) {
                    AppUpdater.saveInstallConfirmation(context, sessionId, confirmation)
                    Log.i(
                        "KaixinguoUpdater",
                        "PackageInstaller is waiting for explicit user confirmation; " +
                            "stored intent for foreground Activity launch, sessionId=$sessionId " +
                            "manufacturer=${Build.MANUFACTURER} model=${Build.MODEL} sdk=${Build.VERSION.SDK_INT}",
                    )
                    AppUpdater.recordInstallStatus(context, sessionId, status, message)
                    Toast.makeText(context, "安装包已准备好，请返回更新窗口点击「继续安装」", Toast.LENGTH_LONG).show()
                } else {
                    Log.w("KaixinguoUpdater", "Install confirmation status had no Intent")
                    AppUpdater.recordInstallStatus(
                        context,
                        sessionId,
                        PackageInstaller.STATUS_FAILURE,
                        "系统未提供安装确认界面",
                    )
                    Toast.makeText(context, "系统未提供安装确认界面，请重试", Toast.LENGTH_LONG).show()
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                AppUpdater.recordInstallStatus(context, sessionId, status, message)
                Log.i("KaixinguoUpdater", "Package update completed")
                Toast.makeText(context, "开心果已更新", Toast.LENGTH_LONG).show()
            }
            else -> {
                AppUpdater.recordInstallStatus(context, sessionId, status, detailMessage)
                Log.w(
                    "KaixinguoUpdater",
                    "Package update failed: status=$status message=$message details=$detailMessage sessionId=$sessionId",
                )
                Toast.makeText(
                    context,
                    if (detailMessage.isBlank()) "安装未完成（状态码 $status），可重试安装" else "安装未完成：$detailMessage",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    companion object {
        const val ACTION_INSTALL_STATUS = "com.kadaliao.kaixinguo.UPDATE_INSTALL_STATUS"
        const val EXTRA_SESSION_ID = "session_id"
    }
}
