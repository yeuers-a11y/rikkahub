package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.ProviderSetting
import kotlin.uuid.Uuid

val DEFAULT_AUTO_MODEL_ID = Uuid.parse("b7055fb4-39f9-4042-a88a-0d80ed76cf08")

/** 快速入门页的 DeepSeek 迁移流程会直接跳到它 */
val DEEPSEEK_PROVIDER_ID = Uuid.parse("f099ad5b-ef03-446d-8e78-7e36787f780b")

/**
 * 内置提供商列表。
 *
 * 自维护版本不再预置任何第三方提供商，提供商全部由公司后台下发或用户自行添加。
 */
val DEFAULT_PROVIDERS: List<ProviderSetting> = emptyList()
