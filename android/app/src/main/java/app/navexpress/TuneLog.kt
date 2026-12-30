package app.navexpress

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** A tuning log being recorded: when, how many rows, the last mark set. */
data class TuneRecording(val startedMs: Long, val file: File, val rows: Long = 0, val mark: Int = 0)

/** Mean MAP of the steady samples in one cell of the throttle test (rpm point x throttle band). */
data class MapCell(val n: Int = 0, val sumKpa: Double = 0.0) {
    val meanKpa: Double? get() = if (n > 0) sumKpa / n else null
    /** Seconds of steady data (10 rows a second). */
    val seconds: Double get() = n / 10.0
}

/**
 * Engine tuning log: every telemetry packet from the board (10 a second) as one CSV row, with the phone's
 * clock, GPS and, where the phone has one, its own barometer. Meant for afinação: MAP vs throttle at fixed
 * rpm, ambient pressure, injection, O2, trims, advance, temperatures. Files stay in the app until deleted
 * and are shared from Diagnóstico → Afinação.
 *
 * While recording it also fills the throttle test: at [RPM_POINTS] (± [RPM_TOL]) it averages MAP with the
 * throttle near half ([THR_HALF]) and fully open ([THR_FULL]), counting only samples that stayed in the same
 * cell for half a second (no blips, no shifts). Little MAP difference between the two = the throttle body
 * is not what limits the engine at that rpm.
 */
object TuneLog {
    val RPM_POINTS = listOf(4000, 6000, 8500)
    const val RPM_TOL = 300
    /** Throttle reading bands, in % as the ECU reports it (closed ≈ 12.5, fully open ≈ 80 on this bike). */
    val THR_HALF = 40.0..50.0
    val THR_FULL = 75.0..101.0
    /** Rows a sample must stay in one cell before it counts (0.5 s). */
    private const val STEADY_ROWS = 5
    /** MAP difference (kPa) up to which the throttle is "not limiting". */
    const val LIMIT_KPA = 3.0

    private val _state = MutableStateFlow<TuneRecording?>(null)
    val state: StateFlow<TuneRecording?> = _state.asStateFlow()
    /** [rpm point index][0 = half, 1 = full]. */
    private val _cells = MutableStateFlow(List(RPM_POINTS.size) { List(2) { MapCell() } })
    val cells: StateFlow<List<List<MapCell>>> = _cells.asStateFlow()
    private val _files = MutableStateFlow<List<File>>(emptyList())
    val files: StateFlow<List<File>> = _files.asStateFlow()

