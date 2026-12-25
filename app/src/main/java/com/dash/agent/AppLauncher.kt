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
        val found = match(name, known).ifEmpty { match(name, load(context)) }.ifEmpty { listOfNotNull(soundsLike(name, known)) }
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
        // "Phone" is the dialer. It is also how "PhonePe" is misheard, and a payment app is never a guess.
        if (wanted == "phone") return unique.filter { key(it.label) == wanted }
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

    /**
     * The one app whose name sounds like [name], or null when none or several do: "payte aim" is Paytm. Only for a
     * name [match] does not know. Words both names share prove nothing, so "Google Play" is not Google Pay.
     */
    fun soundsLike(name: String, apps: List<App>): App? {
        val said = words(name)
        return apps.distinctBy { it.pkg }.filter { app ->
            val label = words(app.label)
            if (consonants(sound(label)) < 2) return@filter false
            val rest = label - said.toSet()
            // The longest word sets the limit, so a wrong word can't hide behind the right ones.
            val size = rest.maxOfOrNull { consonants(sound(listOf(it))) } ?: 0
            val limit = when {
                size < 3 -> 0
                // A recogniser breaks a name it doesn't know into several words. One word is mostly just that word.
                size == 3 || said.size == 1 -> 1
                else -> 2 * (size - 3)
            }
            distance(sound(said - label.toSet()), sound(rest)) <= limit
        }.singleOrNull()
    }

    private val SPELLINGS = listOf("ph" to "f", "chr" to "kr", "[sc]h" to "S", "qu" to "kv", "ck|q" to "k", "c(?=[eiy])" to "s",
        "c" to "k", "x" to "ks", "g(?=eo)" to "j", "[ae][iy]" to "e", "ee|ea|y" to "i", "ow" to "o", "w" to "v",
        "(?<=[bdgjkt])h" to "", "([aeiou])[aeiou]+" to "$1", "(.)\\1+" to "$1").map { (from, to) -> Regex(from) to to }
    /** Sounds that are easily taken for each other. */
    private val ALIKE = setOf("ie", "ou", "pb", "td", "kg", "fv", "sz", "sS", "jS", "jz")

    private fun words(text: String) = text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
    private fun sound(words: List<String>) = SPELLINGS.fold(words.joinToString("")) { text, (from, to) -> text.replace(from, to) }
    private fun vowel(sound: Char) = sound in "aeiou"
    private fun consonants(sounds: String) = sounds.count { !vowel(it) }

    /** Edit distance between two [sound]s: 4 for a consonant, 2 for a vowel, 1 for a lost vowel or an [ALIKE] sound. */
    private fun distance(a: String, b: String): Int {
        fun lost(sound: Char) = if (vowel(sound)) 1 else 4
        fun swapped(x: Char, y: Char) = when {
            x == y -> 0
            "$x$y" in ALIKE || "$y$x" in ALIKE -> 1
            vowel(x) && vowel(y) -> 2
            else -> 4
        }
        var row = b.runningFold(0) { sum, y -> sum + lost(y) }
        for (x in a) {
            val next = mutableListOf(row[0] + lost(x))
            b.forEachIndexed { j, y -> next += minOf(row[j + 1] + lost(x), next[j] + lost(y), row[j] + swapped(x, y)) }
            row = next
        }
        return row.last()
    }

    private fun key(text: String) = text.lowercase().filter { it.isLetterOrDigit() }
}
