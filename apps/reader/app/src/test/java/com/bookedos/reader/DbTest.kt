// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader

import androidx.test.core.app.ApplicationProvider
import com.bookedos.reader.data.Db
import com.bookedos.reader.data.Importer
import com.bookedos.reader.engine.TestDocs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The library store: what goes in comes back, and deleting a book takes its notes with it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DbTest {

    private fun db() = Db(ApplicationProvider.getApplicationContext()).also { it.writableDatabase.execSQL("DELETE FROM books"); it.writableDatabase.execSQL("DELETE FROM highlights"); it.writableDatabase.execSQL("DELETE FROM bookmarks"); it.writableDatabase.execSQL("DELETE FROM collections"); it.writableDatabase.execSQL("DELETE FROM collection_books") }

    @Test fun `a book round-trips with its progress`() {
        val d = db()
        val id = d.addBook("content://x/1", "/p/1.epub", "Alice", "Carroll", "epub", 100)
        assertTrue(id > 0)
        val b = d.book(id)!!
        assertEquals("Alice", b.title); assertEquals(0, b.page)
        b.page = 12; b.pageCount = 200; b.token = 12345L; b.progress = 0.06f; b.opened = 5
        d.saveProgress(b)
        val again = d.book(id)!!
        assertEquals(12, again.page); assertEquals(12345L, again.token); assertEquals(0.06f, again.progress, 0.001f)
    }

    @Test fun `the same uri is not added twice`() {
        val d = db()
        val a = d.addBook("content://x/2", "/p/2.pdf", "A", "", "pdf", 1)
        val b = d.addBook("content://x/2", "/p/2b.pdf", "A again", "", "pdf", 1)
        assertTrue(a > 0); assertEquals(-1L, b)
        assertEquals(a, d.bookByUri("content://x/2")!!.id)
    }

    @Test fun `v6 upgrade fills epub sort metadata without changing reading data`() {
        val ctx = ApplicationProvider.getApplicationContext<android.app.Application>()
        val old = db()
        val path = TestDocs.file("alice.epub").absolutePath
        val id = old.addBook("content://x/alice", path, "Alice", "Lewis Carroll", "epub", 100)
        val edited = old.addBook("content://x/edited", path, "Edited Alice", "An Edited Name", "epub", 100)
        val missing = old.addBook("content://x/missing", "/missing.epub", "Missing", "A Name", "epub", 1)
        val collection = old.addCollection("Fiction")
        old.setInCollection(collection, id, true)
        old.addBookmark(id, 3, 20, "A bookmark")
        old.addHighlight(id, 3, 20, "text", "[[1,2,3,4]]", "A note")
        old.book(id)!!.apply { page = 3; pageCount = 8; token = 20; old.saveProgress(this) }
        old.writableDatabase.execSQL("ALTER TABLE books DROP COLUMN author_sort")
        old.writableDatabase.execSQL("DROP INDEX books_format_size")
        old.writableDatabase.execSQL("DROP INDEX books_tree_document")
        old.writableDatabase.version = 6
        old.close()

        Db(ctx).use { upgraded ->
            assertEquals(9, upgraded.readableDatabase.version)
            assertNull(upgraded.book(id)!!.authorSort)
            assertTrue(Importer(ctx, upgraded).fillExistingAuthorSorts())
            assertEquals("Carroll, Lewis", upgraded.book(id)!!.authorSort)
            assertEquals("", upgraded.book(edited)!!.authorSort)
            assertEquals("An Edited Name", upgraded.book(edited)!!.author)
            assertEquals("", upgraded.book(missing)!!.authorSort)
            assertTrue(upgraded.epubsWithoutAuthorSort().isEmpty())
            assertEquals(3, upgraded.booksIn(collection).single().page)
            assertEquals(20L, upgraded.book(id)!!.token)
            assertEquals("A bookmark", upgraded.bookmarks(id).single().label)
            assertEquals("A note", upgraded.highlights(id).single().note)
        }
    }

    @Test fun `v7 upgrade indexes existing tree documents and preserves author sort metadata`() {
        val ctx = ApplicationProvider.getApplicationContext<android.app.Application>()
        val old = db()
        val encodedDocument = "root%2FAlice.epub"
        val id = old.addBook("content://x/tree/root/document/$encodedDocument", "/p/alice.epub", "Alice", "Lewis Carroll", "epub", 100, "Carroll, Lewis")
        old.writableDatabase.execSQL("DROP INDEX books_format_size")
        old.writableDatabase.execSQL("DROP INDEX books_tree_document")
        old.writableDatabase.version = 7
        old.close()

        Db(ctx).use { upgraded ->
            assertEquals(9, upgraded.readableDatabase.version)
            assertEquals(id, upgraded.bookIdByTreeDocument("x", encodedDocument))
            assertNull(upgraded.bookIdByTreeDocument("other", encodedDocument))
            assertEquals("Carroll, Lewis", upgraded.book(id)!!.authorSort)
        }
    }

    @Test fun `v8 import-only upgrade adds author sort and keeps the indexed books`() {
        val ctx = ApplicationProvider.getApplicationContext<android.app.Application>()
        val old = db()
        val doc = "root%2FAlice.epub"
        val id = old.addBook("content://x/tree/root/document/$doc", "/p/alice.epub", "Alice", "Lewis Carroll", "epub", 100)
        old.writableDatabase.execSQL("ALTER TABLE books DROP COLUMN author_sort")
        old.writableDatabase.version = 8
        old.close()

        Db(ctx).use { upgraded ->
            assertEquals(9, upgraded.readableDatabase.version)
            assertEquals(id, upgraded.bookIdByTreeDocument("x", doc))
            assertNull(upgraded.book(id)!!.authorSort)
        }
    }

    @Test fun `title edits keep author sort metadata and author edits replace it with a fallback`() {
        val d = db()
        val id = d.addBook("content://x/alice", "/p/1.epub", "Alice", "Lewis Carroll", "epub", 100, "Carroll, Lewis")
        d.rename(id, "Wonderland", "Lewis Carroll")
        assertEquals("Carroll, Lewis", d.book(id)!!.authorSort)
        d.writableDatabase.execSQL("UPDATE books SET author_sort=NULL WHERE id=?", arrayOf(id))
        val pending = d.book(id)!!
        d.rename(id, "Wonderland", "Lewis Carroll Jr.")
        assertTrue(!d.fillAuthorSort(pending, "Carroll, Lewis"))
        assertEquals("", d.book(id)!!.authorSort)
    }

    @Test fun `deleting a book removes its bookmarks, highlights and collection membership`() {
        val d = db()
        val id = d.addBook("content://x/3", "/p/3.epub", "B", "", "epub", 1)
        d.addBookmark(id, 3, -1, "p3"); d.addHighlight(id, 3, -1, "text", "[[1,2,3,4]]", "note")
        val c = d.addCollection("Fiction"); d.setInCollection(c, id, true)
        assertEquals(1, d.bookmarks(id).size); assertEquals(1, d.highlights(id).size); assertEquals(1, d.booksIn(c).size)
        d.deleteBook(id)
        assertNull(d.book(id)); assertEquals(0, d.bookmarks(id).size); assertEquals(0, d.highlights(id).size); assertEquals(0, d.booksIn(c).size)
    }

    @Test fun `search matches title or author, case-insensitively`() {
        val d = db()
        d.addBook("content://x/4", "/p/4.epub", "Pride and Prejudice", "Jane Austen", "epub", 1)
        d.addBook("content://x/5", "/p/5.epub", "Emma", "Jane Austen", "epub", 1)
        assertEquals(2, d.search("austen").size); assertEquals(1, d.search("PRIDE").size); assertEquals(0, d.search("tolstoy").size)
    }

    @Test fun `collections count their books and can be renamed`() {
        val d = db()
        val id = d.addBook("content://x/6", "/p/6.epub", "C", "", "epub", 1)
        val c = d.addCollection("Later"); d.setInCollection(c, id, true)
        assertEquals(1, d.collections().first { it.id == c }.count)
        d.renameCollection(c, "Soon"); assertNotNull(d.collections().firstOrNull { it.name == "Soon" })
        d.setInCollection(c, id, false); assertEquals(0, d.collections().first { it.id == c }.count)
    }
}
