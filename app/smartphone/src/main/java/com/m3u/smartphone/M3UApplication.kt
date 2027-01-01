package com.m3u.smartphone

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Configuration
import androidx.work.WorkManager
import com.m3u.data.nativebridge.SmartIptvNative
import com.m3u.data.repository.parental.ParentalControl
import com.m3u.data.worker.ExtensionPluginBootstrapWorker
import com.m3u.data.worker.PersistedUriPermissionCleanupWorker
import com.m3u.data.worker.ProviderCredentialRecoveryWorker
import com.m3u.data.worker.ProviderSessionCleanupWorker
import com.m3u.data.worker.SeriesWorker
import com.m3u.data.worker.initializePersistedUriPermissionLeases
import com.m3u.smartphone.startup.ApplicationStartupTask
import dagger.hilt.android.HiltAndroidApp
import timber.log.Timber
import timber.log.Timber.DebugTree
import javax.inject.Inject

@HiltAndroidApp
class M3UApplication : Application(), Configuration.Provider {
    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var parentalControl: ParentalControl

    @Inject
    lateinit var startupTasks: Set<@JvmSuppressWildcards ApplicationStartupTask>

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            Timber.plant(DebugTree())
        }
        Thread {
            runCatching { SmartIptvNative.ensureServerStarted() }
        }.start()
        initializePersistedUriPermissionLeases(this)
        val workManager = WorkManager.getInstance(this)
        PersistedUriPermissionCleanupWorker.enqueueRecovery(
            workManager
        )
        ProviderCredentialRecoveryWorker.enqueue(workManager)
        ProviderSessionCleanupWorker.enqueue(
            workManager = workManager,
        )
        ExtensionPluginBootstrapWorker.enqueue(workManager)
        SeriesWorker.daily(workManager)
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) = parentalControl.onAppShown()
                override fun onStop(owner: LifecycleOwner) = parentalControl.onAppHidden()
            }
        )
        startupTasks.forEach { task -> task.enqueue(workManager) }
    }

    override val workManagerConfiguration: Configuration by lazy {
        Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()
    }
}
