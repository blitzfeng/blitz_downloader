package com.blitz.downloader.config

import android.content.Context

/**
 * 用户可在设置页调整的偏好项（SharedPreferences）。
 *
 * 与 [AppConfig] 的区别：[AppConfig] 是编译期常量，这里是运行时可改的用户偏好。
 * 读取一律走 getter，不做内存缓存——设置页改完后其他页面下次查询就能拿到新值，
 * 不需要跨 Activity 的变更通知。
 */
object AppSettings {
    fun diagnostics(context: Context) = context.getSharedPreferences("ai_diagnostics", Context.MODE_PRIVATE)
    fun resetThreads(context: Context) {
        diagnostics(context).edit().putString("epoch", java.util.UUID.randomUUID().toString()).apply()
    }
    fun focus(context: Context) = diagnostics(context).getStringSet("focus",emptySet()).orEmpty()
        .mapNotNull { it.toLongOrNull() }


    private const val PREFS_NAME = "blitz_app_settings"

    /** 标签多选筛选是否取交集（true = 同时含全部选中标签；false = 含任一即可）。 */
    private const val KEY_TAG_FILTER_MATCH_ALL = "tag_filter_match_all"

    /** 视频下载画质偏好，存 [VideoQualityPreference.name]；见该枚举的 KDoc。 */
    private const val KEY_VIDEO_QUALITY_PREFERENCE = "video_quality_preference"

    /** 批量打标签弹窗自动预勾选的高频阈值（1-5，默认 2）。 */
    private const val KEY_HIGH_FREQ_TAG_THRESHOLD = "high_freq_tag_threshold"

    /** `author_tag_frequency` 缓存表上次全量重算的时间戳（0 = 从未分析）。 */
    private const val KEY_TAG_FREQ_LAST_ANALYZED_AT = "tag_freq_last_analyzed_at"

    /**
     * 是否启用 AI 建议标签功能（`ai-tag-suggestions`），默认 `false`。
     * 涉及把视频封面/关键帧、文案发给第三方 LLM 服务，不能默认开启。
     */
    private const val KEY_AI_SUGGESTION_ENABLED = "ai_suggestion_enabled"
    private const val KEY_COMMON_THRESHOLD_RULES = "common_threshold_rules"
    internal const val MAX_COMMON_THRESHOLD_RULES_LENGTH = 1_000

    /**
     * Gemini API Key，**明文存储**（用户决策：当前阶段不引入 `androidx.security:security-crypto`）。
     * 与其余非敏感偏好同等对待，走同一个 `blitz_app_settings` 文件——不要在任何日志/异常堆栈
     * 里打印这个值，遵循项目"日志不打印 Cookie/msToken"的既有基调。
     */
    private const val KEY_GEMINI_API_KEY = "gemini_api_key"
    private const val KEY_AI_SERVICE = "ai_service"
    private const val KEY_VERTEX_API_KEY = "vertex_api_key"
    private const val KEY_VERTEX_MODEL = "vertex_model"
    private const val KEY_AI_PRIORITY = "ai_service_priority"
    private const val OPENAI_PREFS = "blitz_openai_settings"
    private const val KEY_OPENAI_API_KEY = "openai_api_key"
    private const val KEY_OPENAI_MODEL = "openai_model"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * 管理页标签栏多选时的匹配方式，默认 **交集**：
     * 选中越多结果越少，符合「叠加筛选」的直觉。关掉则变为并集（含任一标签即命中）。
     */
    fun isTagFilterMatchAll(context: Context): Boolean =
        prefs(context).getBoolean(KEY_TAG_FILTER_MATCH_ALL, true)

    fun setTagFilterMatchAll(context: Context, matchAll: Boolean) {
        prefs(context).edit().putBoolean(KEY_TAG_FILTER_MATCH_ALL, matchAll).apply()
    }

    /**
     * 批量下载列表接口挑选视频直链时的画质偏好，默认 [VideoQualityPreference.HIGHEST]。
     * 只影响**之后**新加载的列表页/续拉页，已经映射进内存的 [com.blitz.downloader.model.VideoItemUiModel]
     * 不会跟着改（下载直链在取数时就已经选定），改完需要重新进入/刷新列表页才生效。
     */
    fun getVideoQualityPreference(context: Context): VideoQualityPreference {
        val name = prefs(context).getString(KEY_VIDEO_QUALITY_PREFERENCE, null)
        return VideoQualityPreference.entries.firstOrNull { it.name == name }
            ?: VideoQualityPreference.HIGHEST
    }

    fun setVideoQualityPreference(context: Context, preference: VideoQualityPreference) {
        prefs(context).edit().putString(KEY_VIDEO_QUALITY_PREFERENCE, preference.name).apply()
    }

    /**
     * 批量打标签弹窗自动预勾选的高频阈值：某作者名下出现次数达到该值即算高频标签。
     * 默认 2（次），范围 1-5。只影响 `author_tag_frequency` 缓存表的**读取**过滤，
     * 改这个值不需要重新分析，见 [com.blitz.downloader.data.VideoTagRepository.getHighFrequencyTagsForAuthor]。
     */
    fun getHighFrequencyTagThreshold(context: Context): Int =
        prefs(context).getInt(KEY_HIGH_FREQ_TAG_THRESHOLD, 2).coerceIn(1, 5)

