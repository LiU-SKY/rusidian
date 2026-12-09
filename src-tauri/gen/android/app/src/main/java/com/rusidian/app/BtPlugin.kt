package com.rusidian.app

import android.app.Activity
import android.os.Build
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin

@InvokeArg
class BtPairArgs {
    var address: String = ""
    var code: String = ""
}

@InvokeArg
class BtAutoArgs {
    var on: Boolean = true
}

/** The 블루투스 동기화 dialog's requests on the phone (see `bt_sync.rs`). */
@TauriPlugin
class BtPlugin(private val activity: Activity) : Plugin(activity) {
    private fun toJs(o: org.json.JSONObject): JSObject = JSObject(o.toString())

    /** Bluetooth work blocks: run it off the main thread. */
    private fun background(invoke: Invoke, work: () -> JSObject) {
        Thread {
            try {
                invoke.resolve(work())
            } catch (e: BtSync.Failure) {
                invoke.reject(e.message ?: "동기화하지 못했습니다.")
            } catch (e: Exception) {
                invoke.reject(e.message ?: e.toString())
            }
        }.start()
    }

    @Command
    fun status(invoke: Invoke) {
        invoke.resolve(toJs(BtSync.status(activity)))
    }

    @Command
    fun devices(invoke: Invoke) {
        val ret = JSObject()
        ret.put("devices", BtSync.devices(activity))
        invoke.resolve(ret)
    }

    /** Ask for the Bluetooth permission (Android 12+); the dialog checks status again. */
    @Command
    fun permission(invoke: Invoke) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !BtSync.hasPermission(activity)) {
            activity.requestPermissions(arrayOf(android.Manifest.permission.BLUETOOTH_CONNECT), 7303)
        }
        invoke.resolve()
    }

    @Command
    fun pair(invoke: Invoke) {
        val args = invoke.parseArgs(BtPairArgs::class.java)
        background(invoke) { toJs(BtSync.pair(activity.applicationContext, args.address, args.code)) }
    }

    @Command
    fun sync(invoke: Invoke) {
        background(invoke) { toJs(BtSync.sync(activity.applicationContext)) }
    }

    @Command
    fun unpair(invoke: Invoke) {
        BtSync.unpair(activity)
        invoke.resolve()
    }

    @Command
    fun setAuto(invoke: Invoke) {
        val args = invoke.parseArgs(BtAutoArgs::class.java)
        BtSync.setAuto(activity, args.on)
        invoke.resolve()
    }
}
