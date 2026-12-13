package com.github.kr328.clash.util

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import java.io.File
import java.util.zip.ZipFile

object ApplicationObserver {
    private val lock = Any()
    private val _createdActivities: MutableSet<Activity> = mutableSetOf()
    private val _visibleActivities: MutableSet<Activity> = mutableSetOf()

    @Volatile
    private var visibleChanged: (Boolean) -> Unit = {}

    private var appVisible = false

    val createdActivities: Set<Activity>
        get() = synchronized(lock) { _createdActivities.toSet() }

    private fun updateVisibility(mutate: () -> Unit) {
        var changedTo: Boolean? = null
        synchronized(lock) {
            mutate()
            val next = _visibleActivities.isNotEmpty()
            if (appVisible != next) {
                appVisible = next
                changedTo = next
            }
        }
        changedTo?.let { visibleChanged(it) }
    }

    private val activityObserver = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            synchronized(lock) {
                _createdActivities.add(activity)
            }
        }

        override fun onActivityDestroyed(activity: Activity) {
            updateVisibility {
                _createdActivities.remove(activity)
                _visibleActivities.remove(activity)
            }
        }

        override fun onActivityStarted(activity: Activity) {
            updateVisibility {
                _visibleActivities.add(activity)
            }
        }

        override fun onActivityStopped(activity: Activity) {
            updateVisibility {
                _visibleActivities.remove(activity)
            }
        }

        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    }

    fun onVisibleChanged(visibleChanged: (Boolean) -> Unit) {
        this.visibleChanged = visibleChanged
    }

    fun attach(application: Application) {
        application.registerActivityLifecycleCallbacks(activityObserver)
    }
}

fun Context.verifyApk(): Boolean {
    return try {
        val info = applicationInfo
        val sources = (listOfNotNull(info.sourceDir) + info.splitSourceDirs.orEmpty()).distinct()
        if (sources.isEmpty()) return false

        val regexNativeLibrary = Regex("lib/(\\S+)/libclash.so")
        val availableAbi = Build.SUPPORTED_ABIS.toSet()
        val apkAbi = sources
            .asSequence()
            .filter { File(it).exists() }
            .flatMap { path ->
                ZipFile(path).use { zf ->
                    zf.entries().asSequence()
                        .mapNotNull { regexNativeLibrary.matchEntire(it.name) }
                        .mapNotNull { it.groups[1]?.value }
                        .toList()
                        .asSequence()
                }
            }
            .toSet()

        availableAbi.intersect(apkAbi).isNotEmpty()
    } catch (e: Exception) {
        false
    }
}