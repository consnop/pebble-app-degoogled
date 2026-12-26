package com.anopticlabs.gravel.camera

import android.content.Intent
import com.anopticlabs.gravel.watchapp.NativeWatchApp
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.bind
import org.koin.dsl.module

val cameraRemoteModule = module {
    single {
        val context = androidContext()
        // Started from the background: Android allows it because Gravel is the watch's associated companion app.
        CameraRemote(openCameraScreen = {
            context.startActivity(
                Intent(context, CameraRemoteActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        })
    } bind NativeWatchApp::class
}
