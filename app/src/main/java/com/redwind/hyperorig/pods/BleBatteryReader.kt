package com.redwind.hyperorig.pods

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import com.redwind.hyperorig.hook.Log
import com.redwind.hyperorig.utils.miuiStrongToast.MiuiStrongToastUtil
import com.redwind.hyperorig.utils.miuiStrongToast.MiuiStrongToastUtil.cancelPodsNotificationByMiuiBt
import com.redwind.hyperorig.utils.miuiStrongToast.data.BatteryParams
import com.redwind.hyperorig.utils.miuiStrongToast.data.PodParams
import java.util.UUID

/**
 * QCY N60 电量读取器：走 BLE GATT 标准 Battery Service（0x180F / 0x2A19）。
 * 用于替换 RfcommController（原道走 RFCOMM SPP，QCY 走 BLE）。
 * 签名与 RfcommController.connectPod / disconnectedPod 保持一致，可无缝替换。
 */
@SuppressLint("MissingPermission")
object BleBatteryReader {

    private const val TAG = "HyperOriG-BleBattery"
    private val SVC_BATTERY = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
    private val CHR_LEVEL  = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
    private val CCCD       = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private const val POLL_INTERVAL_MS = 30_000L

    private var gatt: BluetoothGatt? = null
    private var mContext: Context? = null
    private lateinit var mDevice: BluetoothDevice
    private val handler = Handler(Looper.getMainLooper())
    private var mShowedConnectedToast = false

    private val pollRunnable = object : Runnable {
        override fun run() {
            readBattery()
            handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    fun connectPod(context: Context, device: BluetoothDevice, prefs: SharedPreferences) {
        close()
        mContext = context
        mDevice = device
        mShowedConnectedToast = false
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
    }

    fun disconnectedPod(context: Context, device: BluetoothDevice) {
        close()
        if (::mDevice.isInitialized) {
            runCatching { cancelPodsNotificationByMiuiBt(context, mDevice) }
                .onFailure { Log.w(TAG, "Notification cleanup failed", it) }
        }
    }

    fun close() {
        handler.removeCallbacks(pollRunnable)
        gatt?.let {
            runCatching { it.disconnect() }
            runCatching { it.close() }
        }
        gatt = null
    }

    private fun readBattery() {
        val g = gatt ?: return
        val ch = g.getService(SVC_BATTERY)?.getCharacteristic(CHR_LEVEL) ?: return
        runCatching { g.readCharacteristic(ch) }
    }

    private fun emit(level: Int) {
        // QCY N60 通常只报单电量，这里左右耳同值；若分报左右/仓，改成分别读对应特征值。
        val pod = PodParams(battery = level, isConnected = true)
        val params = BatteryParams(left = pod, right = pod, case = null)
        val ctx = mContext ?: return
        if (!mShowedConnectedToast) {
            MiuiStrongToastUtil.showPodsBatteryToastByMiuiBt(ctx, params)
            mShowedConnectedToast = true
        }
        MiuiStrongToastUtil.showPodsNotificationByMiuiBt(ctx, params, mDevice)
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                runCatching { g.discoverServices() }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val ch = g.getService(SVC_BATTERY)?.getCharacteristic(CHR_LEVEL) ?: return
            if (ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) {
                runCatching {
                    g.setCharacteristicNotification(ch, true)
                    val descriptor = ch.getDescriptor(CCCD)
                    if (descriptor != null) {
                        descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                        g.writeDescriptor(descriptor)
                    }
                }
            }
            runCatching { g.readCharacteristic(ch) }
            handler.removeCallbacks(pollRunnable)
            handler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
        }

        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && ch.uuid == CHR_LEVEL) {
                emit(ch.getIntValue(BluetoothGattCharacteristic.FORMAT_UINT8, 0))
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            if (ch.uuid == CHR_LEVEL) {
                emit(ch.getIntValue(BluetoothGattCharacteristic.FORMAT_UINT8, 0))
            }
        }
    }
}
