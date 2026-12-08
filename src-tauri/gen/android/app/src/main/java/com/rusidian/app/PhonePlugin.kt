package com.rusidian.app

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSArray
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin

@InvokeArg
class SetAppsArgs {
    var packages: Array<String> = arrayOf()
}

/** The phone settings behind Rusidian's 휴대폰 알림 dialog, for the Rust side. */
@TauriPlugin
class PhonePlugin(private val activity: Activity) : Plugin(activity) {
    /** Words in an app's name that suggest a bank, card or pay app. */
    private val moneyWords = listOf(
        "은행", "뱅크", "뱅킹", "카드", "페이", "토스", "pay", "bank", "card", "sol", "won", "증권", "머니",
    )

    private fun hasAccess(): Boolean {
        val flat = Settings.Secure.getString(activity.contentResolver, "enabled_notification_listeners") ?: return false
        val me = ComponentName(activity, FinanceNotificationListener::class.java)
        return flat.split(":").any { ComponentName.unflattenFromString(it) == me }
    }

    @Command
    fun status(invoke: Invoke) {
        val ret = JSObject()
        ret.put("access", hasAccess())
        ret.put("file", PhoneInbox.file(activity).absolutePath)
        ret.put("packages", JSArray(PhoneInbox.packages(activity).sorted()))
        invoke.resolve(ret)
    }

    /** Apps with a launcher icon, money-looking ones and picked ones first. */
    @Command
    fun apps(invoke: Invoke) {
        val pm = activity.packageManager
        val picked = PhoneInbox.packages(activity)
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val list = pm.queryIntentActivities(launcher, 0)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .filter { it.first != activity.packageName }
            .distinctBy { it.first }
            .map { (pkg, label) ->
                val lower = label.lowercase()
                Triple(pkg, label, moneyWords.any { lower.contains(it) })
            }
            .sortedWith(compareBy({ it.first !in picked }, { !it.third }, { it.second }))
        val arr = JSArray()
        for ((pkg, label, money) in list) {
            val o = JSObject()
            o.put("package", pkg)
            o.put("label", label)
            o.put("picked", pkg in picked)
            o.put("suggested", money)
            arr.put(o)
        }
        val ret = JSObject()
        ret.put("apps", arr)
        invoke.resolve(ret)
    }

    @Command
    fun setApps(invoke: Invoke) {
        val args = invoke.parseArgs(SetAppsArgs::class.java)
        PhoneInbox.setPackages(activity, args.packages.toList())
        invoke.resolve()
    }

    /** Open the system screen where notification access is granted. */
    @Command
    fun openAccess(invoke: Invoke) {
        activity.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        invoke.resolve()
    }
}
