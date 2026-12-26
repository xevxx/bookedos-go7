// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.data

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.database.sqlite.transaction
import com.bookedos.reader.engine.Book
import com.bookedos.reader.engine.epub.Epub
import com.bookedos.reader.engine.layout.ReflowBook
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.Charset
import java.util.UUID

/**
 * Bringing a document into the library.
 *
 * The file is COPIED into the app's own storage. A content URI from the picker can stop resolving
 * (the provider app is gone, the card was pulled, the permission grant lapsed) and a book that
 * silently vanishes from the shelf is worse than the disk it costs. The original URI is kept so the
 * same file is not imported twice, and so "Reveal" can point back at it. A document is kept under the one URI it has
 * whichever way it was reached ([canonical]), and a file whose bytes are already on the shelf is not added again.
 *
 * Runs on a worker thread. Every step reports through [Result] rather than throwing, so a broken
 * file in a folder of forty does not stop the other thirty-nine.
 */
class Importer(private val context: Context, private val db: Db) {

    private val booksDir = File(context.filesDir, "books").also { it.mkdirs() }
    private val coversDir = File(context.filesDir, "covers").also { it.mkdirs() }

    sealed class Result {
        class Added(val id: Long, val title: String) : Result()
        class Exists(val id: Long, val sameSource: Boolean = true) : Result()
        class Skipped(val name: String, val why: String) : Result()
        class Failed(val name: String, val why: String) : Result()
    }

    fun coverFile(id: Long) = File(coversDir, "$id.png")

    /**
     * One document from the picker or a folder. Picked, and then met again in a folder (or in two folders, one inside
     * the other), it was two different URI strings and came in twice, each copy with its own place and notes.
     */
    fun importUri(uri: Uri): Result = importUri(uri, canonical(uri)) { displayName(uri) }

    /** A folder listing already supplied the display name a picker import needs to look up. */
    fun importUri(doc: Found): Result = importUri(doc.uri, doc.canonicalUri) { doc.name }

