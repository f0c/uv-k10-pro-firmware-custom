package io.github.f0c.k10bleplus

import io.github.f0c.k10bleplus.audio.RecordingInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Files

class RecordingSearchTest {
    private fun r(n: String, s: Double, x: RecordingInfo.Extra = RecordingInfo.Extra(), pic: Boolean = false) = RecordingInfo(n, RecordingInfo.stamp(n)!!, s, pic, x)
    private val a = r("FM-144.640_20261229-080000.wav", 4.0, RecordingInfo.Extra(star = true, tags = listOf("APRS"), dbm = -80))
    private val b = r("FM-437.550_ISS_20261230-101500-2.wav", 300.0, RecordingInfo.Extra(tags = listOf("好图"), note = "Robot 36", dbm = -101, lat = 1.5, lon = -2.5), true)
    private val c = r("AM-7.144_20261201-120000.wav", 60.0, RecordingInfo.Extra(dbm = -60))
    private val d = r("REC_20261230-120000.wav", 0.5)
    private val now = RecordingInfo.stamp("x_20261230-200000.wav")!!
    private fun q(q: RecordingInfo.Query) = RecordingInfo.find(listOf(a, b, c, d), q, now).joinToString("") { when (it.file) { a.file -> "a"; b.file -> "b"; c.file -> "c"; else -> "d" } }
    private fun t(s: String) = q(RecordingInfo.Query(s))

    @Test
    fun foundByWhatTheNameAndTheNotesSay() {
        assertEquals(listOf("FM", 144.64, "", "2m"), listOf<Any?>(a.mode, a.mhz, a.sat, a.band)); assertEquals("ISS", b.sat)
        assertEquals("", d.mode); assertNull(d.mhz); assertEquals(listOf("2m", "70cm", "40m", ""), listOf(a, b, c, d).map { it.band })
        assertEquals("dbac", t(""))
        assertEquals(listOf("a", "a", "c", "b"), listOf("144", "144.64", "7.144", "437.55 fm").map { t(it) })
        assertEquals(listOf("b", "b", "a", "b", "b", "db", "c", ""), listOf("iss", "70CM", "#aprs", "robot", "好图", "12-30", "2026-12-01", "xyz").map { t(it) })
        val e = RecordingInfo.Query()
        assertEquals(listOf("a", "b", "b", "bc", "db", "dba"), listOf(e.copy(star = true), e.copy(picture = true), e.copy(satellite = true), e.copy(atLeast = 10), e.copy(days = 1), e.copy(days = 2)).map { q(it) })
        assertEquals(listOf("bcad", "cabd"), listOf(RecordingInfo.Sort.LONGEST, RecordingInfo.Sort.STRONGEST).map { q(e.copy(sort = it)) })
        assertEquals(listOf("ISS", "好听", "test", "x"), RecordingInfo.tags(" ISS，好听 test,iss #x "))
        assertNull(RecordingInfo.stamp("whatever.wav"))
    }

    @Test
    fun notesAreKept() {
        val dir = Files.createTempDirectory("k10").toFile()
        try {
            assertEquals(emptyMap<String, RecordingInfo.Extra>(), RecordingInfo.load(dir))
            RecordingInfo.save(mapOf(a.file to a.extra, b.file to b.extra, d.file to d.extra), dir)
            assertEquals(mapOf(a.file to a.extra, b.file to b.extra), RecordingInfo.load(dir))
        } finally { dir.deleteRecursively() }
    }
}
