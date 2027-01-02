package com.anopticlabs.gravel.tasks

import android.content.Intent
import com.anopticlabs.gravel.watchapp.NativeWatchApp
import io.rebble.libpebblecommon.connection.LibPebble
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.bind
import org.koin.dsl.module

val tasksRemoteModule = module {
    single<TaskStore> { TasksOrgStore(androidContext().contentResolver) }
    single { TimelineSetting(androidContext()) }
    single {
        val context = androidContext()
        // Started from the background, like the camera remote's screen: Gravel is the watch's associated companion app.
        TasksRemote(
            store = get(),
            askForPermission = {
                context.startActivity(
                    Intent(context, TasksPermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            },
            timelineWanted = get<TimelineSetting>()::set,
        )
    } bind NativeWatchApp::class
    single { TasksTimeline(get(), get<LibPebble>(), get<TimelineSetting>().wanted) }
}
