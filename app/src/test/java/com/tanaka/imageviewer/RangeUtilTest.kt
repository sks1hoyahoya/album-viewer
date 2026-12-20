package com.tanaka.imageviewer

import com.tanaka.imageviewer.RangeUtil.Result
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class RangeUtilTest {
    private val L = 1000L
    @Test fun noHeaderIsFull() { assertEquals(Result.Full, RangeUtil.parse(null, L)); assertEquals(Result.Full, RangeUtil.parse("", L)) }
    @Test fun openEnded() { assertEquals(Result.Partial(0, 999), RangeUtil.parse("bytes=0-", L)) }
    @Test fun middle() { val r = RangeUtil.parse("bytes=100-199", L) as Result.Partial; assertEquals(100, r.start); assertEquals(199, r.end); assertEquals(100, r.length) }
    @Test fun endClamped() { assertEquals(Result.Partial(900, 999), RangeUtil.parse("bytes=900-5000", L)) }
    @Test fun suffix() { assertEquals(Result.Partial(800, 999), RangeUtil.parse("bytes=-200", L)) }
    @Test fun suffixLargerThanFile() { assertEquals(Result.Partial(0, 999), RangeUtil.parse("bytes=-5000", L)) }
    @Test fun startBeyondEnd() { assertEquals(Result.Unsatisfiable, RangeUtil.parse("bytes=1000-", L)) }
    @Test fun zeroSuffix() { assertEquals(Result.Unsatisfiable, RangeUtil.parse("bytes=-0", L)) }
    @Test fun emptyFile() { assertEquals(Result.Unsatisfiable, RangeUtil.parse("bytes=0-", 0)) }
    @Test fun multiRangeUsesFirst() { assertEquals(Result.Partial(0, 9), RangeUtil.parse("bytes=0-9, 20-29", L)) }
    @Test fun caseAndSpaces() { assertEquals(Result.Partial(5, 9), RangeUtil.parse(" Bytes=5-9 ", L)) }
    @Test fun malformedIsFull() {
        assertEquals(Result.Full, RangeUtil.parse("bytes=abc-def", L))
        assertEquals(Result.Full, RangeUtil.parse("items=0-5", L))
        assertEquals(Result.Full, RangeUtil.parse("bytes=50-10", L))
        assertEquals(Result.Full, RangeUtil.parse("bytes=-", L))
    }
    @Test fun sliceReadsExactBytes() {
        val f = File.createTempFile("range", ".bin"); f.deleteOnExit()
        val data = ByteArray(300000) { (it * 7 % 251).toByte() }
        f.writeBytes(data)
        RangeUtil.openSlice(f, 123456, 1000).use { assertArrayEquals(data.copyOfRange(123456, 124456), it.readBytes()) }
        RangeUtil.openSlice(f, 299990, 10).use { assertArrayEquals(data.copyOfRange(299990, 300000), it.readBytes()) }
    }
}
