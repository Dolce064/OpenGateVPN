package com.payaq.opengatevpn.data.quality

import org.junit.Assert.*
import org.junit.Test

class MeasurementRegressionTest {
    @Test fun ratesUseActualElapsedTime() {
        val meter = TrafficMeter()
        val first = meter.sample(0, 0, 1000)!!
        assertNull(first.downloadMbps)
        val sample = meter.sample(10_000_000, 2_000_000, 3000)!!
        assertEquals(40.0, sample.downloadMbps!!, 0.0001)
        assertEquals(8.0, sample.uploadMbps!!, 0.0001)
        assertEquals(12_000_000.0 / 1048576.0, sample.totalMiB, 0.0001)
        assertEquals(8.0, meter.sample(11_000_000, 2_000_000, 4000)!!.downloadMbps!!, 0.0001)
    }

    @Test fun counterResetAndNonMonotonicSampleDoNotInventRates() {
        val meter = TrafficMeter()
        meter.sample(100, 200, 1000)
        assertNull(meter.sample(200, 300, 1000))
        assertNull(meter.sample(200, 300, 900))
        assertNull(meter.sample(10, 20, 2000)!!.downloadMbps)
        assertEquals(0.0, meter.sample(10, 20, 3000)!!.downloadMbps!!, 0.0)
        meter.reset()
        assertNull(meter.sample(100, 200, 4000)!!.downloadMbps)
    }

    @Test fun mailboxKeepsOnlyLatestOfManyEvents() {
        val mailbox = LatestSnapshot<Int>()
        assertTrue(mailbox.offer(0))
        for (i in 1..10000) assertFalse(mailbox.offer(i))
        assertEquals(10000, mailbox.take()!!)
        assertFalse(mailbox.finish())
        assertTrue(mailbox.offer(10001))
    }

    @Test fun clearSupersedesQueuedOldHistory() {
        val mailbox = LatestSnapshot<List<String>>()
        assertTrue(mailbox.offer(listOf("old")))
        assertFalse(mailbox.offer(emptyList()))
        assertTrue(mailbox.take()!!.isEmpty())
        assertFalse(mailbox.offer(listOf("new")))
        assertTrue(mailbox.finish())
        assertEquals(listOf("new"), mailbox.take())
        assertFalse(mailbox.finish())
    }
}
