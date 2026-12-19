package com.dandroid.agent

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.media.AudioManager
import com.dandroid.agent.CommandRouter.Command
import com.dandroid.skydive.SkydiveWindows

/** plan2 P2: runs a [CommandRouter] match directly. No screen capture, no model. */
internal object SystemCommands {
    /** Returns false when the command could not run (e.g. the accessibility service is off). */
    fun run(context: Context, ax: SkydiveWindows?, command: Command): Boolean {
        fun global(action: Int) = ax?.performGlobalAction(action) == true
        return when (command) {
            Command.LOCK -> global(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
            Command.HOME -> global(AccessibilityService.GLOBAL_ACTION_HOME)
            Command.BACK -> global(AccessibilityService.GLOBAL_ACTION_BACK)
            Command.RECENTS -> global(AccessibilityService.GLOBAL_ACTION_RECENTS)
            Command.NOTIFICATIONS -> global(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
            Command.QUICK_SETTINGS -> global(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
            Command.VOLUME_UP, Command.VOLUME_DOWN -> {
                val direction = if (command == Command.VOLUME_UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                context.getSystemService(AudioManager::class.java)!!
                    .adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
                true
            }
        }
    }
}
