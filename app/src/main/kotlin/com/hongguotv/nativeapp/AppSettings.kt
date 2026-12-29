// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.content.SharedPreferences
import com.hongguotv.core.DanmakuPrefs

/**
 * 用户设置的独立持久化副本：同步 commit，不随索引/收藏的延迟写队列丢失。
 * 覆盖安装、强杀进程或备份恢复后，都从这份设置回填到 library prefs，避免升级重置。
 */
internal object AppSettings {
    private const val FILE = "native-settings-v1"
    val SETTING_KEYS = setOf(
        "quality", "playbackSpeed", "autoNext", "autoNextSeason", "contentType", "frameMode", "rankBoard",
        "danmaku", "danmakuSize", "danmakuSpeed", "danmakuRows", "danmakuAlpha",
        "startTabLabel", "randomAutoplay", "recommendPortrait", "visualTheme", "dayTheme", "nightTheme", "decoderMode", "navPosition",
    )
    private lateinit var settings: SharedPreferences
    private lateinit var legacy: SharedPreferences

    fun init(context: Context) {
        val app = context.applicationContext
        settings = app.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        legacy = app.getSharedPreferences("native-library-v1", Context.MODE_PRIVATE)
        // 首次启用时把旧版本设置迁入独立文件。
        val edit = settings.edit()
        SETTING_KEYS.forEach { key ->
            if (!settings.contains(key)) legacy.all[key]?.let { value ->
                when (value) {
                    is String -> edit.putString(key, value)
                    is Int -> edit.putInt(key, value)
                    is Boolean -> edit.putBoolean(key, value)
                    is Float -> edit.putFloat(key, value)
                    is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
                }
            }
        }
        edit.commit()
        // 弹幕字号/速度从三档扩为连续范围：旧索引一次性映射到等价数值，避免升级后突变。
        if (!settings.contains("danmakuContinuous")) {
            val oldSize = settings.all["danmakuSize"] as? Int
            val oldSpeed = settings.all["danmakuSpeed"] as? Int
            if (oldSize != null && oldSize in 0..2) edit.putInt("danmakuSize", DanmakuPrefs.legacySizeIndex[oldSize])
            if (oldSpeed != null && oldSpeed in 0..2) edit.putInt("danmakuSpeed", DanmakuPrefs.legacySpeedIndex[oldSpeed])
            edit.putBoolean("danmakuContinuous", true)
            edit.commit()
        }
    }

    /** 启动时把设置副本回填主库，确保索引重建或升级后设置不回退默认值。 */
    fun restoreInto(target: SharedPreferences) {
        if (!::settings.isInitialized) return
        val edit = target.edit()
        settings.all.forEach { (key, value) ->
            if (key !in SETTING_KEYS || target.all[key] == value) return@forEach
            when (value) {
                is String -> edit.putString(key, value)
                is Int -> edit.putInt(key, value)
                is Boolean -> edit.putBoolean(key, value)
                is Float -> edit.putFloat(key, value)
                is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
            }
        }
        edit.commit()
    }

    /** 同步写两份：主库与独立设置副本。 */
    fun put(target: SharedPreferences, key: String, value: Any?) {
        val a = settings.edit().apply { write(this, key, value) }
        val b = target.edit().apply { write(this, key, value) }
        a.commit()
        b.commit()
    }

    fun getString(key: String, default: String): String =
        (settings.all[key] as? String) ?: (legacy.all[key] as? String) ?: default

    fun getBoolean(key: String, default: Boolean): Boolean =
        (settings.all[key] as? Boolean) ?: (legacy.all[key] as? Boolean) ?: default

    private fun write(edit: SharedPreferences.Editor, key: String, value: Any?) {
        when (value) {
            null -> edit.remove(key)
            is String -> edit.putString(key, value)
            is Int -> edit.putInt(key, value)
            is Float -> edit.putFloat(key, value)
            is Boolean -> edit.putBoolean(key, value)
            is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
            else -> error("Unsupported setting value")
        }
    }
}
