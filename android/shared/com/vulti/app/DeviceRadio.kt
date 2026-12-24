// This device's radio for the nearby check (docs/SPEC.md 6.35 "The nearby
// check"): Bluetooth LE. The phone advertises a token and the watch listens
// for it, close by. No UWB yet. In the phone app and the watch app.
package com.vulti.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelUuid
import android.util.Log
import com.vulti.engine.NearRadio
import com.vulti.engine.NearRanging
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DeviceRadio(private val context: Context) : NearRadio {
    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }
    private fun may(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    override fun ranging(): NearRanging? = null

    @SuppressLint("MissingPermission")
    override fun hears(token: ByteArray, ms: Long): Boolean {
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null || !may(Manifest.permission.BLUETOOTH_SCAN)) return false
        val heard = CountDownLatch(1)
        val near = java.util.concurrent.atomic.AtomicBoolean(false)
        val callback = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                Log.i(TAG, "near: token at ${r.rssi} dBm")
                if (r.rssi in NEAREST..20) { near.set(true); heard.countDown() }
            }
            override fun onScanFailed(code: Int) { Log.w(TAG, "near: no scan ($code)"); heard.countDown() }
        }
        return try {
            scanner.startScan(listOf(ScanFilter.Builder().setServiceUuid(service(token)).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
            heard.await(ms, TimeUnit.MILLISECONDS)
            near.get()
        } catch (e: Exception) { Log.w(TAG, "near: ${e::class.java.simpleName}"); false }
        finally { try { scanner.stopScan(callback) } catch (e: Exception) {} }
    }

    @SuppressLint("MissingPermission")
    override fun advertise(token: ByteArray, ms: Long): Boolean {
        val advertiser = adapter?.bluetoothLeAdvertiser
        if (advertiser == null || !may(Manifest.permission.BLUETOOTH_ADVERTISE)) return false
        val ok = java.util.concurrent.atomic.AtomicBoolean(true)
        val failed = CountDownLatch(1)
        val callback = object : AdvertiseCallback() {
            override fun onStartFailure(code: Int) { Log.w(TAG, "near: no advertising ($code)"); ok.set(false); failed.countDown() }
        }
        return try {
            advertiser.startAdvertising(
                AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM).setConnectable(false).build(),
                AdvertiseData.Builder().addServiceUuid(service(token)).setIncludeDeviceName(false).build(), callback)
            failed.await(ms, TimeUnit.MILLISECONDS)
            ok.get()
        } catch (e: Exception) { Log.w(TAG, "near: ${e::class.java.simpleName}"); false }
        finally { try { advertiser.stopAdvertising(callback) } catch (e: Exception) {} }
    }

    private fun service(token: ByteArray): ParcelUuid = ByteBuffer.wrap(token).let { ParcelUuid(UUID(it.long, it.long)) }

    private companion object {
        const val TAG = "Vulti"
        /**
         * About 3 m between a phone in the hand and a watch on the other wrist.
         * Not measured on every model (docs/SPEC.md 6.35): each check logs what it heard.
         */
        const val NEAREST = -65
    }
}
