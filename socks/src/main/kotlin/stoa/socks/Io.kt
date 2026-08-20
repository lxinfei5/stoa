package stoa.socks

import java.io.EOFException
import java.io.InputStream

internal fun InputStream.readExact(n: Int): ByteArray {
    val buf = ByteArray(n)
    var off = 0
    while (off < n) {
        val r = read(buf, off, n - off)
        if (r < 0) throw EOFException("stream ended after $off of $n bytes")
        off += r
    }
    return buf
}

internal fun InputStream.readU8(): Int {
    val b = read()
    if (b < 0) throw EOFException("stream ended")
    return b
}

internal fun InputStream.readU16(): Int = (readU8() shl 8) or readU8()
