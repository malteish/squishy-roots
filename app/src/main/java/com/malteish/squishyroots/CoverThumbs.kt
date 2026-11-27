/*
 *     Squishy: eigene kleine Coverbilder für Listen, mit Gedächtnis für Fehlschläge.
 *
 *     Licensed under the GNU General Public License v3 or later, like Gramophone.
 */

package com.malteish.squishyroots

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.akanework.gramophone.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Listen zeigen pro Zeile ein kleines Cover. Auf dem Galaxy Tab liefert das System dafür meist
 * nichts, und die eigene Suche (Audiodatei öffnen, Ordner durchsuchen) ist teuer. Darum wird jedes
 * Ergebnis im Cache-Verzeichnis der App abgelegt: ein verkleinertes Bild oder der Vermerk, dass
 * eine Quelle nichts hat. Jede Zeile kostet danach nur noch ein paar Dateiabfragen.
 *
 * Die Schlüssel enthalten Änderungszeit und Größe der Dateien. Ein neues Cover oder eine neue
 * Berechtigung führt also von selbst zu einem neuen Versuch, eine neue App-Version auch.
 */
object CoverThumbs {
    /** Eine Quelle hat sicher kein Bild. Das wird gemerkt, bis sich der Schlüssel ändert. */
    class NoCover(message: String) : Exception(message)

    /**
     * Eine Quelle für ein Cover. [load] liefert die Bilddaten, null oder [NoCover], wenn es sicher
     * keins gibt. Jede andere Ausnahme gilt als vorübergehend und wird nur bis zum Neustart gemerkt.
     */
    class Source(val name: String, val key: String, val load: suspend () -> ByteArray?)

    private class Miss(val note: String, val lasting: Boolean)

    /** Kürzere Kante der abgelegten Bilder: mindestens so groß, höchstens knapp das Doppelte. */
    private const val TARGET = 320
    private const val MAX_BYTES = 200L * 1024 * 1024
    private const val MAX_REPORTED = 40

    // Das Tablet ist langsam: nie mehr als drei Suchen gleichzeitig, der Rest wartet.
    private val gate = Semaphore(3)
    private val transient = ConcurrentHashMap<String, String>()
    private val transientSongs = ConcurrentHashMap<String, String>()
    @Volatile private var dir: File? = null

    /** Das Cache-Verzeichnis. Beim ersten Aufruf nach einem Update verfallen alle Fehlschläge. */
    fun dir(context: Context): File {
        // Das System darf den Cache jederzeit leeren, darum die Prüfung bei jedem Aufruf.
        dir?.takeIf { it.isDirectory }?.let { return it }
        synchronized(this) {
            dir?.takeIf { it.isDirectory }?.let { return it }
            val d = File(context.cacheDir, "squishy-cover")
            d.mkdirs()
            val stamp = File(d, "version")
            val version = BuildConfig.VERSION_CODE.toString()
            val files = d.listFiles() ?: emptyArray()
            val tooBig = files.sumOf { it.length() } > MAX_BYTES
            val updated = runCatching { stamp.readText() }.getOrNull() != version
            for (f in files) {
                val name = f.name
                if (tooBig && name.endsWith(".jpg") || name.endsWith(".tmp") ||
                    updated && (name.endsWith(".txt") || name.endsWith(".kein"))) f.delete()
            }
            if (updated) runCatching { stamp.writeText(version) }
            dir = d
            return d
        }
    }

    /**
     * Das kleine Cover für [song] aus der ersten Quelle, die eins hat, oder null. [shrink]
     * verkleinert die Bilddaten zu einem JPEG, null heißt nicht lesbar.
     */
    suspend fun find(
        dir: File, song: String, sources: List<Source>, shrink: (ByteArray) -> ByteArray?
    ): File? {
        val notes = ArrayList<String>(sources.size)
        var lasting = true
        val kein = File(dir, hash("kein|$song") + ".kein")
        for (s in sources) {
            val name = hash(s.key)
            val hit = File(dir, "$name.jpg")
            val miss = File(dir, "$name.txt")
            if (hit.length() > 0) return hit
            val m = remembered(name, miss) ?: gate.withPermit {
                // Eine andere Zeile (gleicher Ordner) kann inzwischen fertig sein.
                if (hit.length() > 0) return hit
                remembered(name, miss) ?: run {
                    val r = load(s, hit, shrink)
                    if (r == null) {
                        kein.delete()
                        return hit
                    }
                    if (r.lasting) runCatching { miss.writeText(r.note) }
                    else transient[name] = r.note
                    r
                }
            }
            notes += "  ${s.name}: ${m.note}"
            if (!m.lasting) lasting = false
        }
        val summary = song + "\n" + notes.joinToString("\n")
        if (!lasting) {
            if (transientSongs.size < MAX_REPORTED) transientSongs[song] = summary
        } else if (!kein.exists()) {
            runCatching { kein.writeText(summary) }
        }
        return null
    }