    fun setHighFrequencyTagThreshold(context: Context, threshold: Int) {
        prefs(context).edit().putInt(KEY_HIGH_FREQ_TAG_THRESHOLD, threshold.coerceIn(1, 5)).apply()
    }

    /** `author_tag_frequency` 缓存表上次全量重算的时间戳，0 表示从未分析过。 */
    fun getTagFrequencyLastAnalyzedAtMillis(context: Context): Long =
        prefs(context).getLong(KEY_TAG_FREQ_LAST_ANALYZED_AT, 0L)

    fun setTagFrequencyLastAnalyzedAtMillis(context: Context, millis: Long) {
        prefs(context).edit().putLong(KEY_TAG_FREQ_LAST_ANALYZED_AT, millis).apply()
    }

    /** 是否启用 AI 建议标签功能，默认关闭。设置页「AI 建议」按钮/入口按这个值决定是否展示。 */
    private const val KEY_AI_IMAGE_DIVISOR = "ai_image_divisor"

    fun aiImageDivisor(context: Context): Int =
        when (val value = prefs(context).getInt(KEY_AI_IMAGE_DIVISOR, 1)) {
            2, 4 -> value
            else -> 1
        }

    fun setAiImageDivisor(context: Context, divisor: Int) {
        require(divisor == 1 || divisor == 2 || divisor == 4)
        prefs(context).edit().putInt(KEY_AI_IMAGE_DIVISOR, divisor).apply()
    }

    fun isAiSuggestionEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AI_SUGGESTION_ENABLED, false)

    fun setAiSuggestionEnabled(context: Context, enabled: Boolean) {
        if (!enabled) com.blitz.downloader.data.VideoSettings.revoke(context)
        resetThreads(context)
        prefs(context).edit().putBoolean(KEY_AI_SUGGESTION_ENABLED, enabled).apply()
    }

    internal fun getCommonThresholdRules(context: Context): String? =
        prefs(context).getString(KEY_COMMON_THRESHOLD_RULES, null)

    internal fun setCommonThresholdRules(context: Context, rules: String) {
        val text = rules.trim()
        require(text.length <= MAX_COMMON_THRESHOLD_RULES_LENGTH)
        prefs(context).edit().putString(KEY_COMMON_THRESHOLD_RULES, text.takeIf { it.isNotEmpty() }).apply()
    }

    /** Gemini API Key，未配置时返回空字符串（不是 `null`，避免调用方到处判空）。 */
    fun getGeminiApiKey(context: Context): String =
        prefs(context).getString(KEY_GEMINI_API_KEY, "").orEmpty()

    fun setGeminiApiKey(context: Context, apiKey: String) {
        resetThreads(context)
        prefs(context).edit().putString(KEY_GEMINI_API_KEY, apiKey.trim()).apply()
    }
    /** Key 与模型一起保存；清空 Key 是有效的重置操作。 */
    fun setVertexConfig(context: Context, apiKey: String, model: String) {
        resetThreads(context)
        prefs(context).edit()
            .putString(KEY_VERTEX_API_KEY, apiKey.trim())
            .putString(KEY_VERTEX_MODEL, model.trim())
            .apply()
    }

    fun setOpenAiConfig(context: Context, apiKey: String, model: String) {
        if (com.blitz.downloader.data.VideoSettings.key(context) != apiKey.trim())
            com.blitz.downloader.data.VideoSettings.revoke(context)
        resetThreads(context)
        context.getSharedPreferences(OPENAI_PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_OPENAI_API_KEY, apiKey.trim())
            .putString(KEY_OPENAI_MODEL, model.trim())
            .apply()
        com.blitz.downloader.data.ThresholdVideoCleanup.refresh()
    }

    fun setAiPriority(context: Context, order: List<AiService>) {
        resetThreads(context)
        prefs(context).edit().putString(KEY_AI_PRIORITY, order.joinToString(",") { it.id }).apply()
    }

    /** 每个服务的模型与密钥从同一份快照读取。 */
    fun getAiConnections(context: Context): List<AiConnectionConfig> {
        val snapshot = prefs(context).all
        val openAi = context.getSharedPreferences(OPENAI_PREFS, Context.MODE_PRIVATE).all
        return AiService.priority(snapshot[KEY_AI_PRIORITY] as? String, snapshot[KEY_AI_SERVICE] as? String)
            .map { service ->
                when (service) {
                    AiService.GEMINI -> AiConnectionConfig(service, snapshot[KEY_GEMINI_API_KEY] as? String ?: "")
                    AiService.VERTEX_AI -> AiConnectionConfig(
                        service, snapshot[KEY_VERTEX_API_KEY] as? String ?: "",
                        snapshot[KEY_VERTEX_MODEL] as? String ?: AiConnectionConfig.DEFAULT_MODEL,
                    )
                    AiService.OPENAI -> AiConnectionConfig(
                        service, openAi[KEY_OPENAI_API_KEY] as? String ?: "",
                        openAi[KEY_OPENAI_MODEL] as? String ?: AiConnectionConfig.DEFAULT_OPENAI_MODEL,
                    )
                }
            }
    }
}
