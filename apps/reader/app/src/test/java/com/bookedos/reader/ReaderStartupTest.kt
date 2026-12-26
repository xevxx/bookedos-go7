// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader

import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.bookedos.reader.data.Db
import com.bookedos.reader.data.Prefs
import com.bookedos.reader.ui.LibraryActivity
import com.bookedos.reader.ui.ReaderActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReaderStartupTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val prefs get() = Prefs(app)
    private val db get() = Db.of(app)

    @After fun resetReader() = Reading.reset()

    private fun launcherIntent() =
        Intent(Intent.ACTION_MAIN).setClass(app, LibraryActivity::class.java).addCategory(Intent.CATEGORY_LAUNCHER)

    private fun book(path: String = File.createTempFile("resume", ".pdf", app.cacheDir).absolutePath): Long =
        db.addBook("file://$path", path, "Last book", "", "pdf", 1).also { prefs.lastBook = it }

    @Test fun startupOpensAtTheSavedPageAndLeavesTheLibraryUnderneath() {
        val id = book()
        val engine = FakeBook(isReflowable = false)
        ReaderActivity.openBook = { _, _ -> engine }
        ReaderActivity.panelFor = { PanelRecorder() }
        db.book(id)!!.apply { page = 4; pageCount = 10; token = 4 }.let(db::saveProgress)
        prefs.openLastBookOnStartup = true

        val shelf = Robolectric.buildActivity(LibraryActivity::class.java, launcherIntent()).setup()
        val launched = shadowOf(shelf.get()).nextStartedActivity
        assertEquals(id, launched.getLongExtra(ReaderActivity.EXTRA_BOOK, -1))
        assertFalse(shelf.get().isFinishing)
        assertEquals(-1L, prefs.lastBook)
        shelf.pause().stop()
        val reader = Robolectric.buildActivity(ReaderActivity::class.java, launched).setup()
        Reading.settle(reader.get())
        assertTrue(engine.rendered(4) > 0)
        assertEquals(id, prefs.lastBook)
        @Suppress("DEPRECATION")
        reader.get().onBackPressed()
        assertTrue(reader.get().isFinishing)
        reader.pause().stop().destroy()
        shelf.restart().resume()
        assertNull(shadowOf(shelf.get()).nextStartedActivity)
        shelf.pause().stop().destroy()
    }

    @Test fun startupIgnoresOtherIntentsAndRecreation() {
        val id = book()
        fun assertStaysOnShelf(intent: Intent, state: Bundle? = null) {
            val shelf = Robolectric.buildActivity(LibraryActivity::class.java, intent)
            if (state == null) shelf.setup() else shelf.setup(state)
            assertNull(shadowOf(shelf.get()).nextStartedActivity)
            assertEquals(id, prefs.lastBook)
            shelf.pause().stop().destroy()
        }
        assertFalse(prefs.openLastBookOnStartup)
        assertStaysOnShelf(launcherIntent())
        prefs.openLastBookOnStartup = true
        assertStaysOnShelf(Intent(Intent.ACTION_VIEW).setClass(app, LibraryActivity::class.java))
        assertStaysOnShelf(launcherIntent(), Bundle())
    }

    @Test fun anAlreadyRenderedBookBecomesTheStartupBookWhenResumed() {
        val first = book()
        val second = book()
        prefs.lastBook = -1
        ReaderActivity.openBook = { _, _ -> FakeBook(isReflowable = false) }
        ReaderActivity.panelFor = { PanelRecorder() }
        fun open(id: Long) = Robolectric.buildActivity(
            ReaderActivity::class.java,
            Intent(app, ReaderActivity::class.java).putExtra(ReaderActivity.EXTRA_BOOK, id)
        ).setup().also { Reading.settle(it.get()) }

        val a = open(first)
        assertEquals(first, prefs.lastBook)
        a.pause().stop()
        val b = open(second)
        assertEquals(second, prefs.lastBook)
        b.pause().stop()
        a.restart().resume()
        assertEquals(first, prefs.lastBook)
        a.pause().stop().destroy()
        b.destroy()
    }

    @Test fun startupStaysOnTheLibraryForMissingDeletedAndExpiredBooks() {
        val missing = book(File(app.cacheDir, "missing.pdf").path)
        val deleted = book().also(db::deleteBook)
        val expired = book().also { db.setPluginBook(it, "libby", "card/title", 1L) }
        prefs.openLastBookOnStartup = true
        for (id in listOf(missing, deleted, expired)) {
            prefs.lastBook = id
            val shelf = Robolectric.buildActivity(LibraryActivity::class.java, launcherIntent()).setup()
            assertNull(shadowOf(shelf.get()).nextStartedActivity)
            assertEquals(-1L, prefs.lastBook)
            shelf.pause().stop().destroy()
        }
    }

    @Test fun failedStartupOpenDoesNotGetRetried() {
        book()
        prefs.openLastBookOnStartup = true
        ReaderActivity.openBook = { _, _ -> error("Damaged file") }
        val shelf = Robolectric.buildActivity(LibraryActivity::class.java, launcherIntent()).setup()
        val launched = shadowOf(shelf.get()).nextStartedActivity
        val reader = Robolectric.buildActivity(ReaderActivity::class.java, launched).setup()
        Reading.settle(reader.get())
        assertTrue(reader.get().isFinishing)
        assertEquals(-1L, prefs.lastBook)
        reader.pause().stop().destroy()
        shelf.pause().stop().destroy()
        val next = Robolectric.buildActivity(LibraryActivity::class.java, launcherIntent()).setup()
        assertNull(shadowOf(next.get()).nextStartedActivity)
        next.pause().stop().destroy()
    }
}
