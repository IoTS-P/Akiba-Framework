package org.iotsplab.akiba.server.routes

import kotlin.test.Test
import kotlin.test.assertEquals

class ProjectNameOrderTest {
    @Test
    fun `program names sort by file name with numbers in numeric order`() {
        val names = listOf(
            "10-uart.bin", "2-can.bin", "1-0.hex.bin", "9-spi.bin",
            "Beta.bin", "alpha.bin",
        )
        val sorted = names.sortedWith { a, b -> naturalNameCompare(a, b) }
        assertEquals(
            listOf("1-0.hex.bin", "2-can.bin", "9-spi.bin", "10-uart.bin", "alpha.bin", "Beta.bin"),
            sorted,
        )
    }
}
