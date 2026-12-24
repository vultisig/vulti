// Whether the watch is on the wrist: it signs nowhere else (docs/SPEC.md 6.35).
package com.vulti.watch

import android.content.Context
import android.content.pm.ApplicationInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager

class Wrist(context: Context, private val changed: () -> Unit) : SensorEventListener {
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val sensor = sensors.getDefaultSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT)
    /** A debug build on an emulator has no such sensor: taken as worn. */
    private val pretend = sensor == null && context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    /** This watch can tell. */
    val known get() = sensor != null || pretend
    @Volatile private var on = false
    /** False until the sensor says so. */
    val worn get() = pretend || on

    fun start() { sensor?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST) } }
    fun stop() { sensors.unregisterListener(this); on = false }

    override fun onSensorChanged(e: SensorEvent) {
        val now = e.values.firstOrNull() == 1f
        if (now != on) { on = now; changed() }
    }
    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}
}
