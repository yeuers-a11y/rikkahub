package me.rerere.rikkahub

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.runtime.Composer
import androidx.compose.runtime.tooling.ComposeStackTraceMode
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.common.android.appTempFolder
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.ChatDraftStore
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.remote.ModelsDevUpdater
import me.rerere.rikkahub.data.remote.config.RemoteConfigSync
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.data.sync.BackupManager
import me.rerere.rikkahub.data.sync.RestoreFailedException
import me.rerere.rikkahub.di.appModule
import me.rerere.rikkahub.di.dataSourceModule
import me.rerere.rikkahub.di.repositoryModule
import me.rerere.rikkahub.di.viewModelModule
import me.rerere.rikkahub.service.NetworkChangeWatcher
import me.rerere.rikkahub.utils.CrashHandler
import me.rerere.rikkahub.utils.DatabaseUtil
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.StartupTrace
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.sweepStaleStagingFiles
import org.koin.android.ext.android.get
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.androidx.workmanager.koin.workManagerFactory
import org.koin.core.context.startKoin
import java.io.File

private const val TAG = "RikkaHubApp"

const val CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID = "chat_completed"
const val CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID = "chat_live_update"
const val USER_REQUEST_NOTIFICATION_CHANNEL_ID = "user_request"

class RikkaHubApp : Application() {
    override fun onCreate() {
        super.onCreate()
        StartupTrace.mark("onCreate 开始")
        val processStartWallMs = System.currentTimeMillis()
        // Restore files and settings before eager Koin singletons or workers can access them.
        if (BackupManager.hasPendingRestoreWork(this)) {
            try {
                val restored = runBlocking(Dispatchers.IO) {
                    BackupManager.applyPendingRestore(this@RikkaHubApp, JsonInstant)
                }
                if (restored) {
                    Toast.makeText(this, R.string.backup_page_restore_success, Toast.LENGTH_LONG).show()
                }
            } catch (e: RestoreFailedException) {
                Log.e(TAG, "Backup restore rolled back", e)
                Toast.makeText(this, "备份恢复失败，已保留原数据。请重新导入备份。", Toast.LENGTH_LONG).show()
            }
        }
        startKoin {
            // release 包里不打 Koin 的初始化日志
            if (BuildConfig.DEBUG) androidLogger()
            androidContext(this@RikkaHubApp)
            workManagerFactory()
            modules(appModule, viewModelModule, dataSourceModule, repositoryModule)
        }
        StartupTrace.mark("Koin 启动完成")

        // 通知渠道是多次系统调用，放后台建，别占用冷启动主线程
        get<AppScope>().launch(Dispatchers.IO) {
            createNotificationChannel()
        }

        // set cursor window size to 32MB
        DatabaseUtil.setCursorWindowSize(32 * 1024 * 1024)

        // install crash handler
        CrashHandler.install(this)

        // 切换网络后让 SSH 工作区在新网络上重新建连
        startNetworkWatcher()

        // Load models.dev data for model capability matching, then refresh it in background
        updateModelsDev()

        // 拉取公司下发的基线配置（默认助手、AI 提供商、MCP 服务）
        startRemoteConfigSync()

        // 非紧急磁盘与数据库巡检放到首屏与首条消息预热之后串行执行，避免冷启动瞬间并发抢占 IO、SQLite 和 DataStore
        scheduleDeferredStartupMaintenance(processStartWallMs)

        StartupTrace.mark("onCreate 结束")
        StartupTrace.dump()

        // Composer.setDiagnosticStackTraceMode(ComposeStackTraceMode.Auto)
    }

