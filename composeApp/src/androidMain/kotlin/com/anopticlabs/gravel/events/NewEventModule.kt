package com.anopticlabs.gravel.events

import com.anopticlabs.gravel.watchapp.NativeWatchApp
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.bind
import org.koin.dsl.module

val newEventModule = module {
    single { NewEventRemote(PhoneCalendarStore(androidContext().contentResolver)) } bind NativeWatchApp::class
}
