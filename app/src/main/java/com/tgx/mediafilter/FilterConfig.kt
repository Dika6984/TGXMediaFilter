package com.tgx.mediafilter

import android.content.Context
import de.robv.android.xposed.XposedBridge

enum class MediaType(val key: String, val label: String) {
    ALL("all", "全部媒体"),
    PHOTO_ONLY("photo", "仅图片"),
    VIDEO_ONLY("video", "仅视频");

    companion object {
        fun fromKey(key: String?): MediaType {
            return entries.firstOrNull { it.key == key } ?: ALL
        }
    }
}

data class FilterState(
    val mediaType: MediaType = MediaType.ALL,
    val minVideoDurationSec: Int = 0
) {
    fun isActive(isDedicatedVideoTab: Boolean): Boolean {
        return if (isDedicatedVideoTab) {
            minVideoDurationSec > 0
        } else {
            mediaType != MediaType.ALL || minVideoDurationSec > 0
        }
    }

    fun needsClientDurationFilter(isDedicatedVideoTab: Boolean): Boolean {
        val effectiveType = if (isDedicatedVideoTab) MediaType.VIDEO_ONLY else mediaType
        return minVideoDurationSec > 0 && effectiveType != MediaType.PHOTO_ONLY
    }

    fun effectiveMediaType(isDedicatedVideoTab: Boolean): MediaType {
        return if (isDedicatedVideoTab) MediaType.VIDEO_ONLY else mediaType
    }

    fun formatBadge(isDedicatedVideoTab: Boolean): String {
        val effectiveType = effectiveMediaType(isDedicatedVideoTab)
        if (!isActive(isDedicatedVideoTab)) {
            return "筛选"
        }
        val durText = if (minVideoDurationSec > 0) "≥${formatDurationShort(minVideoDurationSec)}" else ""
        return when (effectiveType) {
            MediaType.PHOTO_ONLY -> "仅图片"
            MediaType.VIDEO_ONLY -> if (durText.isNotEmpty()) "视频$durText" else "仅视频"
            MediaType.ALL -> if (durText.isNotEmpty()) "图+视频$durText" else "筛选"
        }
    }
}

fun formatDurationShort(seconds: Int): String {
    if (seconds <= 0) return "不限"
    val hours = seconds / 3600
    val mins = (seconds % 3600) / 60
    val secs = seconds % 60
    val sb = StringBuilder()
    if (hours > 0) sb.append(hours).append("时")
    if (mins > 0) sb.append(mins).append("分")
    if (secs > 0 || sb.isEmpty()) sb.append(secs).append("秒")
    return sb.toString()
}

object FilterPrefs {
    private const val PREFS_NAME = "tgx_media_filter_prefs"
    private const val KEY_REMEMBER = "remember_default"
    private const val KEY_MEDIA_TYPE = "default_media_type"
    private const val KEY_MIN_DURATION = "default_min_duration_sec"

    fun isRememberEnabled(context: Context): Boolean {
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return sp.getBoolean(KEY_REMEMBER, false)
    }

    fun setRememberEnabled(context: Context, enabled: Boolean) {
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = sp.edit().putBoolean(KEY_REMEMBER, enabled)
        if (!enabled) {
            editor.remove(KEY_MEDIA_TYPE).remove(KEY_MIN_DURATION)
        }
        val ok = editor.commit()
        XposedBridge.log("${TdApiCompat.TAG} FilterPrefs setRemember=$enabled ok=$ok")
    }

    fun loadInitialFilter(context: Context, isDedicatedVideoTab: Boolean): FilterState {
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val remember = sp.getBoolean(KEY_REMEMBER, false)
        if (!remember) {
            return FilterState(
                mediaType = if (isDedicatedVideoTab) MediaType.VIDEO_ONLY else MediaType.ALL,
                minVideoDurationSec = 0
            )
        }
        val type = if (isDedicatedVideoTab) {
            MediaType.VIDEO_ONLY
        } else {
            MediaType.fromKey(sp.getString(KEY_MEDIA_TYPE, MediaType.ALL.key))
        }
        val minDur = sp.getInt(KEY_MIN_DURATION, 0).coerceAtLeast(0)
        val loaded = FilterState(type, minDur)
        XposedBridge.log("${TdApiCompat.TAG} FilterPrefs loadInitial dedVideo=$isDedicatedVideoTab -> $loaded")
        return loaded
    }

    fun saveDefaultFilter(context: Context, state: FilterState, isDedicatedVideoTab: Boolean) {
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = sp.edit().putInt(KEY_MIN_DURATION, state.minVideoDurationSec.coerceAtLeast(0))
        if (!isDedicatedVideoTab) {
            editor.putString(KEY_MEDIA_TYPE, state.mediaType.key)
        }
        val ok = editor.commit()
        XposedBridge.log("${TdApiCompat.TAG} FilterPrefs saveDefault dedVideo=$isDedicatedVideoTab state=$state ok=$ok")
    }
}
