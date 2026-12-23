package com.roadcapture.app.record

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssMeasurement
import android.location.GnssMeasurementsEvent
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.roadcapture.core.CsvSink
import com.roadcapture.core.fmtFixed
import com.roadcapture.core.fmtFloat
import com.roadcapture.core.fmtInt
import com.roadcapture.core.fmtLong
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class Fix(
    val hasFix: Boolean = false,
    val accuracyM: Double? = null,
    val speedMps: Double? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val altitudeM: Double? = null,
    val elapsedRealtimeNs: Long = 0L,
    val timeMs: Long = 0L,
)

class LocationRecorder(private val context: Context) {
    private val locationManager = context.getSystemService(LocationManager::class.java)
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    val unavailable = ArrayList<String>()
    var providerName: String? = null
        private set

    @Volatile private var gpsSink: CsvSink? = null
    @Volatile private var gnssSink: CsvSink? = null
    @Volatile private var latestFix: Fix = Fix()
    private var updatesStarted = false
    private var gnssRegistered = false

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val fix = Fix(
                hasFix = true,
                accuracyM = if (location.hasAccuracy()) location.accuracy.toDouble() else null,
                speedMps = if (location.hasSpeed()) location.speed.toDouble() else null,
                latitude = location.latitude,
                longitude = location.longitude,
                altitudeM = if (location.hasAltitude()) location.altitude else null,
                elapsedRealtimeNs = location.elapsedRealtimeNanos,
                timeMs = location.time,
            )
            latestFix = fix
            val sink = gpsSink ?: return
            sink.row(
                listOf(
                    fmtLong(fix.elapsedRealtimeNs),
                    fmtLong(fix.timeMs),
                    fmtFixed(fix.latitude, 8),
                    fmtFixed(fix.longitude, 8),
                    fmtFixed(fix.altitudeM, 3),
                    fmtFixed(fix.speedMps, 3),
                    fmtFixed(if (location.hasBearing()) location.bearing.toDouble() else null, 3),
                    fmtFixed(fix.accuracyM, 3),
                    fmtFixed(if (location.hasVerticalAccuracy()) location.verticalAccuracyMeters.toDouble() else null, 3),
                    fmtFixed(if (location.hasSpeedAccuracy()) location.speedAccuracyMetersPerSecond.toDouble() else null, 3),
                    fmtFixed(if (location.hasBearingAccuracy()) location.bearingAccuracyDegrees.toDouble() else null, 3),
                    location.provider ?: providerName ?: "",
                ),
            )
        }
    }

    private val gnssCallback = object : GnssMeasurementsEvent.Callback() {
        override fun onGnssMeasurementsReceived(event: GnssMeasurementsEvent) {
            val sink = gnssSink ?: return
            val clock = event.clock
            val elapsed = if (clock.hasElapsedRealtimeNanos()) clock.elapsedRealtimeNanos else SystemClock.elapsedRealtimeNanos()
            val timeNs = clock.timeNanos
            val fullBias = if (clock.hasFullBiasNanos()) clock.fullBiasNanos.toString() else ""
            val bias = if (clock.hasBiasNanos()) fmtFixed(clock.biasNanos, 3) else ""
            for (measurement in event.measurements) {
                val adrValid =
                    (measurement.accumulatedDeltaRangeState and GnssMeasurement.ADR_STATE_VALID) != 0
                sink.row(
                    listOf(
                        fmtLong(elapsed),
                        fmtLong(timeNs),
                        fullBias,
                        bias,
                        fmtInt(measurement.svid),
                        constellationName(measurement.constellationType),
                        fmtInt(measurement.state),
                        fmtFixed(measurement.cn0DbHz.toDouble(), 2),
                        fmtFixed(measurement.pseudorangeRateMetersPerSecond, 3),
                        fmtLong(measurement.receivedSvTimeNanos),
                        fmtLong(measurement.receivedSvTimeUncertaintyNanos),
                        if (adrValid) fmtFixed(measurement.accumulatedDeltaRangeMeters, 4) else "",
                        if (adrValid) {
                            fmtFixed(measurement.accumulatedDeltaRangeUncertaintyMeters, 4)
                        } else {
                            ""
                        },
                        if (measurement.hasCarrierFrequencyHz()) fmtFixed(measurement.carrierFrequencyHz.toDouble(), 1) else "",
                        fmtInt(measurement.multipathIndicator),
                    ),
                )
            }
        }
    }

    fun latest(): Fix = latestFix

    fun ensureStarted() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            if ("location_permission" !in unavailable) unavailable += "location_permission"
            return
        }
        if (updatesStarted) return
        val provider = chooseProvider()
        if (provider == null) {
            if ("location" !in unavailable) unavailable += "location"
            return
        }
        providerName = provider
        try {
            locationManager.requestLocationUpdates(provider, 0L, 0f, executor, listener)
            updatesStarted = true
        } catch (e: Exception) {
            if ("location" !in unavailable) unavailable += "location"
            providerName = null
        }
    }

    fun setGpsSink(sink: CsvSink?) {
        gpsSink = sink
    }

    fun startGnss(sink: CsvSink?) {
        gnssSink = sink
        if (sink == null || gnssRegistered) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            if ("gnss_raw" !in unavailable) unavailable += "gnss_raw"
            return
        }
        try {
            val ok = locationManager.registerGnssMeasurementsCallback(executor, gnssCallback)
            gnssRegistered = ok
            if (!ok && "gnss_raw" !in unavailable) unavailable += "gnss_raw"
        } catch (_: Exception) {
            if ("gnss_raw" !in unavailable) unavailable += "gnss_raw"
        }
    }

    fun stopRecordingFeeds() {
        gpsSink = null
        gnssSink = null
        if (gnssRegistered) {
            try {
                locationManager.unregisterGnssMeasurementsCallback(gnssCallback)
            } catch (_: Exception) {
            }
            gnssRegistered = false
        }
        drain()
    }

    fun stopAll() {
        stopRecordingFeeds()
        if (updatesStarted) {
            try {
                locationManager.removeUpdates(listener)
            } catch (_: Exception) {
            }
            updatesStarted = false
        }
        drain()
    }

    fun locationEnabled(): Boolean = locationManager.isLocationEnabled

    private fun drain() {
        val latch = CountDownLatch(1)
        executor.execute { latch.countDown() }
        latch.await(2, TimeUnit.SECONDS)
    }

    private fun chooseProvider(): String? {
        val providers = locationManager.allProviders
        if (Build.VERSION.SDK_INT >= 31 && providers.contains(LocationManager.FUSED_PROVIDER)) {
            return LocationManager.FUSED_PROVIDER
        }
        if (providers.contains(LocationManager.GPS_PROVIDER)) return LocationManager.GPS_PROVIDER
        return null
    }

    private fun constellationName(type: Int): String = when (type) {
        GnssStatus.CONSTELLATION_GPS -> "GPS"
        GnssStatus.CONSTELLATION_SBAS -> "SBAS"
        GnssStatus.CONSTELLATION_GLONASS -> "GLONASS"
        GnssStatus.CONSTELLATION_QZSS -> "QZSS"
        GnssStatus.CONSTELLATION_BEIDOU -> "BEIDOU"
        GnssStatus.CONSTELLATION_GALILEO -> "GALILEO"
        GnssStatus.CONSTELLATION_IRNSS -> "IRNSS"
        else -> "UNKNOWN"
    }
}
