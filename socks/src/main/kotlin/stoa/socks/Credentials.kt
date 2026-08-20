package stoa.socks

import java.security.MessageDigest

/** RFC 1929 username/password pair. Comparison is constant-time. */
class Credentials(username: String, password: String) {
    private val user = username.toByteArray(Charsets.UTF_8)
    private val pass = password.toByteArray(Charsets.UTF_8)

    init {
        require(user.size in 1..255) { "username must be 1..255 UTF-8 bytes" }
        require(pass.size in 1..255) { "password must be 1..255 UTF-8 bytes" }
    }

    fun matches(username: ByteArray, password: ByteArray): Boolean {
        val userOk = MessageDigest.isEqual(user, username)
        val passOk = MessageDigest.isEqual(pass, password)
        return userOk && passOk
    }
}
