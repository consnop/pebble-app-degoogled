package com.anopticlabs.gravel.tasks

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Whether tasks belong in the timeline, as the watch app said last. Off until it has said anything. */
class TimelineSetting(context: Context) {
    private val preferences = context.getSharedPreferences("watch_tasks", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(preferences.getBoolean(KEY, false))
    val wanted: StateFlow<Boolean> = state.asStateFlow()

    fun set(on: Boolean) {
        if (on == state.value) return
        state.value = on
        preferences.edit().putBoolean(KEY, on).apply()
    }

    private companion object {
        const val KEY = "timeline"
    }
}
