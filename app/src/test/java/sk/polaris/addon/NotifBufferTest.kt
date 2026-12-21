package sk.polaris.addon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotifBufferTest {
    private var now = 0L
    private fun buffer(epoch: String = "e1", revs: Map<String, String> = emptyMap()) = NotifBuffer(epoch, LinkedHashMap(revs)) { now }
    private fun n(id: String, ts: Long = now) = OutNotif(id, "p", "App", "", "T", "x", ts, 0, true)
    private fun NotifBuffer.ids(e: String, q: Long) = since(e, q).items.map { it.n.id }

    @Test fun incrementalSync() {
        val b = buffer()
        b.post(n("a"), "1"); b.post(n("b"), "1")
        assertEquals(listOf("a", "b"), b.ids("", 0))
        val next = b.since("", 0).next
        assertTrue(b.ids("e1", next).isEmpty())
        b.post(n("c"), "1")
        assertEquals(listOf("c"), b.ids("e1", next))
    }

    @Test fun repostedSameContentIsNoChangeAndUpdateIsOneItem() {
        val b = buffer()
        assertTrue(b.post(n("a"), "1"))
        assertFalse(b.post(n("a", 99), "1"))
        assertTrue(b.post(n("a"), "2"))
        assertEquals(1, b.since("", 0).items.size)
    }

    @Test fun removedIsKeptShortlyForConnectedRadioOnly() {
        val b = buffer()
        b.post(n("a"), "1")
        b.remove("a")
        assertEquals(listOf("a"), b.ids("e1", 0))
        assertTrue(b.ids("", 0).isEmpty())
        now += NotifBuffer.KEEP_REMOVED_MS + 1
        assertTrue(b.ids("e1", 0).isEmpty())
    }

    @Test fun sameVersionAfterPhoneRestart() {
        val b = buffer()
        b.post(n("a", 100), "1")
        val rev = b.since("", 0).items[0].rev
        val after = buffer("e2", b.savedRevs())
        after.post(n("a", 999), "1")
        assertEquals(rev, after.since("e1", 1).items[0].rev)
    }

    @Test fun sameTextLongAfterDismissIsNew() {
        val b = buffer()
        b.post(n("a", 1), "ok")
        val rev = b.since("", 0).items[0].rev
        b.remove("a")
        now += NotifBuffer.KEEP_REMOVED_MS + 1
        b.post(n("a", 2), "ok")
        assertNotEquals(rev, b.since("", 0).items[0].rev)
    }

    @Test fun largeListComesInBatches() {
        val b = buffer()
        repeat(45) { b.post(n("$it"), "1") }
        var q = 0L
        var e = ""
        val got = ArrayList<String>()
        do {
            val r = b.since(e, q)
            got += r.items.map { it.n.id }
            q = r.next
            e = "e1"
        } while (r.more)
        assertEquals((0 until 45).map { "$it" }, got)
    }

    @Test fun filter() {
        fun ok(i: NotifFilter.Info) = NotifFilter.accept(i, "own", setOf("off"))
        assertTrue(ok(NotifFilter.Info("p", title = "T")))
        assertFalse(ok(NotifFilter.Info("p", title = " ")))
        assertFalse(ok(NotifFilter.Info("own", title = "T")))
        assertFalse(ok(NotifFilter.Info("off", title = "T")))
        assertFalse(ok(NotifFilter.Info("p", ongoing = true, title = "T")))
        assertFalse(ok(NotifFilter.Info("p", foregroundService = true, title = "T")))
        assertFalse(ok(NotifFilter.Info("p", groupSummary = true, title = "T")))
        assertFalse(ok(NotifFilter.Info("p", media = true, title = "T")))
        assertFalse(ok(NotifFilter.Info("p", progress = true, title = "T")))
    }
}