    private fun remembered(name: String, miss: File): Miss? {
        transient[name]?.let { return Miss(it, false) }
        if (!miss.exists()) return null
        return Miss(runCatching { miss.readText() }.getOrDefault("gemerkt"), true)
    }

    private suspend fun load(s: Source, hit: File, shrink: (ByteArray) -> ByteArray?): Miss? {
        try {
            val bytes = s.load() ?: return Miss("nichts gefunden", true)
            val small = shrink(bytes)
                ?: return Miss("Bild nicht lesbar (${bytes.size} Bytes)", true)
            val tmp = File(hit.parentFile, "${hit.name}.${System.nanoTime()}.tmp")
            tmp.writeBytes(small)
            if (!tmp.renameTo(hit)) {
                tmp.delete()
                if (hit.length() == 0L) return Miss("Cache nicht schreibbar", false)
            }
            return null
        } catch (e: CancellationException) {
            throw e
        } catch (e: NoCover) {
            return Miss(e.message ?: "nichts gefunden", true)
        } catch (e: Exception) {
            return Miss("${e.javaClass.simpleName}: ${e.message}", false)
        }
    }

    private fun hash(key: String): String =
        MessageDigest.getInstance("SHA-1").digest(key.toByteArray())
            .joinToString("") { "%02x".format(it) }

    /** Verkleinert [bytes] auf Listengröße. null, wenn es kein lesbares Bild ist. */
    fun shrink(bytes: ByteArray): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= TARGET) sample *= 2
        val jpeg = bytes.size > 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte()
        if (sample == 1 && jpeg) return bytes
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        try {
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)) return null
            return out.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun hasAllFiles() =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()

    private fun granted(context: Context, permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun hasImages(context: Context) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            granted(context, Manifest.permission.READ_MEDIA_IMAGES)
        else granted(context, Manifest.permission.READ_EXTERNAL_STORAGE)

    /** Was die App im Dateisystem sehen darf. Teil der Schlüssel für Ordner und System. */
    fun access(context: Context): String =
        (if (hasAllFiles()) "a" else "") + (if (hasImages(context)) "i" else "")

    /** Für die Diagnose: was die App in [folder] sieht, wenn dort kein Cover zu finden war. */
    fun describeFolder(folder: File): String {
        val names = folder.list() ?: return "Ordner nicht lesbar: ${folder.path}"
        val kinds = names.groupingBy { it.substringAfterLast('.', "").lowercase() }.eachCount()
        val images = names.filter {
            it.substringAfterLast('.', "").lowercase() in IMAGE_EXT
        }
        return "kein Cover in ${folder.path} (${names.size} Einträge nach Endung: $kinds, " +
                "Bilder: ${images.take(8)})"
    }

    private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic")

    /** Der Diagnosetext: Gerät, Berechtigungen, Zahlen und die Titel ohne Cover mit Gründen. */
    fun report(context: Context, time: String): String {
        val files = dir(context).listFiles() ?: emptyArray()
        val missing = files.filter { it.name.endsWith(".kein") }
        val shown = missing.sortedByDescending { it.lastModified() }.take(MAX_REPORTED)
        return buildString {
            appendLine("=== Cover-Diagnose $time ===")
            appendLine("App ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}), " +
                    "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} " +
                    "(SDK ${Build.VERSION.SDK_INT})")
            appendLine("Zugriff auf alle Dateien: ${hasAllFiles()}, Bilder lesen: " +
                    "${hasImages(context)}")
            appendLine("Cache: ${files.count { it.name.endsWith(".jpg") }} Bilder, " +
                    "${files.count { it.name.endsWith(".txt") }} gemerkte Fehlschläge, " +
                    "${missing.size} Titel ohne Cover, ${transientSongs.size} mit Fehler")
            if (transientSongs.isNotEmpty()) {
                appendLine("--- Fehler seit dem App-Start ---")
                transientSongs.values.forEach { appendLine(it) }
            }
            appendLine("--- Titel ohne Cover (${shown.size} von ${missing.size}) ---")
            shown.forEach { appendLine(runCatching { it.readText() }.getOrDefault(it.name)) }
        }
    }
}
