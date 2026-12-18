package me.rerere.rikkahub.di

import android.content.Context
import com.google.firebase.Firebase
import com.google.firebase.analytics.analytics
import com.google.firebase.crashlytics.crashlytics
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.ConversationMetaGenerator
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.ai.UsageRecorder
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.CodeModeSessionManager
import me.rerere.rikkahub.data.ai.tools.RemoteToolOutputCleaner
import me.rerere.rikkahub.data.ai.tools.local.LocalTools
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.AndroidBackgroundShellEnvironment
import me.rerere.rikkahub.service.BackgroundShellManager
import me.rerere.rikkahub.service.BackgroundShellRecord
import me.rerere.rikkahub.service.ChatNotificationManager
import me.rerere.rikkahub.service.ChatPresence
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.JsonRecords
import me.rerere.rikkahub.service.UserRequestNotifier
import me.rerere.rikkahub.utils.EmojiData
import me.rerere.rikkahub.utils.EmojiUtils
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.OkHttpClient
import org.koin.dsl.module

val appModule = module {
    single<Json> { JsonInstant }

    single {
        AppEventBus()
    }

    single {
        LocalTools()
    }

    single {
        AppScope()
    }

    single<EmojiData> {
        EmojiUtils.loadEmoji(get())
    }

    single {
        Firebase.crashlytics
    }

    single {
        Firebase.analytics
    }

    single {
        ChatPresence(appScope = get())
    }

    // 生成通知与业务解耦：ChatService 只发事件，通知由这里消费；
    // createdAtStart 保证进程启动即订阅，否则后台生成的事件会因无订阅者而丢失
    single(createdAtStart = true) {
        ChatNotificationManager(
            context = get(),
            appScope = get(),
            eventBus = get(),
            settingsStore = get(),
            presence = get(),
        )
    }

    single {
        UserRequestNotifier(
            context = get(),
            conversationRepo = get(),
            presence = get(),
            mcpManager = get(),
            appScope = get(),
        )
    }

    single {
        CodeModeSessionManager().apply {
            startReaper(get<AppScope>())
        }
    }

    single {
        val koinScope = this
        ChatToolFactory(
            context = get(),
            conversationRepository = get(),
            localTools = get(),
            mcpManager = get(),
            skillManager = get(),
            workspaceRepository = get(),
            backgroundShellManager = get(),
            filesManager = get(),
            codeModeSessionManager = get(),
            toolOutputStore = get(),
            remoteToolOutputCleaner = get<WorkspaceRepository>().let { workspaceRepository ->
                RemoteToolOutputCleaner(
                    scope = get<AppScope>(),
                    runCommand = { workspaceId, command ->
                        workspaceRepository.executeCommand(id = workspaceId, command = command, timeoutMillis = 30_000)
                    },
                )
            },
            httpClient = lazy { koinScope.get<OkHttpClient>() },
        )
    }

    single {
        BackgroundShellManager(
            environment = AndroidBackgroundShellEnvironment(
                context = get(),
                workspaceRepository = get(),
                conversationRepository = get(),
            ),
            // 只对这台设备有意义，不跟着系统备份迁移到别的手机上
            records = JsonRecords(
                dir = get<Context>().noBackupFilesDir.resolve("background_shells"),
                serializer = BackgroundShellRecord.serializer(),
                idOf = { it.id },
            ),
            networkState = get(),
            scope = get<AppScope>(),
        )
    }

    single {
        val koinScope = this
        ChatRequestFactory(
            context = get(),
            // 网络客户端、BoringSSL 信任库与提供商实例延后到首帧之后后台预热或真正发请求时构造，不阻塞冷启动首屏
            providerManager = lazy { koinScope.get<ProviderManager>() },
            usageRecorder = lazy { koinScope.get<UsageRecorder>() },
            chatToolFactory = get(),
            networkState = get(),
            templateTransformer = get(),
            workspaceRepository = get(),
        )
    }

    single {
        val koinScope = this
        ChatService(
            context = get(),
            appScope = get(),
            appEventBus = get(),
            settingsStore = get(),
            conversationRepo = get(),
            requestFactory = get(),
            translationHandler = lazy { koinScope.get<TranslationHandler>() },
            metaGenerator = lazy { koinScope.get<ConversationMetaGenerator>() },
            mcpManager = get(),
            filesManager = get(),
            folderRepository = get(),
            backgroundShellManager = get(),
            draftStore = get(),
            codeModeSessionManager = get(),
            toolOutputStore = get(),
            userRequestNotifier = get(),
        )
    }
}
