package com.errorrepo.mangacloud

import android.app.Activity
import android.app.Application
import android.content.Context

/**
 * Gets the Android Application / current Activity WITHOUT compiling against CloudStream's app module
 * (this repo builds against the `library` artifact only, where `Plugin` and `CommonActivity` are not available).
 */
object HostApp {

    @Volatile
    private var cachedApp: Context? = null

    fun appContext(): Context? {
        cachedApp?.let { return it }
        val found = runCatching {
            val cls = Class.forName("android.app.ActivityThread")
            val app = cls.getMethod("currentApplication").invoke(null) as? Application
            app?.applicationContext
        }.getOrNull()
        if (found != null) cachedApp = found
        return found
    }

    /** Best effort: CloudStream's CommonActivity first, then the resumed Activity from ActivityThread. */
    fun currentActivity(): Activity? {
        fromCommonActivity()?.let { return it }
        return fromActivityThread()
    }

    private fun fromCommonActivity(): Activity? = runCatching {
        val cls = Class.forName("com.lagradost.cloudstream3.CommonActivity")
        // Kotlin `object CommonActivity { var activity }`  -> INSTANCE.getActivity()
        val instance = runCatching { cls.getField("INSTANCE").get(null) }.getOrNull()
        val getter = cls.methods.firstOrNull { it.name == "getActivity" && it.parameterTypes.isEmpty() }
        val value = getter?.invoke(instance)
        (value as? Activity)?.takeIf { !it.isFinishing }
    }.getOrNull()

    private fun fromActivityThread(): Activity? = runCatching {
        val threadCls = Class.forName("android.app.ActivityThread")
        val thread = threadCls.getMethod("currentActivityThread").invoke(null)
        val activitiesField = threadCls.getDeclaredField("mActivities").apply { isAccessible = true }
        val activities = activitiesField.get(thread) as? Map<*, *> ?: return@runCatching null
        var fallback: Activity? = null
        for (record in activities.values) {
            if (record == null) continue
            val recCls = record.javaClass
            val activity = recCls.getDeclaredField("activity").apply { isAccessible = true }
                .get(record) as? Activity ?: continue
            if (activity.isFinishing) continue
            val paused = recCls.getDeclaredField("paused").apply { isAccessible = true }
                .getBoolean(record)
            if (!paused) return@runCatching activity
            fallback = activity
        }
        fallback
    }.getOrNull()
}
