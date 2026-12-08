package dev.motonav.bridge

import org.junit.Assert.assertEquals
import org.junit.Test

class BlePacketDiagnosticTest {
    @Test
    fun clearDiagnosticCarriesTheTargetAssetAndWireOrdinal() {
        val packet = byteArrayOf(
            0xc2.toByte(), 5,
            7, 0, 0, 0,
            39, 0,
            3, 0, 0, 0
        )

        val row = visualPacketDiagnostic(false, packet)

        assertEquals(5, row["opcode"])
        assertEquals(7L, row["packetVisualSession"])
        assertEquals(39L, row["packetAssetId"])
        assertEquals(3L, row["ordinal"])
    }
}
