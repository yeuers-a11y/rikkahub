package me.rerere.rikkahub.ui.components.ui.permission

import android.Manifest
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.core.app.ActivityCompat
import me.rerere.rikkahub.utils.NotificationUtil

/**
 * 返回一个函数：还没有通知权限、也没被拒绝过时弹出系统的申请框，其余情况什么也不做。
 * 在用户刚用到会发通知的功能时调用，一打开应用就问的话，用户还不知道通知有什么用。
 */
@Composable
fun rememberNotificationPermissionPrompt(): () -> Unit {
    val activity = LocalActivity.current
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || activity == null) return {}

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    return remember(activity, launcher) {
        {
            val permission = Manifest.permission.POST_NOTIFICATIONS
            val declined = ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
            if (!declined && !NotificationUtil.hasNotificationPermission(activity)) launcher.launch(permission)
        }
    }
}
