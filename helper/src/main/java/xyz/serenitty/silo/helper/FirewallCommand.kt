package xyz.serenitty.silo.helper

import android.annotation.SuppressLint
import android.os.Build
import android.os.IBinder
import java.lang.reflect.InvocationTargetException

/**
 * Runs as the shell user, which may change Android's per-app firewall:
 * `CLASSPATH=<this APK> app_process /system/bin xyz.serenitty.silo.helper.FirewallCommand block=UID,UID allow=UID`.
 * Android keeps the rules until it restarts, so nothing has to stay running. After ShizuWall's daemon.
 */
// Android limits private APIs only in processes that it starts as apps, and app_process starts this one.
@SuppressLint("PrivateApi")
object FirewallCommand {
    const val BLOCKED = "blocked="

    // ConnectivityManager.FIREWALL_CHAIN_OEM_DENY_3, FIREWALL_RULE_DENY and FIREWALL_RULE_DEFAULT.
    private const val CHAIN = 9
    private const val DENY = 2
    private const val DEFAULT = 0

    private val connectivity: Any by lazy {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "connectivity")
        Class.forName("android.net.IConnectivityManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!
    }

    private fun call(method: String, vararg arguments: Any): Any? = try {
        connectivity.javaClass.getMethod(method, *arguments.map { it.javaClass.kotlin.javaPrimitiveType }.toTypedArray())
            .invoke(connectivity, *arguments)
    } catch (e: InvocationTargetException) {
        throw e.targetException
    }

    @JvmStatic
    fun main(arguments: Array<String>) = try {
        println(BLOCKED + change(arguments).joinToString(","))
    } catch (e: Exception) {
        // Android's own handler would end this process without a message.
        println(e)
    }

    private fun change(arguments: Array<String>): List<Int> {
        fun uids(name: String) = arguments.first { it.startsWith("$name=") }.substringAfter('=').split(',')
            .filter { it.isNotEmpty() }.map { it.toInt() }
        for (uid in uids("allow")) {
            // Android throws if there is no rule to remove.
            call("setUidFirewallRule", CHAIN, uid, DENY)
            call("setUidFirewallRule", CHAIN, uid, DEFAULT)
        }
        val block = uids("block")
        for (uid in block) call("setUidFirewallRule", CHAIN, uid, DENY)
        // Never turned off: another firewall can use the same chain, and without rules it blocks nothing.
        if (block.isNotEmpty()) call("setFirewallChainEnabled", CHAIN, true)
        // Android 13 can't report rules, but it throws if it can't set one.
        return if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) block else block.filter {
            call("getFirewallChainEnabled", CHAIN) == true && call("getUidFirewallRule", CHAIN, it) == DENY
        }
    }
}
