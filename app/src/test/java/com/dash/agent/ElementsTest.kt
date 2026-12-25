package com.dash.agent

import org.junit.Assert.*
import org.junit.Test

class ElementsTest {
    private val card = Element("Anna Rao Our new office is open", 0, 200, 1000, 600)
    private val like = Element("Like", 0, 560, 250, 600)
    private val otherLike = Element("Like", 0, 900, 250, 940)
    private val post = Element("Post", 850, 40, 980, 80)
    private val start = Element("Start a post", 100, 100, 900, 140)
    private val screen = listOf(card, like, otherLike, post, start)

    @Test fun theNameBeatsTheGuessedPoint() {
        assertEquals(post, Elements.find(screen, "post", 300, 500))
        assertEquals("The nearest of two", otherLike, Elements.find(screen, "Like", 200, 850))
    }

    @Test fun partOfANameOnlyCountsNearby() {
        assertEquals(start, Elements.find(screen, "Start a", 400, 130))
        assertNull(Elements.find(screen, "office", 900, 950))
        assertNull(Elements.find(screen, "Search", 500, 500))
        assertNull(Elements.find(screen, "", 500, 500))
        assertNull(Elements.find(screen, "★", 500, 500))
    }

    @Test fun aGuessedNameFindsTheLikelyButton() {
        val tab = Element("Search, Tab 2 of 4", 250, 900, 500, 1000)
        val songs = Element("Search songs", 0, 100, 1000, 150)
        assertEquals(listOf(tab), Elements.likely(listOf(tab, songs), "Search", loose = true))
        assertEquals(emptyList<Element>(), Elements.likely(listOf(songs), "Search", loose = false))
        assertEquals(listOf(songs), Elements.likely(listOf(songs, post), "Search", loose = true))
    }

    @Test fun anAppIsFoundByNameOnlyWhenItIsClear() {
        val apps = listOf("YouTube" to "yt", "YouTube Music" to "ytm", "Google Maps" to "maps", "Spotify: Music" to "sp")
        assertEquals("yt", Elements.app(apps, "youtube"))
        assertEquals("yt", Elements.app(apps, "YouTube app"))
        assertEquals("maps", Elements.app(apps, "Maps"))
        assertEquals("sp", Elements.app(apps, "Spotify"))
        assertNull(Elements.app(apps, "Music"))
        assertNull(Elements.app(apps, "Zomato"))
        assertNull(Elements.app(apps, ""))
    }

    @Test fun tapsAvoidButtonsInsideTheTarget() {
        assertEquals(post.x to post.y, Elements.aim(screen, post, 0, 0))
        val middle = Element("Follow", 400, 350, 600, 450)
        val (x, y) = Elements.aim(screen + middle, card, 500, 400)
        assertTrue(card.contains(x, y))
        assertFalse(middle.contains(x, y))
    }

    @Test fun theListReadsFromTopToBottom() {
        val list = Elements.describe(listOf(like, post, Element("Dark\nmode", 0, 0, 100, 20, on = true)))
        assertEquals(listOf("\"Dark mode\", on at 50,10", "\"Post\" at 915,60", "\"Like\" at 125,580"), list)
        assertEquals(40, Elements.describe(List(90) { Element("Item $it", 0, it, 10, it + 2) }).size)
    }

    @Test fun aCopiedLineFromTheListStillMatches() {
        val dark = Element("Dark mode", 0, 0, 100, 20, on = false)
        for (copy in listOf("Dark mode (off)", "\"Dark mode\"", "\"Dark mode\", off", "\"Dark mode\", off at 50,10", " dark mode "))
            assertEquals(copy, dark, Elements.find(listOf(dark, post), copy, 900, 900))
        val real = Element("Alarm (on)", 0, 0, 100, 20)
        assertEquals(real, Elements.find(listOf(real), "Alarm (on)", 40, 20))
    }

    @Test fun aShortenedNameFromTheListStillMatches() {
        val long = Element("A very long title that goes on well past what the list can show in one line", 0, 0, 1000, 50)
        val listed = Elements.describe(listOf(long)).single().substringAfter('"').substringBefore('"')
        assertEquals(long, Elements.find(listOf(long), listed, 900, 900))
        assertTrue(Elements.named(listOf(long), listed))
    }
}
