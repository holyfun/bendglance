package dev.motonav.bridge
import org.junit.Assert.*
import org.junit.Test

class SourceFenceTest {
    @Test fun oldObservationsAndClearsCannotCommitAfterSwitch() {
        val fence = SourceFence("process-a")
        val auto = fence.select("auto"); val mobile = fence.select("mobile")
        var value = "mobile"
        assertFalse(fence.submit(auto) { value = "old auto" })
        assertTrue(fence.submit(mobile) { value = "new mobile" })
        val nextAuto = fence.select("auto")
        assertFalse(fence.submit(mobile) { value = "old clear" })
        assertFalse(fence.submit(auto) { value = "old auto" })
        assertTrue(fence.submit(nextAuto) { value = "new auto" })
        assertEquals("new auto", value)
    }
    @Test fun restartSameSourceAndServiceInstanceAreFenced() {
        val a = SourceFence("a"); val old = a.select("mobile")
        val next = a.select("mobile")
        assertNotEquals(old, next); assertFalse(a.submit(old) { fail() })
        val b = SourceFence("b"); b.select("mobile")
        assertFalse(b.submit(next) { fail() })
        a.invalidate(); assertNull(a.owner); assertFalse(a.submit(next) { fail() })
    }
}
