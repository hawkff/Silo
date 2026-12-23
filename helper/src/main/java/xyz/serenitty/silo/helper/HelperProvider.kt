package xyz.serenitty.silo.helper

import android.Manifest.permission.WRITE_SECURE_SETTINGS
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.UUID
import java.util.stream.IntStream
import javax.crypto.AEADBadTagException

/**
 * Changes Android's per-app firewall through the phone's own wireless debugging, because Silo itself has no internet
 * permission. Silo calls [PAIR] once with the code that Android shows, and [APPLY] for each change and after each
 * restart. The result holds [ERROR] if that failed: [WRONG_CODE], [NOT_PAIRED], [DEBUGGING_OFF] or a message.
 */
class HelperProvider : ContentProvider() {
    @Synchronized
    override fun call(method: String, argument: String?, extras: Bundle?): Bundle {
        if (callingPackage != SILO) throw SecurityException("Caller is not Silo")
        val result = Bundle()
        try {
            when (method) {
                PAIR -> pair(argument.orEmpty())
                APPLY -> result.putIntArray(BLOCK, apply(extras?.getIntArray(BLOCK) ?: IntArray(0), extras?.getIntArray(ALLOW) ?: IntArray(0)))
                else -> throw IllegalArgumentException(method)
            }
        } catch (e: Exception) {
            Log.w("SiloHelper", "$method failed", e)
            result.putString(ERROR, when (e) {
                is WrongCodeException -> WRONG_CODE
                is NotPairedException -> NOT_PAIRED
                is DebuggingOffException -> DEBUGGING_OFF
                else -> e.toString()
            })
        }
        return result
    }

    private fun pair(code: String) {
        val (key, certificate) = identity()
        onDebuggingPort(10_000) { port ->
            try {
                adbPair(LOOPBACK, port, code.toByteArray(), key, certificate)
            } catch (e: AEADBadTagException) {
                throw WrongCodeException(e)
            }
        }
    }