    private inline fun importUri(uri: Uri, key: Uri, nameOf: () -> String): Result {
        bookFor(key, uri)?.let { return Result.Exists(it) }
        val name = nameOf()
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext !in Book.EXTENSIONS) return Result.Skipped(name, "format .$ext is not supported")
        return withTemp(ext) { tmp ->
            try {
                context.contentResolver.openInputStream(uri)?.use { i -> FileOutputStream(tmp).use { o -> i.copyTo(o, 256 * 1024) } }
                    ?: return Result.Failed(name, "could not be read")
            } catch (e: Exception) { return Result.Failed(name, e.message ?: "could not be read") }
            // the same file through another provider (Downloads' own ids, a file manager's): the bytes say so
            sameFile(tmp, ext)?.let { return Result.Exists(it, sameSource = false) }
            finish(key.toString(), tmp, name)
        }
    }

    /**
     * A file the app can read directly. [displayName] names it on the shelf (a download's temp file has a
     * generated name); [sourceUri] is what "already in the library" is judged by (a catalog's download link).
     * [move]: the file is the app's own to take (a finished download), moved in by a rename rather than written a
     * second time.
     */
    fun importFile(src: File, displayName: String = src.name, sourceUri: String = Uri.fromFile(src).toString(), move: Boolean = false): Result {
        db.bookIdByUri(sourceUri)?.let { return Result.Exists(it) }
        val ext = displayName.substringAfterLast('.', src.extension).lowercase()
        if (ext !in Book.EXTENSIONS) return Result.Skipped(displayName, "format .$ext is not supported")
        sameFile(src, ext)?.let { return Result.Exists(it, sameSource = false) }
        return withTemp(ext) { tmp ->
            try { takeIn(src, tmp, move) } catch (e: Exception) { return Result.Failed(displayName, e.message ?: "could not be copied") }
            finish(sourceUri, tmp, displayName)
        }
    }

    /**
     * [block] with a new temp file for a document of [ext] (its HTML, for plain text, takes the same name), which [sweep]
     * leaves alone until [block] has done with it.
     */
    private inline fun <T> withTemp(ext: String, block: (File) -> T): T {
        val stem = "import-${UUID.randomUUID()}"
        val tmp = File(booksDir, "$stem.${Book.engineExt(ext)}")
        writing.add(stem)
        try {
            return block(tmp)
        } finally {
            tmp.delete()
            if (ext == "txt") File(booksDir, "$stem.html").delete()
            writing.remove(stem)
        }
    }

    /**
     * [src] into [dest]: moved by a rename when [move] (cacheDir and filesDir are one file system, so a finished download
     * goes into the library without its bytes being written a second time), copied otherwise, or when the rename fails.
     */
    internal fun takeIn(src: File, dest: File, move: Boolean) {
        if (move && src.renameTo(dest)) return
        src.copyTo(dest, overwrite = true)
    }

    /**
     * The book already kept for [key] (the document's [canonical] URI) or for [raw], the URI as it came; or one saved
     * before URIs were made canonical, in a folder's tree form (.../tree/<any>/document/<the same id>).
     */
    private fun bookFor(key: Uri, raw: Uri): Long? {
        db.bookIdByUri(key.toString())?.let { return it }
        if (raw != key) db.bookIdByUri(raw.toString())?.let { return it }
        val seg = key.pathSegments
        if (key.scheme != "content" || seg.size != 2 || seg[0] != "document") return null
        val authority = key.encodedAuthority ?: return null
        return db.bookIdByTreeDocument(authority, key.encodedPath!!.substringAfterLast('/'))
    }

    /**
     * A book on the shelf whose kept file holds exactly the bytes of [f], or null. Only books of the same format and
     * length are read, so an import that is new costs a query and, rarely, one comparison.
     */
    private fun sameFile(f: File, format: String): Long? {
        val len = f.length()
        if (len <= 0L) return null
        db.readableDatabase.rawQuery("SELECT id, path FROM books WHERE format = ? AND size IN (?, 0)", arrayOf(format, len.toString())).use { c ->
            while (c.moveToNext()) {
                val other = File(c.getString(1))
                if (other.length() == len && sameBytes(f, other)) return c.getLong(0)
            }
        }
        return null
    }

    /** [a] and [b] hold the same bytes (minSdk 30: no readNBytes, so each block is read to its end by hand). */
    private fun sameBytes(a: File, b: File): Boolean = try {
        a.inputStream().use { x -> b.inputStream().use { y ->
            val bx = ByteArray(64 * 1024); val by = ByteArray(64 * 1024)
            var same = true
            while (same) {
                val n = fill(x, bx); val m = fill(y, by)
                if (n != m) same = false
                else if (n == 0) break
                else for (i in 0 until n) if (bx[i] != by[i]) { same = false; break }
            }
            same
        } }
    } catch (_: Exception) { false }

    /** Reads until [buf] is full or the stream ends; the count read. */
    private fun fill(i: java.io.InputStream, buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) { val r = i.read(buf, n, buf.size - n); if (r < 0) break; n += r }
        return n
    }

    private fun finish(uri: String, tmpIn: File, name: String): Result {
        val ext = name.substringAfterLast('.', tmpIn.extension).lowercase()
        // The provider's size is a hint for folder rescans. Record the bytes received before any conversion.
        val size = tmpIn.length()
        val tmp: File
        val title: String; val author: String; val authorSort: String; val pageCount: Int
        var thumbnail: Bitmap? = null
        try {
            tmp = if (tmpIn.extension == "txt") textToHtml(tmpIn) else tmpIn
            val book = Book.open(tmp)
            try {
                val empty = try { book is ReflowBook && book.isEmptyForImport() } catch (_: Exception) { false }
                if (empty) {
                    val why = if (ext == "azw3" || ext == "azw") "no readable text (KF8-only Kindle file); convert it to EPUB with Calibre" else "no readable text"
                    return Result.Failed(name, why)
                }
                title = book.title.ifBlank { name.substringBeforeLast('.').replace('_', ' ') }
                author = book.author
                authorSort = book.authorSort
                pageCount = if (book.isReflowable) 0 else book.pageCount
                // EPUB and other formats may read images lazily from the file we opened.
                thumbnail = coverThumbnail(book, name)
            } finally {
                book.close()
            }
        } catch (e: Exception) {
            thumbnail?.recycle()
            return Result.Failed(name, "the engine could not open it: ${e.message ?: e.javaClass.simpleName}")
        }

        // A rolled-back SQLite ID can be reused while this import is still cleaning up.
        val kept = File(booksDir, "book-${tmp.name.removePrefix("import-")}")
        try {
            val id = try {
                db.writableDatabase.transaction {
                    val id = db.addBook(uri, kept.absolutePath, title, author, ext, size, authorSort)
                    if (id >= 0) {
                        takeIn(tmp, kept, move = true)
                        execSQL("UPDATE books SET page_count=? WHERE id=?", arrayOf(pageCount.toLong(), id))
                    }
                    id
                }
            } catch (e: Exception) {
                kept.delete()
                return Result.Failed(name, e.message ?: "could not be saved")
            }
            if (id < 0) return db.bookIdByUri(uri)?.let { Result.Exists(it) } ?: Result.Failed(name, "database refused it")
            if (thumbnail != null) saveCover(id, thumbnail)
            return Result.Added(id, title)
        } finally {
            thumbnail?.recycle()
        }
    }

    /**
     * Plain text becomes simple HTML so it reflows as paragraphs in a proportional face: a blank line separates
     * paragraphs, single line breaks inside a paragraph (hard-wrapped Gutenberg text) become spaces, and lines that
     * are indented or look like verse keep their breaks. The .txt copy is replaced by the .html one.
     */
    private fun textToHtml(txt: File): File {
        val out = File(txt.parentFile, txt.nameWithoutExtension + ".html")
        val text = decodeText(txt.readBytes())
        // no <title>: a text file has no title of its own, and the name this copy goes by is the import's temporary one
        // ("import-14596974432503" was what the shelf showed for every text file); the shelf names it by its file's name
        val sb = StringBuilder("<!DOCTYPE html><html><head><meta charset=\"utf-8\"></head><body>\n")
        for (block in text.replace("\r\n", "\n").replace('\r', '\n').split(Regex("\n[ \t]*\n+"))) {
            val lines = block.trimEnd().lines().filter { it.isNotBlank() }
            if (lines.isEmpty()) continue
            val verse = lines.size > 1 && lines.count { it.startsWith(" ") || it.startsWith("\t") } >= lines.size / 2
            if (verse) sb.append("<p style=\"white-space:pre-wrap;text-align:left\">").append(lines.joinToString("\n") { esc(it) }).append("</p>\n")
            else sb.append("<p>").append(esc(lines.joinToString(" ") { it.trim() })).append("</p>\n")
        }
        sb.append("</body></html>\n")
        out.writeText(sb.toString()); txt.delete()
        return out
    }
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /**
     * Temp files of an import that never finished (the app died partway, say a native engine crash) are removed; not
     * one an import is writing now. The shelf sweeps each time it is built, and it is built again while an import runs (Dark App
     * switched under it): the copy was deleted from under the import, and that book did not come in.
     */
    fun sweep() {
        val files = booksDir.listFiles() ?: return
        files.filter { it.name.startsWith("import-") && it.nameWithoutExtension !in writing }.forEach { it.delete() }
        // Check for active imports before reading the database. Once an import leaves writing, its row has committed
        // or rolled back. Only files published by this importer are candidates, so older numbered files are untouched.
        val published = files.filter { it.name.startsWith("book-") && "import-${it.nameWithoutExtension.removePrefix("book-")}" !in writing }
        if (published.isNotEmpty()) {
            val paths = db.bookPaths()
            published.filter { it.absolutePath !in paths }.forEach { it.delete() }
        }
        // a removed book's copy left aside when the app died reading its print (LibraryActivity.remove): an hour old at least
        files.filter { it.name.startsWith(REMOVED_PREFIX) && System.currentTimeMillis() - it.lastModified() > 3_600_000L }.forEach { it.delete() }
    }

    /** Package metadata only, on a worker. An empty value records that a book was checked. */
    fun fillExistingAuthorSorts(): Boolean {
        var changed = false
        for (book in db.epubsWithoutAuthorSort()) {
            val sort = try {
                val (author, key) = Epub.authorMetadata(File(book.path))
                key.takeIf { author == book.author }.orEmpty()
            } catch (_: Exception) {
                ""
            }
            if (db.fillAuthorSort(book, sort) && sort.isNotEmpty()) changed = true
        }
        return changed
    }

    /** Best effort. A book without a thumbnail shows its title on the shelf. */
    private fun coverThumbnail(book: Book, name: String): Bitmap? = try {
        if (book is ReflowBook) book.coverThumbnail(300)
        else book.render(0, 300f / maxOf(book.pageSize(0).width(), 1f))
    } catch (e: Exception) {
        android.util.Log.w("Reader", "cover for $name failed: ${e.message}")
        null
    }

    private fun saveCover(id: Long, page: Bitmap) {
        try {
            val bmp = trimmed(page)
            try {
                // a write that fails (a full disk) returns false rather than throwing: no half cover left behind
                val ok = FileOutputStream(coverFile(id)).use { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) }
                if (!ok) coverFile(id).delete()
            } finally {
                if (bmp !== page) bmp.recycle()
            }
        } catch (e: Exception) { android.util.Log.w("Reader", "cover for $id failed: ${e.message}"); coverFile(id).delete() }
    }

    /** [bmp] cut to its cover picture (CoverTrim), or [bmp] itself when there is nothing to cut. */
    private fun trimmed(bmp: Bitmap): Bitmap {
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h); bmp.getPixels(px, 0, w, 0, 0, w, h)
        val box = CoverTrim.picture(px, w, h) ?: return bmp
        return Bitmap.createBitmap(bmp, box[0], box[1], box[2] - box[0], box[3] - box[1])
    }

    /**
     * Once: the covers made before CoverTrim, cut to their pictures the same way, so the books already on the shelf
     * look like the ones added from now on. True when any cover changed (the shelf then redraws). A marker file keeps it
     * to one pass once every cover has been written; a cover that cannot be read is left alone. A new cover replaces
     * the old one only when it was written whole (compress reports a failed write, a full disk, by returning false).
     */
    fun trimOldCovers(): Boolean {
        val marker = File(coversDir, ".trimmed-1")
        if (marker.exists()) return false
        var changed = false
        var failed = false
        // not one an import is writing right now (a book opened from another app as the shelf starts): its cover is
        // cut as it is made
        val settled = System.currentTimeMillis() - 10_000L
        coversDir.listFiles { f -> f.name.endsWith(".png") && f.lastModified() < settled }?.forEach { f ->
            try {
                val bmp = android.graphics.BitmapFactory.decodeFile(f.absolutePath) ?: return@forEach
                val cut = trimmed(bmp)
                if (cut !== bmp) {
                    val tmp = File(coversDir, f.name + ".tmp")
                    val ok = FileOutputStream(tmp).use { out -> cut.compress(Bitmap.CompressFormat.PNG, 90, out).also { if (it) out.fd.sync() } }
                    if (ok && tmp.renameTo(f)) changed = true else { tmp.delete(); failed = true }
                    cut.recycle()
                }
                bmp.recycle()
            } catch (e: Exception) { android.util.Log.w("Reader", "cover ${f.name} not trimmed: ${e.message}"); failed = true }
        }
        if (!failed) try { marker.createNewFile() } catch (_: Exception) {}
        return changed
    }

    /**
     * A document met in a folder: its URI (in the folder's tree form), its name, its size and when it last changed (0 when
     * its folder's app does not say).
     */
    class Found(val uri: Uri, val name: String, val size: Long, val modified: Long) {
        /** Its one URI ([canonical]). */
        internal val canonicalUri: Uri = canonical(uri)
        val address: String get() = canonicalUri.toString()
        /**
         * How a folder's check knows this very file again: its address with its size and date. The same address holding
         * other bytes later (a file saved over it, or another one saved under its name) is another file.
         */
        val key: String get() = "$address|$size|$modified"
    }

    /**
     * Every supported document under a folder the user picked (a document tree URI), recursively, imported: [onEach] is
     * told each one and what became of it.
     */
    fun scanTree(tree: Uri, onEach: (Found, Result) -> Unit, isCancelled: () -> Boolean) =
        walkTree(tree, { doc -> onEach(doc, importUri(doc)) }, isCancelled)

    /**
     * Every supported document under [tree], recursively, handed to [onDoc] as it is met, and nothing imported: for a
     * caller that decides first (a folder's check on opening passes over what is on the shelf already). A folder that
     * cannot be read (its grant gone, its card out) has nothing in it.
     */
    fun walkTree(tree: Uri, onDoc: (Found) -> Unit, isCancelled: () -> Boolean) {
        val root = try { DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)) } catch (_: Exception) { return }
        walk(tree, root, onDoc, isCancelled, 0)
    }

    /** The document is on the shelf already, under its canonical or raw URI. */
    fun has(doc: Found): Boolean = bookFor(doc.canonicalUri, doc.uri) != null

    private fun walk(tree: Uri, children: Uri, onDoc: (Found) -> Unit, isCancelled: () -> Boolean, depth: Int) {
        if (depth > 6 || isCancelled()) return
        val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        val c = try { context.contentResolver.query(children, cols, null, null, null) } catch (_: Exception) { null } ?: return
        c.use {
            while (it.moveToNext() && !isCancelled()) {
                val docId = it.getString(0); val name = it.getString(1) ?: ""; val mime = it.getString(2) ?: ""
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    walk(tree, DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId), onDoc, isCancelled, depth + 1)
                } else if (name.substringAfterLast('.', "").lowercase() in Book.EXTENSIONS) {
                    val size = if (it.isNull(3)) -1L else it.getLong(3)
                    val modified = if (it.isNull(4)) 0L else it.getLong(4)
                    onDoc(Found(DocumentsContract.buildDocumentUriUsingTree(tree, docId), name, size, modified))
                }
            }
        }
    }

    /**
     * A file's bytes in short (MD5, in hex), or null when it cannot be read: how a book taken off the shelf is known again
     * in a checked folder under another address. Only a document of a removed book's very size is read for it.
     */
    fun print(uri: Uri): String? = try { context.contentResolver.openInputStream(uri)?.use { printOf(it) } } catch (_: Exception) { null }

    fun delete(book: Db.Book) {
        File(book.path).delete(); coverFile(book.id).delete(); db.deleteBook(book.id)
    }

    companion object {
        /** The temp files imports are writing now, by name without extension, whichever Importer writes them. */
        private val writing: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

        /**
         * The one URI a document has, whichever way it was reached. A folder's scan names a file
         * .../tree/<folder>/document/<id>, the picker names the same file .../document/<id>: both are kept, and looked
         * up, as the picker's. Anything else (a file, another app's content URI) is its own name.
         */
        /** The start of the name a removed book's kept copy is moved aside under, while its print is read. */
        const val REMOVED_PREFIX = "removed-"

        /** [print] of a stream, read to its end. */
        fun printOf(i: java.io.InputStream): String {
            val md = java.security.MessageDigest.getInstance("MD5"); val buf = ByteArray(256 * 1024)
            while (true) { val n = i.read(buf); if (n < 0) break; md.update(buf, 0, n) }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        /** [print] of a file of the app's own (a book's kept copy), or null when it cannot be read. */
        fun printOf(f: File): String? = try { f.inputStream().use { printOf(it) } } catch (_: Exception) { null }

        fun canonical(uri: Uri): Uri {
            val seg = uri.pathSegments
            if (uri.scheme != "content" || uri.authority == null) return uri
            return if (seg.size == 4 && seg[0] == "tree" && seg[2] == "document") DocumentsContract.buildDocumentUri(uri.authority, seg[3]) else uri
        }

        /**
         * Plain text's characters, whatever it was saved as. A byte-order mark says which (UTF-8, UTF-16 either way); a
         * file of every other byte zero is UTF-16 without one. Otherwise the bytes are counted as UTF-8: whole characters
         * of more than one byte against stray bytes, which begin or continue no whole character. No strays: UTF-8. No whole
         * characters, or strays far outnumbering them: Windows-1252 (Latin-1 with curly quotes and dashes: old Gutenberg
         * etexts, Notepad files), whose accented letters and quotes make a whole UTF-8 character only by accident.
         * Between the two: UTF-8, each stray read as Windows-1252. One bad byte (a curly apostrophe pasted from Notepad)
         * used to send the whole file to Windows-1252, and every correct quote and dash in the book came out as three
         * letters of mojibake. A character cut off at the very end (a file that stopped short) is not counted, and shows
         * as one replacement mark. readText() had the Latin-1 fallback behind a catch, but it never throws on bad UTF-8:
         * every accented letter and curly quote came in as a replacement mark, and the .txt is gone once converted, so
         * importing it again changed nothing.
         */
        fun decodeText(bytes: ByteArray): String {
            fun at(i: Int) = bytes[i].toInt() and 0xFF
            val n = bytes.size
            if (n >= 3 && at(0) == 0xEF && at(1) == 0xBB && at(2) == 0xBF) return String(bytes, 3, n - 3, Charsets.UTF_8)
            if (n >= 2 && at(0) == 0xFF && at(1) == 0xFE) return String(bytes, 2, n - 2, Charsets.UTF_16LE)
            if (n >= 2 && at(0) == 0xFE && at(1) == 0xFF) return String(bytes, 2, n - 2, Charsets.UTF_16BE)
            // no mark: ASCII-range text in UTF-16 has a zero in every other byte, which no 8-bit text has
            val probe = minOf(n, 4096) and 1.inv()
            if (probe >= 4) {
                var evenZero = 0; var oddZero = 0
                for (i in 0 until probe) if (bytes[i].toInt() == 0) { if (i % 2 == 0) evenZero++ else oddZero++ }
                val half = probe / 2
                if (oddZero * 10 >= half * 4 && evenZero * 20 < half) return String(bytes, Charsets.UTF_16LE)
                if (evenZero * 10 >= half * 4 && oddZero * 20 < half) return String(bytes, Charsets.UTF_16BE)
            }
            val count = Utf8Scan(bytes)
            if (count.stray == 0 && count.cut < 0) return String(bytes, Charsets.UTF_8)
            if (count.whole == 0 || count.stray > count.whole * STRAYS_PER_WHOLE) return String(bytes, WINDOWS_1252)
            // UTF-8 with a few bytes that are not: the runs between them as UTF-8, each stray as Windows-1252 (a second
            // pass, which only a file like this takes, notes where they are)
            val scan = Utf8Scan(bytes, keep = true)
            val sb = StringBuilder(n)
            var run = 0
            for (i in scan.strays) { sb.append(String(bytes, run, i - run, Charsets.UTF_8)).append(CP1252_HIGH[at(i) - 0x80]); run = i + 1 }
            val end = if (scan.cut >= 0) scan.cut else n
            sb.append(String(bytes, run, end - run, Charsets.UTF_8))
            if (scan.cut >= 0) sb.append('\uFFFD')
            return sb.toString()
        }

        /**
         * Text with no more strays than this to each whole UTF-8 character is read as UTF-8. Windows-1252 text makes a
         * whole UTF-8 character only by accident (an accented capital before a curly quote; in French an e acute, a
         * no-break space and a closing guillemet), a few in a hundred of its accented letters and quotes at the most; a
         * UTF-8 file with a passage pasted from Notepad has far more whole characters than strays. Between the two, UTF-8
         * loses less: its strays still read as Windows-1252, where Windows-1252 would split every whole character into
         * two or three wrong ones.
         */
        private const val STRAYS_PER_WHOLE = 4
        private val WINDOWS_1252: Charset = Charset.forName("windows-1252")
        /** Bytes 0x80 to 0xFF as Windows-1252 reads them. */
        private val CP1252_HIGH = String(ByteArray(128) { (it + 0x80).toByte() }, WINDOWS_1252)
    }

    /**
     * How [bytes] reads as UTF-8: [whole] characters of more than one byte, [stray] bytes that begin or continue no whole
     * character (each counted on its own, and its place kept in [strays] when [keep]), and [cut], where a character that
     * runs off the end starts (-1: none). UTF-8's own rules, as the decoder's: no overlong forms, no surrogates, nothing
     * past U+10FFFF.
     */
    private class Utf8Scan(bytes: ByteArray, keep: Boolean = false) {
        var whole = 0; private set
        var stray = 0; private set
        var cut = -1; private set
        val strays = ArrayList<Int>()

        init {
            val n = bytes.size
            var i = 0
            while (i < n) {
                val b = bytes[i].toInt() and 0xFF
                if (b < 0x80) { i++; continue }
                val len = when (b) { in 0xC2..0xDF -> 2; in 0xE0..0xEF -> 3; in 0xF0..0xF4 -> 4; else -> 0 }
                var k = 1
                while (k < len && i + k < n && follows(b, k, bytes[i + k].toInt() and 0xFF)) k++
                when {
                    len > 0 && k == len -> { whole++; i += len }
                    len > 0 && i + k == n -> { cut = i; i = n }
                    else -> { stray++; if (keep) strays.add(i); i++ }
                }
            }
        }

        /** [x] can be byte [k] (from 1) of a character that [lead] begins. */
        private fun follows(lead: Int, k: Int, x: Int): Boolean = if (k > 1) x in 0x80..0xBF else when (lead) {
            0xE0 -> x in 0xA0..0xBF
            0xED -> x in 0x80..0x9F
            0xF0 -> x in 0x90..0xBF
            0xF4 -> x in 0x80..0x8F
            else -> x in 0x80..0xBF
        }
    }

    private fun displayName(uri: Uri): String {
        val fallback = uri.lastPathSegment?.substringAfterLast('/') ?: "document"
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) return it.getString(0) ?: fallback
            }
        } catch (_: Exception) {}
        return fallback
    }
}
