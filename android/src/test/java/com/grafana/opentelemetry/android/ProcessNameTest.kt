package com.grafana.opentelemetry.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream

class ProcessNameTest {
    @Test
    fun `reads a process name before the null terminator`() {
        assertEquals(
            "com.example.app:worker",
            readProcessName(ByteArrayInputStream("com.example.app:worker\u0000extra".toByteArray())),
        )
    }

    @Test
    fun `rejects empty and truncated process identities`() {
        assertNull(readProcessName(ByteArrayInputStream(byteArrayOf(0))))
        assertNull(readProcessName(ByteArrayInputStream("a".repeat(256).toByteArray())))
    }
}
