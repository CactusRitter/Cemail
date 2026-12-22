package com.cemail.app

import com.ce.kit.ui.glass.PageEnd
import com.ce.kit.ui.glass.pageEnd
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderEndTest {
    @Test
    fun theCardNeverEndsBelowThePillsMiddle() = assertEquals(PageEnd(32f, 28f, 0f), pageEnd(0f, 500f, 72f, 28f, least = 32f))

    @Test
    fun wholeCardWhileThereIsMoreBelow() = assertEquals(PageEnd(0f, 28f, 0f), pageEnd(0f, 500f, 72f, 28f))

    @Test
    fun cardEndsAbovePillAtTheEndAndForShortMessages() {
        assertEquals(PageEnd(72f, 0f, 0f), pageEnd(500f, 500f, 72f, 28f))
        assertEquals(PageEnd(72f, 0f, 0f), pageEnd(0f, 0f, 72f, 28f))
    }

    @Test
    fun followsTheScrollNearTheEnd() = assertEquals(PageEnd(36f, 14f, 0f), pageEnd(464f, 500f, 72f, 28f))

    @Test
    fun shrunkPageIsLiftedWithoutJumps() {
        assertEquals(0f, pageEnd(0f, 2000f, 72f, 28f, 30f).lift, 0f)
        assertEquals(PageEnd(72f, 0f, 30f), pageEnd(2000f, 2000f, 72f, 28f, 30f))
        var last = pageEnd(0f, 2000f, 72f, 28f, 30f)
        for (y in 1..2000) {
            val now = pageEnd(y.toFloat(), 2000f, 72f, 28f, 30f)
            assertTrue(now.trim - last.trim in 0f..1.2f && now.lift - last.lift in 0f..0.2f)
            last = now
        }
    }
}
