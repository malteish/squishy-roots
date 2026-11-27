package org.akanework.gramophone

import android.app.Application
import android.content.ContentUris
import android.provider.MediaStore
import coil3.ImageLoader
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.size.Size
import coil3.toCoilUri
import com.malteish.squishyroots.CoverThumbs
import kotlinx.coroutines.runBlocking
import org.akanework.gramophone.logic.GramophoneAlbumArtProvider
import org.akanework.gramophone.logic.utils.CoilArtPipeline
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import javax.imageio.ImageIO

/**
 * Squishy: List covers. On the Samsung tablet (Android 13) the system has no thumbnail for most
 * songs, so the app looks itself (embedded picture, image in the folder, system last) and keeps
 * small copies and misses in its cache, so a list row costs next to nothing the second time.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ThumbnailFallbackTest {

    private val context = RuntimeEnvironment.getApplication()
    private val songFile = File("/storage/emulated/0/Musik/Nena/Nena/01 - 99 Luftballons.mp3")
    private val smallOptions get() = Options(context, Size(100, 100))
    private val mediaUri =
        ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, 42)

    @get:Rule
    val tmp = TemporaryFolder()

    /** Robolectric has no external storage by default; asking for "all files" access needs one. */
    @Before
    fun externalStorage() {
        ShadowEnvironment.addExternalDir("extern")
    }

    private fun jpeg(): ByteArray = ByteArrayOutputStream().also {
        ImageIO.write(BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "jpg", it)
    }.toByteArray()

    @Test
    fun smallSongCoverKnowsItsSong() {
        val uri = GramophoneAlbumArtProvider.buildSongUri(42, songFile).toCoilUri()
        val data = CoilArtPipeline.ThumbnailMapper().map(uri, smallOptions)
        assertEquals(CoilArtPipeline.LoadThumbnailData(mediaUri, 42, songFile), data)
    }

    @Test
    fun bigSongCoverIsNotAThumbnail() {
        val uri = GramophoneAlbumArtProvider.buildSongUri(42, songFile).toCoilUri()
        assertNull(CoilArtPipeline.ThumbnailMapper().map(uri, Options(context, Size(2000, 2000))))
    }

    /** No MediaStore in Robolectric: the system thumbnail fails like on the tablet. */
    @Test
    fun listCoverComesFromTheFolderWhenTheSystemHasNone() = runBlocking {
        val folder = tmp.newFolder("Nena")
        val song = File(folder, "01 - 99 Luftballons.mp3").apply { writeBytes(ByteArray(1)) }
        val cover = jpeg()
        File(folder, "Cover.JPG").writeBytes(cover)
        val result = CoilArtPipeline.ThumbnailFetcherFactory()
            .create(CoilArtPipeline.LoadThumbnailData(mediaUri, 42, song), smallOptions,
                ImageLoader.Builder(context).build()).fetch()
        assertTrue(result is SourceFetchResult)
        val file = (result as SourceFetchResult).source.file().toFile()
        assertEquals(CoverThumbs.dir(context), file.parentFile)
        assertArrayEquals(cover, file.readBytes())
    }

    @Test
    fun listCoverWithoutAnySourceFails() {
        val song = File(tmp.newFolder("Leer"), "a.mp3").apply { writeBytes(ByteArray(1)) }
        try {
            runBlocking {
                CoilArtPipeline.ThumbnailFetcherFactory()
                    .create(CoilArtPipeline.LoadThumbnailData(mediaUri, 43, song), smallOptions,
                        ImageLoader.Builder(context).build()).fetch()
            }
            fail("expected an exception")
        } catch (_: CoilArtPipeline.NoAlbumArtException) {
        }
    }

    @Test
    fun plainThumbnailErrorStays() {
        try {
            runBlocking {
                CoilArtPipeline.ThumbnailFetcherFactory()
                    .create(CoilArtPipeline.LoadThumbnailData(mediaUri), smallOptions,
                        ImageLoader.Builder(context).build()).fetch()
            }
            fail("expected an exception")
        } catch (_: Exception) {
        }
    }

    private class Counted(name: String, key: String, val result: () -> ByteArray?) {
        var calls = 0
        val source = CoverThumbs.Source(name, key) { calls++; result() }
    }

    @Test
    fun firstSourceWithAPictureWinsAndIsRemembered() = runBlocking {
        val dir = tmp.newFolder("cache")
        val none = Counted("eingebettet", "e1") { null }
        val bad = Counted("ordner", "o1") { byteArrayOf(0) }
        val good = Counted("system", "s1") { byteArrayOf(1, 2) }
        val sources = listOf(none.source, bad.source, good.source)
        // "shrink" stands in for decoding: a single zero byte is not a picture
        val shrink = { b: ByteArray -> if (b.size == 1) null else b + 9.toByte() }
        val first = CoverThumbs.find(dir, "lied", sources, shrink)
        assertNotNull(first)
        assertArrayEquals(byteArrayOf(1, 2, 9), first!!.readBytes())
        assertEquals(first, CoverThumbs.find(dir, "lied", sources, shrink))
        assertEquals(listOf(1, 1, 1), listOf(none.calls, bad.calls, good.calls))
    }

    @Test
    fun aSongWithoutCoverIsOnlySearchedOnce() = runBlocking {
        val dir = tmp.newFolder("cache")
        val a = Counted("eingebettet", "e2") { null }
        val b = Counted("ordner", "o2") { throw CoverThumbs.NoCover("kein Cover in /x") }
        val sources = listOf(a.source, b.source)
        assertNull(CoverThumbs.find(dir, "/x/lied.mp3", sources) { it })
        assertNull(CoverThumbs.find(dir, "/x/lied.mp3", sources) { it })
        assertEquals(listOf(1, 1), listOf(a.calls, b.calls))
        val note = dir.listFiles()!!.single { it.name.endsWith(".kein") }.readText()
        assertEquals("/x/lied.mp3\n  eingebettet: nichts gefunden\n  ordner: kein Cover in /x",
            note)
    }

    @Test
    fun aNewKeyIsANewChance() = runBlocking {
        val dir = tmp.newFolder("cache")
        assertNull(CoverThumbs.find(dir, "lied",
            listOf(CoverThumbs.Source("ordner", "o3|alt") { null })) { it })
        assertNotNull(CoverThumbs.find(dir, "lied",
            listOf(CoverThumbs.Source("ordner", "o3|neu") { byteArrayOf(7) })) { it })
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".kein") })
    }

    /** An error that may pass (storage not ready yet) must not hide a cover for good. */
    @Test
    fun passingErrorsAreNotWrittenDown() = runBlocking {
        val dir = tmp.newFolder("cache")
        val flaky = Counted("system", "s4") { throw IOException("gerade nicht") }
        assertNull(CoverThumbs.find(dir, "lied", listOf(flaky.source)) { it })
        assertNull(CoverThumbs.find(dir, "lied", listOf(flaky.source)) { it })
        assertEquals(1, flaky.calls)
        assertEquals(0, dir.listFiles()!!.size)
    }
}
