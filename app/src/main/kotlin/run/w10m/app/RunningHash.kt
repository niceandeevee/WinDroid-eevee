package run.w10m.app

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest

/**
 * The SHA-256 of a file that is written from its start to its end, taken while it is written: a downloaded image of some 650 MB
 * need not be read once more to be checked. Whatever this has not seen (a download that goes on after the app was gone) is read
 * from the file at the end. Not for several threads.
 */
class RunningHash {
    private val hash = MessageDigest.getInstance("SHA-256")

    /** So many bytes from the start of the file are in [hash]. */
    private var seen = 0L

    /** [n] bytes of [bytes] were written at [at]. */
    fun wrote(at: Long, bytes: ByteArray, n: Int) {
        if (at == 0L) forget()
        if (at != seen) return // there is a gap: from there on the file is read at the end
        hash.update(bytes, 0, n)
        seen += n
    }

    fun forget() {
        hash.reset()
        seen = 0L
    }

    /** Of the whole [file], in hex. Afterwards this has seen nothing. */
    fun of(file: File, cancelled: () -> Boolean): String {
        if (file.length() < seen) forget() // not what was written
        try {
            FileInputStream(file).use { input ->
                input.channel.position(seen)
                val bytes = ByteArray(1 shl 18)
                while (true) {
                    if (cancelled()) throw IOException("cancelled")
                    val n = input.read(bytes)
                    if (n < 0) break
                    hash.update(bytes, 0, n)
                }
            }
            return hash.digest().joinToString("") { "%02x".format(it) }
        } finally {
            forget()
        }
    }
}
