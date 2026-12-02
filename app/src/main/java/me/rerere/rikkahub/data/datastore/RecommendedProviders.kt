package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.ProviderSetting

/**
 * 推荐的提供商列表，在提供商设置页右上角的推荐 Sheet 中展示。
 *
 * 自维护版本不再内置推荐项，提供商由公司后台统一下发。
 */
val RECOMMENDED_PROVIDERS: List<ProviderSetting> = emptyList()