    private var writer: BufferedWriter? = null
    private var lastFlush = 0L
    private var pendingMark = 0
    private var cellKey = -1
    private var cellRun = 0
    private var phoneHpa: Double? = null
    private var sensors: SensorManager? = null
    private val pressure = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) { phoneHpa = e.values.firstOrNull()?.toDouble() }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    const val HEADER = "time_utc,t_s,seq,board_ms,rpm,thr_pct,map_kpa,baro_kpa,map_baro_pct,iat_c,cht_c," +
        "can_temp_raw,o2_v,o2b_v,stft_pct,ltft_pct,spark_deg,inj,inj_wraps,flow_lph,fuel_cut,can_status," +
        "gear,speed_kmh,gps_kmh,lat,lon,gps_alt_m,gps_acc_m,phone_hpa,battery_v,mark"

    private fun dir(ctx: Context) = File(ctx.filesDir, "tunelog").apply { mkdirs() }

    fun refresh(ctx: Context) {
        _files.value = dir(ctx.applicationContext).listFiles { f -> f.name.endsWith(".csv") }
            ?.sortedByDescending { it.name } ?: emptyList()
    }

    @Synchronized
    fun start(ctx: Context) {
        val c = ctx.applicationContext
        if (_state.value != null) return
        val now = System.currentTimeMillis()
        val name = "navexpress-afinacao-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now)) + ".csv"
        val f = File(dir(c), name)
        val w = runCatching { f.bufferedWriter() }.getOrNull() ?: return
        w.write(HEADER); w.newLine()
        writer = w
        lastFlush = now
        pendingMark = 0
        cellKey = -1; cellRun = 0
        _cells.value = List(RPM_POINTS.size) { List(2) { MapCell() } }
        _state.value = TuneRecording(now, f)
        phoneHpa = null
        sensors = c.getSystemService(SensorManager::class.java)?.also { sm ->
            sm.getDefaultSensor(Sensor.TYPE_PRESSURE)?.let { sm.registerListener(pressure, it, SensorManager.SENSOR_DELAY_NORMAL) }
        }
        MotaService.start(c)
        refresh(c)
    }

    @Synchronized
    fun stop(ctx: Context) {
        val c = ctx.applicationContext
        _state.value ?: return
        runCatching { writer?.flush(); writer?.close() }
        writer = null
        sensors?.unregisterListener(pressure)
        sensors = null
        _state.value = null
        refresh(c)
    }

    /** Numbers the next row, so a moment of the ride can be found in the file ("now 45 %", "now open"). */
    @Synchronized
    fun mark() {
        val s = _state.value ?: return
        pendingMark = s.mark + 1
        _state.value = s.copy(mark = pendingMark)
    }

    fun delete(ctx: Context, f: File) {
        if (_state.value?.file == f) return
        f.delete()
        refresh(ctx)
    }

    private val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

    @Synchronized
    fun onTelemetry(t: Telemetry) {
        val s = _state.value ?: return
        val w = writer ?: return
        val now = System.currentTimeMillis()
        val g = Link.gps.value
        fun n(v: Double?, d: Int) = if (v == null) "" else String.format(Locale.US, "%.${d}f", v)
        fun i(v: Int?) = v?.toString() ?: ""
        val ratio = if (t.mapKpa != null && t.baroKpa != null && t.baroKpa > 0) t.mapKpa / t.baroKpa * 100 else null
        val row = listOf(
            iso.format(Date(now)), n((now - s.startedMs) / 1000.0, 2), t.seq.toString(), t.boardMs?.toString() ?: "",
            t.rpm.toString(), n(t.throttlePct, 1), n(t.mapKpa, 0), n(t.baroKpa, 0), n(ratio, 1), n(t.iatC, 0), n(t.chtC, 0),
            i(t.canTempRaw), n(t.o2V, 3), n(t.o2bV, 3), n(t.stftPct, 1), n(t.ltftPct, 1), n(t.sparkDeg, 1),
            if (t.engineFresh) n(t.inj, 4) else "", i(t.injWraps), n(t.flowLph, 2), if (t.fuelCut) "1" else "0",
            t.canStatus?.let { String.format(Locale.US, "0x%02X", it) } ?: "",
            if (t.gear > 0) t.gear.toString() else "", n(t.fuelSpeed, 1), n(g.speedKmh, 1),
            n(g.lat, 7), n(g.lon, 7), n(g.altM, 1), n(g.hAccM, 0), n(phoneHpa, 1), n(t.batteryV, 2),
            if (pendingMark > 0) pendingMark.toString() else "",
        ).joinToString(",")
        pendingMark = 0
        runCatching {
            w.write(row); w.newLine()
            if (now - lastFlush >= 1000) { w.flush(); lastFlush = now }
        }
        _state.value = s.copy(rows = s.rows + 1)
        addToTest(t)
    }

    private fun addToTest(t: Telemetry) {
        val map = t.mapKpa
        val thr = t.throttlePct
        val p = RPM_POINTS.indexOfFirst { kotlin.math.abs(t.rpm - it) <= RPM_TOL }
        val band = when {
            thr == null -> -1
            thr in THR_HALF -> 0
            thr in THR_FULL -> 1
            else -> -1
        }
        if (map == null || p < 0 || band < 0 || t.fuelCut) { cellKey = -1; cellRun = 0; return }
        val key = p * 2 + band
        if (key != cellKey) { cellKey = key; cellRun = 0 }
        cellRun++
        if (cellRun < STEADY_ROWS) return
        _cells.value = _cells.value.mapIndexed { pi, row ->
            if (pi != p) row else row.mapIndexed { bi, c -> if (bi != band) c else MapCell(c.n + 1, c.sumKpa + map) }
        }
    }

    /** MAP with the throttle fully open minus at half, at rpm point [p]; null until both have data. */
    fun difference(cells: List<List<MapCell>>, p: Int): Double? {
        val half = cells.getOrNull(p)?.getOrNull(0)?.meanKpa ?: return null
        val full = cells[p].getOrNull(1)?.meanKpa ?: return null
        return full - half
    }
}
