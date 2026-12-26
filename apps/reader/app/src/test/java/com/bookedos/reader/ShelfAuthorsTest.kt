// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader

import android.app.Application
import android.app.AlertDialog
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.bookedos.reader.data.AuthorOrder
import com.bookedos.reader.data.Db
import com.bookedos.reader.data.Prefs
import com.bookedos.reader.engine.TestDocs
import com.bookedos.reader.ui.BookShape
import com.bookedos.reader.ui.GroupedShelf
import com.bookedos.reader.ui.LibraryActivity
import com.bookedos.reader.ui.ShelfItem
import com.bookedos.reader.ui.ShelfList
import com.bookedos.reader.ui.SettingsActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShelfAuthorsTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val db get() = Db.of(app)
    private val prefs get() = Prefs(app)

    private fun add(title: String, author: String, sort: String = "", uri: String = "content://local/$title") =
        db.addBook(uri, "/p/a.epub", title, author, "epub", 1, sort)

    private fun views(v: View): Sequence<View> = sequence {
        yield(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(views(v.getChildAt(i)))
    }

    private fun shelfViews(shelf: LibraryActivity): Sequence<View> {
        val decor = shelf.window.decorView
        // RecyclerView binds rows in layout, after the click or search has changed the adapter.
        val width = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
        val height = View.MeasureSpec.makeMeasureSpec(1440, View.MeasureSpec.EXACTLY)
        decor.measure(width, height)
        decor.layout(0, 0, 1080, 1440)
        return views(decor)
    }

    private fun texts(shelf: LibraryActivity) =
        shelfViews(shelf).filterIsInstance<TextView>().map { it.text.toString() }.toList()

    private fun group(shelf: LibraryActivity, name: String, count: Int): View =
        shelfViews(shelf).first { it.contentDescription == "$name, $count book${if (count == 1) "" else "s"}" }

    @Test fun surnameOrderingUsesMetadataAndKeepsDisplayNames() {
        add("Z", "Ursula K. Le Guin", "Le Guin, Ursula K.")
        add("A", "Ursula K. Le Guin")
        add("Middle", "Graham Kay")
        add("Ends in a suffix", "Stephen King Jr.")
        add("Hyphenated", "Sam Lee-Jones")
        add("No author", "")
        add("Particle", "Ludwig van Beethoven")
        add("Standard comma", "Asimov, Isaac")
        add("One word", "Voltaire")
        add("Unicode", "Liu Cíxīn")
        val items = ShelfList.items(db.books(), emptyMap(), emptyList(), emptySet(), { 0L })
        val ordered = ShelfList.sorted(items, "author", AuthorOrder.SURNAME)
        assertEquals(listOf("Standard comma", "Unicode", "Middle", "Ends in a suffix", "A", "Z", "Hyphenated",
            "Particle", "One word", "No author"), ordered.map(ShelfItem::title))
        assertEquals("Ursula K. Le Guin", ordered.first { it.title == "A" }.author)
        assertEquals("No author", ShelfList.sorted(items, "author").first().title)
    }

    @Test fun choosingSurnameInSettingsStartsTheMetadataScan() {
        val path = TestDocs.file("alice.epub").absolutePath
        val id = db.addBook("content://local/alice", path, "Alice", "Lewis Carroll", "epub", 100)
        db.writableDatabase.execSQL("UPDATE books SET author_sort=NULL WHERE id=?", arrayOf(id))
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        settings.get().openSection("Shelf")
        var row: View = views(settings.get().window.decorView).filterIsInstance<TextView>().first { it.text == "Author order" }
        while (!row.hasOnClickListeners()) row = row.parent as View
        row.performClick()
        val options = (ShadowDialog.getLatestDialog() as AlertDialog).listView
        options.performItemClick(options.adapter.getView(1, null, options), 1, options.adapter.getItemId(1))
        assertEquals(AuthorOrder.SURNAME, prefs.authorOrder)
        val deadline = System.nanoTime() + 5_000_000_000L
        while (db.book(id)!!.authorSort == null && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals("Carroll, Lewis", db.book(id)!!.authorSort)
        shadowOf(Looper.getMainLooper()).idle()
        settings.pause().stop().destroy()
    }

    @Test fun turningOnSurnameLabelsStartsTheMetadataScanWithoutChangingOrder() {
        val path = TestDocs.file("alice.epub").absolutePath
        val id = db.addBook("content://local/alice", path, "Alice", "Lewis Carroll", "epub", 100)
        db.writableDatabase.execSQL("UPDATE books SET author_sort=NULL WHERE id=?", arrayOf(id))
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        settings.get().openSection("Shelf")
        assertFalse(prefs.showSurnameFirst)
        fun toggle() {
            var row: View = views(settings.get().window.decorView).filterIsInstance<TextView>()
                .first { it.text == "Show surname first" }
            while (!row.hasOnClickListeners()) row = row.parent as View
            row.performClick()
        }
        toggle()
        assertTrue(prefs.showSurnameFirst)
        assertEquals(AuthorOrder.DISPLAY_NAME, prefs.authorOrder)
        val deadline = System.nanoTime() + 5_000_000_000L
        while (db.book(id)!!.authorSort == null && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals("Carroll, Lewis", db.book(id)!!.authorSort)
        shadowOf(Looper.getMainLooper()).idle()
        toggle()
        assertFalse(prefs.showSurnameFirst)
        settings.pause().stop().destroy()
    }

    @Test fun flatAuthorListHasIndependentOrderAndDisplayPreferences() {
        val christie = add("A mystery", "Agatha Christie")
        add("A space opera", "Iain Banks")
        prefs.librarySort = "author"
        for (order in AuthorOrder.entries) {
            prefs.authorOrder = order
            for (surnameFirst in listOf(false, true)) {
                prefs.showSurnameFirst = surnameFirst
                val ctl = Robolectric.buildActivity(LibraryActivity::class.java).setup()
                val shelf = ctl.get()
                val titles = listOf("A mystery", "A space opera")
                val expectedOrder = if (order == AuthorOrder.SURNAME) titles.reversed() else titles
                val bookRows = views(shelf.window.decorView).mapNotNull { it.contentDescription?.toString()?.substringBefore(',') }
                assertEquals(expectedOrder, bookRows.filter { it in titles }.toList())
                val label = if (surnameFirst) "Christie, Agatha" else "Agatha Christie"
                assertTrue(label in texts(shelf))
                assertTrue(views(shelf.window.decorView).any { it.contentDescription?.startsWith("A mystery, $label, ") == true })
                ctl.pause().stop().destroy()
            }
        }
        assertEquals("Agatha Christie", db.book(christie)!!.author)
    }

    @Test fun surnameLabelsPreserveNamesAndUseMatchingMetadataAcrossEditions() {
        val expected = mapOf(
            "María José Carreño Quiñones" to "Carreño Quiñones, María José",
            "Ursula K. Le Guin" to "Le Guin, Ursula K.",
            "Stephen King, Jr." to "King, Stephen Jr.",
            "Sam Lee-Jones" to "Lee-Jones, Sam",
            "Liu Cíxīn" to "Cíxīn, Liu",
            "Voltaire" to "Voltaire",
            "Asimov, Isaac" to "Asimov, Isaac",
            "Jane Doe & John Smith" to "Jane Doe & John Smith",
            "" to "",
        )
        expected.keys.forEachIndexed { i, name -> add("Book $i", name) }
        add("With metadata", "María José Carreño Quiñones", "Carreño Quiñones, María José")
        add("With an unrelated sort name", "Ursula K. Le Guin", "Vallejo, Ursula")
        val items = ShelfList.items(db.books(), emptyMap(), emptyList(), emptySet(), { 0L })
        assertEquals(expected, ShelfList.surnameFirstLabels(ShelfList.authorNames(items)))
    }

    @Test fun groupedHeadingsAndBookLabelsUseTheFormatInEveryViewAndSearchBothNames() {
        add("A mystery", "Agatha Christie", "Christie, Agatha")
        add("Another case", "Agatha Christie")
        prefs.librarySort = "author_grouped"
        prefs.showSurnameFirst = true
        for (view in Prefs.VIEWS) {
            prefs.libraryView = view
            val ctl = Robolectric.buildActivity(LibraryActivity::class.java).setup()
            val shelf = ctl.get()
            group(shelf, "Christie, Agatha", 2).performClick()
            assertTrue(texts(shelf).any { it == "Christie, Agatha" || it.startsWith("Christie, Agatha  ·  ") })
            val search = views(shelf.window.decorView).filterIsInstance<EditText>().single()
            for (name in listOf("Agatha Christie", "Christie, Agatha")) {
                search.setText(name)
                assertTrue("Another case" in texts(shelf))
                assertEquals("Expanded", group(shelf, "Christie, Agatha", 2).stateDescription)
            }
            search.setText("")
            if (view == Prefs.VIEWS.last()) {
                ctl.pause()
                prefs.showSurnameFirst = false
                ctl.resume()
                assertEquals("Expanded", group(shelf, "Agatha Christie", 2).stateDescription)
                assertTrue("Another case" in texts(shelf))
            }
            ctl.pause().stop().destroy()
        }
    }

    @Test fun groupsOpenInPlaceSearchRevealsMatchesAndRecreationKeepsExpansion() {
        add("Zebra story", "Stephen King")
        add("Aardvark story", "stephen   king")
        add("Sand", "Frank Herbert")
        prefs.librarySort = "author_grouped"
        prefs.authorOrder = AuthorOrder.SURNAME
        prefs.libraryView = "compact"
        val ctl = Robolectric.buildActivity(LibraryActivity::class.java).setup()
        val shelf = ctl.get()
        assertFalse("titles start collapsed", "Aardvark story" in texts(shelf))
        group(shelf, "stephen king", 2).performClick()
        assertEquals("Expanded", group(shelf, "stephen king", 2).stateDescription)
        assertEquals(listOf("Aardvark story", "Zebra story"), texts(shelf).filter { it.endsWith(" story") })
        val search = views(shelf.window.decorView).filterIsInstance<EditText>().single()
        search.setText("Sand")
        assertTrue("a search reveals a book in a previously collapsed group", "Sand" in texts(shelf))
        assertEquals("Expanded", group(shelf, "Frank Herbert", 1).stateDescription)
        search.setText("")
        assertEquals("Collapsed", group(shelf, "Frank Herbert", 1).stateDescription)
        assertEquals("Expanded", group(shelf, "stephen king", 2).stateDescription)
        ctl.recreate()
        assertTrue("Zebra story" in texts(ctl.get()))
        ctl.pause().stop().destroy()
    }

    @Test fun groupsCountTheBooksInTheCurrentSourceAndCollectionInEveryView() {
        val one = add("Visible title", "Lewis Carroll")
        val other = add("Web title", "Lewis Carroll", uri = "https://example.test/a.epub")
        add("Other title", "Lewis Carroll")
        val collection = db.addCollection("Selected")
        db.setInCollection(collection, one, true)
        db.setInCollection(collection, other, true)
        prefs.librarySort = "author_grouped"
        prefs.shelfSource = "local"
        for (view in Prefs.VIEWS) {
            prefs.libraryView = view
            val ctl = Robolectric.buildActivity(LibraryActivity::class.java).setup()
            val shelf = ctl.get()
            shelfViews(shelf).filterIsInstance<TextView>().first { it.text == "Selected (2)" }.performClick()
            assertTrue(shelfViews(shelf).none { it is BookShape })
            group(shelf, "Lewis Carroll", 1).performClick()
            assertTrue("Visible title" in texts(shelf))
            assertFalse("Web title" in texts(shelf) || "Other title" in texts(shelf))
            assertEquals(if (view == "compact") 0 else 1, views(shelf.window.decorView).count { it is BookShape })
            ctl.pause().stop().destroy()
        }
    }

    @Test fun groupedAuthorsCombineNaturalAndInvertedNamesAndSearchBoth() {
        add("An earlier case", "Christie, Agatha")
        add("The next case", "Agatha Christie")
        prefs.librarySort = "author_grouped"
        prefs.showSurnameFirst = true
        prefs.libraryView = "compact"
        val ctl = Robolectric.buildActivity(LibraryActivity::class.java).setup()
        val shelf = ctl.get()
        assertEquals(1, texts(shelf).count { it == "Christie, Agatha (2)" })
        group(shelf, "Christie, Agatha", 2).performClick()
        val titles = listOf("An earlier case", "The next case")
        assertEquals(titles, texts(shelf).filter { it in titles })
        val search = shelfViews(shelf).filterIsInstance<EditText>().single()
        search.setText("Agatha Christie")
        assertEquals(titles, texts(shelf).filter { it in titles })
        ctl.pause().stop().destroy()
    }

    @Test fun collectionUsesAuthorMetadataFromEditionsOutsideTheCollection() {
        add("Main edition", "Gabriel García Márquez", "García Márquez, Gabriel")
        val copy = add("Second edition", "Gabriel García Márquez")
        val other = add("Another author", "Harper Lee")
        val collection = db.addCollection("Selected")
        db.setInCollection(collection, copy, true)
        db.setInCollection(collection, other, true)
        prefs.librarySort = "author_grouped"
        prefs.authorOrder = AuthorOrder.SURNAME
        prefs.showSurnameFirst = true
        prefs.libraryView = "compact"
        val ctl = Robolectric.buildActivity(LibraryActivity::class.java).setup()
        val shelf = ctl.get()
        group(shelf, "García Márquez, Gabriel", 2)
        db.writableDatabase.execSQL("""
            WITH RECURSIVE numbers(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM numbers WHERE n<2997)
            INSERT INTO books (uri, path, title, author, format, added)
            SELECT 'content://unrelated/' || n, '/books/' || n, 'Other book ' || n, 'Other author ' || n, 'epub', n
            FROM numbers
        """.trimIndent())
        shelfViews(shelf).filterIsInstance<TextView>().first { it.text == "Selected (2)" }.performClick()
        group(shelf, "García Márquez, Gabriel", 1).performClick()
        val titles = texts(shelf)
        assertTrue("Second edition" in titles)
        assertTrue(titles.indexOf("García Márquez, Gabriel (1)") in 0 until titles.indexOf("Lee, Harper (1)"))
        assertTrue(titles.any { it.startsWith("García Márquez, Gabriel  ·  ") })
        assertFalse("Main edition" in titles)
        ctl.pause().stop().destroy()
    }

    @Test fun broadGroupedSearchBindsOnlyTheVisibleGridRows() {
        db.writableDatabase.beginTransaction()
        try {
            for (i in 1000 until 4000) add("A book $i", "Author $i")
            db.writableDatabase.setTransactionSuccessful()
        } finally {
            db.writableDatabase.endTransaction()
        }
        prefs.librarySort = "author_grouped"
        prefs.libraryView = "grid"
        val ctl = Robolectric.buildActivity(LibraryActivity::class.java).setup()
        val shelf = ctl.get()
        val grid = shelfViews(shelf).filterIsInstance<GroupedShelf>().single()
        assertTrue(shelfViews(shelf).none { it is BookShape })
        shelfViews(shelf).filterIsInstance<EditText>().single().setText("A book")
        val visibleCovers = shelfViews(shelf).count { it is BookShape }
        assertTrue("Expected only a few covers, found $visibleCovers", visibleCovers in 1..20)
        assertTrue("A book 1000" in texts(shelf))
        assertFalse("A book 3999" in texts(shelf))
        grid.scrollToPosition(grid.adapter!!.itemCount - 2)
        assertTrue("A book 3999" in texts(shelf))
        assertTrue(shelfViews(shelf).count { it is BookShape } in 1..20)
        ctl.pause().stop().destroy()
    }
}
