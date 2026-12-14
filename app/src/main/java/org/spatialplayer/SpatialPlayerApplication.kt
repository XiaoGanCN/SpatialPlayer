package org.spatialplayer

import android.app.Activity
import android.app.Application
import android.os.Bundle
import org.spatialplayer.ui.HighRefreshRate
import org.spatialplayer.ui.LightSourceController

class SpatialPlayerApplication : Application(), Application.ActivityLifecycleCallbacks {
    private var startedActivities = 0

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(this)
        org.spatialplayer.media.FfmpegCodecs.warmUpAsync()
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) {
        HighRefreshRate.apply(activity.window)
    }

    override fun onActivityStarted(activity: Activity) {
        startedActivities++
        if (startedActivities == 1) {
            LightSourceController.setForeground(true)
        }
    }

    override fun onActivityResumed(activity: Activity) {
        HighRefreshRate.apply(activity.window)
    }

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivityStopped(activity: Activity) {
        startedActivities = (startedActivities - 1).coerceAtLeast(0)
        if (startedActivities == 0) {
            LightSourceController.setForeground(false)
        }
    }

    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
