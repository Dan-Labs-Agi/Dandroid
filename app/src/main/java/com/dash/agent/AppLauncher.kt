package com.dash.agent

import android.content.Context
import android.content.Intent

/** Opens an installed app by its name, instead of hunting for its icon in the launcher. */
internal object AppLauncher {
    data class App(val label: String, val pkg: String)

    /** Reading every app's label takes about a second, so sessions read them once up front. */
    @Volatile var known: List<App> = emptyList()
        private set

    fun load(context: Context): List<App> {
        val manager = context.packageManager
        val launchable = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return manager.queryIntentActivities(launchable, 0)
            .map { App(it.loadLabel(manager).toString(), it.activityInfo.packageName) }
            .filter { it.pkg != context.packageName }
            .also { known = it }
    }

    /** Returns why the app could not be opened, or null once Android accepted the launch. */
    fun open(context: Context, name: String): String? {
        val manager = context.packageManager
        // An app installed since the last read is missing from the list, so look again before giving up.
        val found = match(name, known).ifEmpty { match(name, load(context)) }
        val app = found.singleOrNull() ?: return if (found.isEmpty()) "No installed app has that name. Look for it on the screen."
            else "Several apps match: ${found.take(6).joinToString { it.label }}. Call again with the exact name."
        val launch = manager.getLaunchIntentForPackage(app.pkg) ?: return "That app can't be opened directly."
        return try {
            context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            null
        } catch (_: RuntimeException) { "Android refused to open that app." }
    }

    /** The best tier of matches: the same name, then a name starting with it, then one containing it. */
    fun match(name: String, apps: List<App>): List<App> {
        val wanted = key(name)
        if (wanted.isEmpty()) return emptyList()
        val unique = apps.distinctBy { it.pkg }
        return sequenceOf<(String) -> Boolean>({ it == wanted }, { it.startsWith(wanted) }, { it.contains(wanted) })
            .map { fits -> unique.filter { fits(key(it.label)) } }
            .firstOrNull { it.isNotEmpty() }.orEmpty()
    }

    /**
     * The one app whose whole name is [name], or null. Nothing is guessed from part of a name, and a package
     * with two names, such as Phone and Contacts, is left alone: only one of them opens by package.
     */
    fun exact(name: String, apps: List<App>): App? = key(name).let { wanted ->
        apps.distinct().singleOrNull { key(it.label) == wanted }
            ?.takeIf { app -> apps.all { it.pkg != app.pkg || it.label == app.label } }
    }

    private fun key(text: String) = text.lowercase().filter { it.isLetterOrDigit() }
}