    private fun scheduleDeferredStartupMaintenance(processStartWallMs: Long) {
        get<AppScope>().launch(Dispatchers.IO) {
            delay(3_500)
            deleteStaleChildren(appTempFolder, beforeMs = processStartWallMs)
            deleteStaleChildren(File(filesDir, FileFolders.TOOL_OUTPUTS), beforeMs = processStartWallMs)
            runCatching {
                get<WorkspaceManager>().cleanupAllTempDirs()
            }.onFailure {
                Log.e(TAG, "cleanupWorkspaceTempDirs failed", it)
            }
            runCatching {
                // 工作区目录由 WorkspaceManager.cleanupAllTempDirs 只扫文件区，避免遍历整个 rootfs
                val deleted = sweepStaleStagingFiles(filesDir, skipDirNames = setOf("workspaces"))
                if (deleted > 0) Log.i(TAG, "sweepAtomicStagingFiles: removed $deleted stale staging files")
            }.onFailure {
                Log.e(TAG, "sweepAtomicStagingFiles failed", it)
            }
            runCatching {
                get<SkillManager>().ensureBuiltinSkillsExtracted()
            }.onFailure {
                Log.e(TAG, "extractBuiltinSkills failed", it)
            }
            runCatching {
                get<WorkspaceRepository>().checkIntegrity()
            }.onFailure {
                Log.e(TAG, "checkWorkspaceIntegrity failed", it)
            }
            runCatching {
                get<FilesManager>().syncFolder()
            }.onFailure {
                Log.e(TAG, "syncManagedFiles failed", it)
            }
            runCatching {
                val conversationRepo = get<ConversationRepository>()
                get<ChatDraftStore>().pruneUnsaved { conversationRepo.existsConversationById(it) }
            }.onFailure {
                Log.e(TAG, "pruneChatDrafts failed", it)
            }
            runCatching {
                val count = get<SettingsStore>().incrementLaunchCount()
                Log.i(TAG, "incrementLaunchCount: $count")
            }.onFailure {
                Log.e(TAG, "incrementLaunchCount failed", it)
            }
        }
    }

    /** 只清理本次进程启动前遗留的文件/子目录，避免延迟执行时误删启动后刚创建的临时输出 */
    private fun deleteStaleChildren(dir: File, beforeMs: Long) {
        runCatching {
            if (!dir.exists()) return
            dir.listFiles()?.forEach { child ->
                if (child.lastModified() < beforeMs) {
                    child.deleteRecursively()
                }
            }
        }
    }

    private fun updateModelsDev() {
        // assets 里 1.5MB 的 catalog 解析很吃 CPU，延到首帧之后再跑
        get<AppScope>().launch(Dispatchers.Default) {
            delay(1_000)
            get<ModelsDevUpdater>().start()
        }
    }

    private fun startNetworkWatcher() {
        runCatching {
            get<NetworkChangeWatcher>().start()
        }.onFailure {
            Log.e(TAG, "startNetworkWatcher failed", it)
        }
    }

    private fun startRemoteConfigSync() {
        get<AppScope>().launch {
            // 首帧之后再同步，避免网络请求和设置写入跟冷启动抢 CPU
            delay(2_000)
            runCatching {
                get<RemoteConfigSync>().start()
            }.onFailure {
                Log.e(TAG, "startRemoteConfigSync failed", it)
            }
        }
    }

    private fun syncManagedFiles() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<FilesManager>().syncFolder()
            }.onFailure {
                Log.e(TAG, "syncManagedFiles failed", it)
            }
        }
    }

    private fun createNotificationChannel() {
        val notificationManager = NotificationManagerCompat.from(this)
        val chatCompletedChannel = NotificationChannelCompat
            .Builder(
                CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_HIGH
            )
            .setName(getString(R.string.notification_channel_chat_completed))
            .setVibrationEnabled(true)
            .build()
        notificationManager.createNotificationChannel(chatCompletedChannel)

        val userRequestChannel = NotificationChannelCompat
            .Builder(USER_REQUEST_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
            .setName(getString(R.string.notification_channel_user_request))
            .setVibrationEnabled(true)
            .build()
        notificationManager.createNotificationChannel(userRequestChannel)

        val chatLiveUpdateChannel = NotificationChannelCompat
            .Builder(
                CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_LOW
            )
            .setName(getString(R.string.notification_channel_chat_live_update))
            .setVibrationEnabled(false)
            .build()
        notificationManager.createNotificationChannel(chatLiveUpdateChannel)
    }

    override fun onTerminate() {
        super.onTerminate()
        get<AppScope>().cancel()
    }
}

class AppScope : CoroutineScope by CoroutineScope(
    SupervisorJob() +
        Dispatchers.Main +
        CoroutineName("AppScope") +
        CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "AppScope exception", e)
        }
)
