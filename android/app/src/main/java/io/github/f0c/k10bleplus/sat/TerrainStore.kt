package io.github.f0c.k10bleplus.sat

import android.content.Context
import android.graphics.BitmapFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.roundToInt

/** Height tiles and houses, kept in the cache of the app. */
class TerrainStore(private val context: Context) {
    private val memory = HashMap<Terrain.Key, FloatArray>()
    private fun dir(n: String) = File(context.cacheDir, n).apply { mkdirs() }

    private fun fetch(url: String, post: String? = null, timeout: Int = 20_000): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = timeout
        c.setRequestProperty("User-Agent", "K10BlePlus-Android (satellite site finder)")
        try {
            if (post != null) { c.requestMethod = "POST"; c.doOutput = true; c.outputStream.use { it.write(post.toByteArray()) } }
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            return c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }
    private fun decode(d: ByteArray): FloatArray? {
        val b = BitmapFactory.decodeByteArray(d, 0, d.size) ?: return null
        if (b.width != 256 || b.height != 256) return null
        val px = IntArray(65536); b.getPixels(px, 0, 256, 0, 0, 256, 256)
        return FloatArray(65536) { Terrain.terrarium(px[it]) }
    }
    private fun save(f: File, d: ByteArray) { val t = File(f.path + ".new"); t.writeBytes(d); t.renameTo(f) }

    /** A tile that does not come is left out; none at all: IOException. */
    suspend fun grid(lat: Double, lon: Double): Terrain.Grid = withContext(Dispatchers.IO) {
        val few = Semaphore(4)
        val got = coroutineScope {
            Terrain.tiles(lat, lon).map { k ->
                async {
                    synchronized(memory) { memory[k] }?.let { return@async k to it }
                    few.withPermit {
                        val f = File(dir("terrain"), "${k.z}-${k.x}-${k.y}.png")
                        val h = (if (f.exists()) decode(f.readBytes()) else null) ?: try {
                            val d = fetch("https://s3.amazonaws.com/elevation-tiles-prod/terrarium/${k.z}/${k.x}/${k.y}.png")
                            decode(d)?.also { save(f, d) }
                        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                        k to h
                    }
                }
            }.awaitAll().mapNotNull { (k, h) -> h?.let { k to it } }.toMap()
        }
        if (got.isEmpty()) throw IOException("AWS Terrain Tiles")
        synchronized(memory) { if (memory.size > 48) memory.clear(); memory.putAll(got) }
        Terrain.Grid(got)
    }

    /** Kept a week for a square of about 200 m; the answer is sometimes cut off, then the next server. */
    suspend fun houses(lat: Double, lon: Double): List<Terrain.House> = withContext(Dispatchers.IO) {
        val a = (lat / 0.002).roundToInt() * 0.002; val o = (lon / 0.002).roundToInt() * 0.002
        val f = File(dir("houses"), String.format(Locale.US, "%.3f_%.3f.json", a, o))
        if (f.exists() && System.currentTimeMillis() - f.lastModified() < 7 * 86_400_000L) try { return@withContext Terrain.houses(f.readText()) } catch (_: Exception) { }
        var last: Exception = IOException()
        for (s in listOf("https://overpass-api.de/api/interpreter", "https://overpass-api.de/api/interpreter", "https://overpass.kumi.systems/api/interpreter")) try {
            val d = fetch(s, "data=" + URLEncoder.encode(Terrain.query(a, o), "UTF-8"), 45_000)
            return@withContext Terrain.houses(String(d)).also { save(f, d) }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { last = e }
        throw last
    }
}
