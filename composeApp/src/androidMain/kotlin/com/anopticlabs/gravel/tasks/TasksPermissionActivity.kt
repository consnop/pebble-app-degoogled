package com.anopticlabs.gravel.tasks

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import org.koin.android.ext.android.inject

/** Asks for access to the tasks in Tasks.org, then finishes. Behind a locked screen the dialog waits for the user. */
class TasksPermissionActivity : ComponentActivity() {
    private val remote: TasksRemote by inject()

    private val request = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        remote.permissionChanged()
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) request.launch(PERMISSIONS)
    }

    private companion object {
        val PERMISSIONS = arrayOf("org.tasks.permission.READ_TASKS", "org.tasks.permission.WRITE_TASKS")
    }
}