    /** Blocks and allows these UIDs, and returns the ones that Android then blocks. */
    private fun apply(block: IntArray, allow: IntArray): IntArray {
        val context = requireContext()
        val (key, certificate) = identity()
        var ran = false
        fun attempt(timeoutMillis: Long) = onDebuggingPort(timeoutMillis) { port ->
            AdbConnection(LOOPBACK, port, key, certificate).use {
                it.connect(3_000)
                ran = true
                run(it, block, allow)
            }
        }
        // Also if Android ended the helper last time before it could turn debugging off again.
        val marker = File(context.noBackupFilesDir, "debugging_on")
        var turnedOn = marker.exists()
        try {
            if (context.checkSelfPermission(WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) return attempt(10_000)
            try {
                // Some phones tell apps that debugging is off when it's on, so this tries instead of asking.
                return attempt(0)
            } catch (e: CommandFailedException) {
                throw e
            } catch (e: Exception) {
                // Debugging is on, and stays on, if Android itself refused the key.
                if (e is NotPairedException && isDebuggingOn()) throw e
                marker.createNewFile()
                turnedOn = true
                Settings.Global.putInt(context.contentResolver, ADB_WIFI, 1)
                return attempt(10_000)
            }
        } catch (e: CommandFailedException) {
            throw e
        } catch (e: Exception) {
            // The other errors tell Silo that no rule has changed.
            throw if (ran) IOException("The shell user didn't answer", e) else e
        } finally {
            if (turnedOn && Settings.Global.putInt(context.contentResolver, ADB_WIFI, 0)) marker.delete()
        }
    }

    /**
     * Runs the command as the shell user. Another app could listen on a port in that range and claim success, so the
     * answer comes through a setting that apps can't write.
     */
    private fun run(connection: AdbConnection, block: IntArray, allow: IntArray): IntArray {
        val context = requireContext()
        val token = UUID.randomUUID().toString()
        connection.shell("pm grant --user ${Process.myUid() / PER_USER_RANGE} ${context.packageName} $WRITE_SECURE_SETTINGS; " +
            "R=\$(CLASSPATH=${context.packageCodePath} app_process /system/bin ${FirewallCommand::class.java.name} " +
            "block=${block.joinToString(",")} allow=${allow.joinToString(",")} 2>&1 | tail -n 1); " +
            "settings put global $ANSWER \"$token \$R\"", 20_000)
        val answer = Settings.Global.getString(context.contentResolver, ANSWER).orEmpty()
        if (!answer.startsWith("$token ")) throw IOException("No answer")
        // The token is new each time, so an answer that stays does no harm.
        runCatching { Settings.Global.putString(context.contentResolver, ANSWER, null) }
        val blocked = answer.substringAfter(' ')
        if (!blocked.startsWith(FirewallCommand.BLOCKED)) throw CommandFailedException(blocked.takeLast(500))
        return blocked.substringAfter('=').split(',').mapNotNull { it.trim().toIntOrNull() }.toIntArray()
    }

    /**
     * Returns the result of [use] for the first port in use on this phone where it succeeds, or gives up after
     * [timeoutMillis] and at least one try. Android picks a random port for wireless debugging and for pairing, and after
     * a change it can announce the old one for minutes.
     */
    private fun <T> onDebuggingPort(timeoutMillis: Long, use: (port: Int) -> T): T {
        val end = SystemClock.elapsedRealtime() + timeoutMillis
        while (true) {
            var last: Exception? = null
            // Counts only once every port has failed, since another app can listen on one and refuse.
            var refused: Exception? = null
            // Linux's default range for ports that a program doesn't choose.
            for (port in IntStream.rangeClosed(32768, 60999).parallel().filter(::isTaken).toArray()) {
                try {
                    return use(port)
                } catch (e: CommandFailedException) {
                    throw e
                } catch (e: WrongCodeException) {
                    refused = e
                } catch (e: NotPairedException) {
                    refused = e
                } catch (e: Exception) {
                    last = e
                }
            }
            // No second round: Android 17's debugging service can crash if it has to refuse a key again and again.
            refused?.let { throw it }
            if (SystemClock.elapsedRealtime() >= end) throw DebuggingOffException(last)
            Thread.sleep(300)
        }
    }

    // False on a phone that hides it from apps.
    private fun isDebuggingOn() = runCatching { Settings.Global.getInt(requireContext().contentResolver, ADB_WIFI, 0) }.getOrDefault(0) == 1

    // Doesn't connect, because other apps' ports are here too.
    private fun isTaken(port: Int) = try {
        ServerSocket(port, 1, InetAddress.getByName(LOOPBACK)).close()
        false
    } catch (_: IOException) {
        true
    }

    private class WrongCodeException(cause: Exception) : Exception("Wrong code", cause)

    private class CommandFailedException(message: String) : Exception(message)

    private class DebuggingOffException(cause: Exception?) : Exception("Wireless debugging didn't answer", cause)

    /** The key that Android trusts after pairing. */
    private fun identity(): Pair<PrivateKey, X509Certificate> {
        val directory = requireContext().noBackupFilesDir
        val key = File(directory, "key")
        val certificate = File(directory, "certificate")
        if (!certificate.exists()) {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            key.writeBytes(pair.private.encoded)
            // Written last and moved into place, so that a certificate always has its key.
            val part = File(directory, "certificate.part")
            part.writeBytes(selfSignedCertificate(pair.private, pair.public.encoded).encoded)
            if (!part.renameTo(certificate)) throw IOException("Couldn't save the key")
        }
        return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(key.readBytes())) to
            certificate.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate }
    }

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, arguments: Array<String>?, order: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, arguments: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, arguments: Array<String>?) = 0

    private companion object {
        const val SILO = "xyz.serenitty.silo"
        const val PAIR = "pair"
        const val APPLY = "apply"
        const val BLOCK = "block"
        const val ALLOW = "allow"
        const val ERROR = "error"
        const val WRONG_CODE = "wrong_code"
        const val NOT_PAIRED = "not_paired"
        const val DEBUGGING_OFF = "debugging_off"
        const val LOOPBACK = "127.0.0.1"
        const val ADB_WIFI = "adb_wifi_enabled"
        const val ANSWER = "silo_firewall_answer"
        const val PER_USER_RANGE = 100_000
    }
}
