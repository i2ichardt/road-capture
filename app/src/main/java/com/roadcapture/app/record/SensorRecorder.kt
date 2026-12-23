package com.roadcapture.app.record

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import com.roadcapture.core.CsvSink
import com.roadcapture.core.GapCounter
import com.roadcapture.core.fmtFloat
import com.roadcapture.core.fmtLong
import com.roadcapture.core.sensorPeriodUs
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SensorRecorder(context: Context) : SensorEventListener {
    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val thread = HandlerThread("roadcapture-sensors").apply { start() }
    private val handler = Handler(thread.looper)

    private var imu: CsvSink? = null
    private var baro: CsvSink? = null
    private var mag: CsvSink? = null
    val descriptions = ArrayList<Map<String, Any?>>()
    val unavailable = ArrayList<String>()
    private var accelCounter = GapCounter(100_000_000L)

    fun start(imuSink: CsvSink, baroSink: CsvSink, magSink: CsvSink) {
        imu = imuSink
        baro = baroSink
        mag = magSink
        descriptions.clear()
        unavailable.clear()
        accelCounter = GapCounter(100_000_000L)
        register(Sensor.TYPE_ACCELEROMETER, "accelerometer", 200.0)
        register(Sensor.TYPE_GYROSCOPE, "gyroscope", 200.0)
        register(Sensor.TYPE_GYROSCOPE_UNCALIBRATED, "gyroscope_uncalibrated", 200.0)
        register(Sensor.TYPE_GRAVITY, "gravity", 200.0)
        register(Sensor.TYPE_ROTATION_VECTOR, "rotation_vector", 200.0)
        register(Sensor.TYPE_PRESSURE, "barometer", 50.0)
        register(Sensor.TYPE_MAGNETIC_FIELD, "magnetometer", 100.0)
    }

    fun stopAndDrain() {
        sensorManager.unregisterListener(this)
        val latch = CountDownLatch(1)
        handler.post { latch.countDown() }
        latch.await(2, TimeUnit.SECONDS)
        imu = null
        baro = null
        mag = null
    }

    private fun register(type: Int, name: String, targetHz: Double) {
        val sensor = sensorManager.getDefaultSensor(type)
        if (sensor == null) {
            unavailable += name
            return
        }
        val periodUs = sensorPeriodUs(sensor.minDelay, targetHz)
        val ok = sensorManager.registerListener(this, sensor, periodUs, 0, handler)
        if (!ok) {
            unavailable += name
            return
        }
        descriptions += linkedMapOf(
            "name" to name,
            "vendor" to sensor.vendor,
            "model" to sensor.name,
            "androidType" to type,
            "requestedPeriodUs" to periodUs,
            "minDelayUs" to sensor.minDelay,
            "maxDelayUs" to sensor.maxDelay,
            "resolution" to sensor.resolution.toString().toDouble(),
            "maxRange" to sensor.maximumRange.toString().toDouble(),
            "targetHz" to targetHz,
        )
    }

    override fun onSensorChanged(event: SensorEvent) {
        val t = event.timestamp
        val values = event.values
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                accelCounter.add(t)
                imu?.row(row(t, "accel", values, 0, 1, 2, null, null, null, null))
            }
            Sensor.TYPE_GYROSCOPE -> imu?.row(row(t, "gyro", values, 0, 1, 2, null, null, null, null))
            Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> imu?.row(
                row(t, "gyro_uncal", values, 0, 1, 2, null, 3, 4, 5),
            )
            Sensor.TYPE_GRAVITY -> imu?.row(row(t, "gravity", values, 0, 1, 2, null, null, null, null))
            Sensor.TYPE_ROTATION_VECTOR -> {
                val w = if (values.size > 3) 3 else null
                imu?.row(row(t, "rotation_vector", values, 0, 1, 2, w, null, null, null))
            }
            Sensor.TYPE_PRESSURE -> baro?.row(listOf(fmtLong(t), fmtFloat(values.getOrNull(0))))
            Sensor.TYPE_MAGNETIC_FIELD -> mag?.row(
                listOf(
                    fmtLong(t),
                    fmtFloat(values.getOrNull(0)),
                    fmtFloat(values.getOrNull(1)),
                    fmtFloat(values.getOrNull(2)),
                ),
            )
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    fun accelCounter(): GapCounter = accelCounter

    private fun row(
        t: Long,
        name: String,
        values: FloatArray,
        x: Int,
        y: Int,
        z: Int,
        w: Int?,
        bx: Int?,
        by: Int?,
        bz: Int?,
    ): List<String> = listOf(
        fmtLong(t),
        name,
        fmtFloat(values.getOrNull(x)),
        fmtFloat(values.getOrNull(y)),
        fmtFloat(values.getOrNull(z)),
        fmtFloat(w?.let { values.getOrNull(it) }),
        fmtFloat(bx?.let { values.getOrNull(it) }),
        fmtFloat(by?.let { values.getOrNull(it) }),
        fmtFloat(bz?.let { values.getOrNull(it) }),
    )
}
