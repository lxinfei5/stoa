package stoa.socks

import java.io.ByteArrayInputStream
import java.io.EOFException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class CredentialsAndIoTest {

    @Test
    fun `credentials match exact utf8 bytes only`() {
        val credentials = Credentials("user", "pässword")
        assertTrue(credentials.matches("user".toByteArray(), "pässword".toByteArray()))
        assertFalse(credentials.matches("user".toByteArray(), "password".toByteArray()))
        assertFalse(credentials.matches("uses".toByteArray(), "pässword".toByteArray()))
        assertFalse(credentials.matches(ByteArray(0), ByteArray(0)))
    }

    @Test
    fun `credentials enforce rfc1929 length bounds`() {
        assertFailsWith<IllegalArgumentException> { Credentials("", "p") }
        assertFailsWith<IllegalArgumentException> { Credentials("u", "") }
        assertFailsWith<IllegalArgumentException> { Credentials("x".repeat(256), "p") }
    }

    @Test
    fun `readExact returns exact bytes and fails on truncation`() {
        val stream = ByteArrayInputStream(bytes(1, 2, 3))
        assertContentEquals(bytes(1, 2), stream.readExact(2))
        assertFailsWith<EOFException> { stream.readExact(2) }
    }

    @Test
    fun `readU16 is big-endian`() {
        assertEquals(443, ByteArrayInputStream(bytes(0x01, 0xBB)).readU16())
        assertEquals(65535, ByteArrayInputStream(bytes(0xFF, 0xFF)).readU16())
    }

    @Test
    fun `readU8 fails on eof`() {
        assertFailsWith<EOFException> { ByteArrayInputStream(ByteArray(0)).readU8() }
    }
}
