package com.rusidian.app

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/** The phone just connected to the paired PC over Bluetooth: sync soon. */
class BtAclReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
        val paired = BtSync.pairedAddress(context) ?: return
        if (device?.address.equals(paired, ignoreCase = true) && BtSync.autoSync(context)) {
            BtSyncJob.runSoon(context)
        }
    }
}
