package com.bililitetv.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object TimeFormat {

    private val mdFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("M月d日", Locale.CHINA)
    }

    private val ymdFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
    }

    fun relativeTime(ctimeSec: Long): String {
        if (ctimeSec <= 0L) return ""
        val diffSec = (System.currentTimeMillis() / 1000L) - ctimeSec
        return when {
            diffSec < 60L -> "刚刚"
            diffSec < 3600L -> "${diffSec / 60L}分钟前"
            diffSec < 86_400L -> "${diffSec / 3600L}小时前"
            diffSec < 172_800L -> "昨天"
            diffSec < 25_920_000L -> mdFormat.get()?.format(Date(ctimeSec * 1000L)).orEmpty()
            else -> ymdFormat.get()?.format(Date(ctimeSec * 1000L)).orEmpty()
        }
    }
}
