package com.arbdevai.devmcp.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** Satu sampel throughput + koneksi (tiap 5 detik saat server jalan). */
data class StatsSample(
    val timeMs: Long,
    val downBps: Long,
    val upBps: Long,
    val connections: Int,
)

/** Agregat satu jam kalender, untuk rentang 6j/12j/24j + statistik. */
data class HourAgg(
    val hourEpoch: Long,
    var downBytes: Long = 0,
    var upBytes: Long = 0,
    var peakDownBps: Long = 0,
    var peakUpBps: Long = 0,
    var calls: Int = 0,
    var errors: Int = 0,
)

/** Satu transfer biner selesai (chunk sefile digabung 60 detik). */
data class TransferRecord(
    val name: String,
    val download: Boolean,
    var bytes: Long,
    var durationMs: Long,
    var timeMs: Long,
) {
    val speedBps: Long
        get() = if (durationMs > 0) bytes * 1000 / durationMs else 0
}

data class StatsSnapshot(
    val samples: List<StatsSample> = emptyList(),
    val hours: Map<Long, HourAgg> = emptyMap(),
    val toolCountsToday: Map<String, Int> = emptyMap(),
    val transfers: List<TransferRecord> = emptyList(),
    val uptimeTodayMs: Long = 0,
    val peakDownTodayBps: Long = 0,
    val peakUpTodayBps: Long = 0,
    val totalDownToday: Long = 0,
    val totalUpToday: Long = 0,
)

/**
 * Statistik dashboard v0.7.0: sampel throughput/koneksi tiap 5 detik
 * saat server jalan, agregat per jam + perintah per jam + transfer
 * terakhir disimpan persisten ringan (JSON kecil di SharedPreferences,
 * dipangkas 48 jam). Tidak ada polling saat server berhenti.
 */
object StatsStore {
    private const val PREFS = "devmcp_stats"
    private const val KEY_JSON = "stats_json"
    private const val SAMPLE_MS = 5_000L
    private const val MAX_SAMPLES = 720 // 1 jam pada 5 detik
    private const val KEEP_HOURS = 48L

    private var prefs: SharedPreferences? = null
    private val scope = CoroutineScope(Dispatchers.Default)
    private var samplerJob: Job? = null

    private val downBytesTotal = AtomicLong(0)
    private val upBytesTotal = AtomicLong(0)
    private var lastDown = 0L
    private var lastUp = 0L
    private var lastSampleMs = 0L

    private val _snapshot = MutableStateFlow(StatsSnapshot())
    val snapshot: StateFlow<StatsSnapshot> = _snapshot.asStateFlow()

    private var statsDate: String = today()

    private fun today(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun hourEpoch(ms: Long): Long = ms / 3_600_000L

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        load()
    }

    /** Byte transfer biner lewat (download = server ke klien). */
    fun addBytes(download: Boolean, count: Long) {
        if (count <= 0) return
        if (download) downBytesTotal.addAndGet(count)
        else upBytesTotal.addAndGet(count)
    }

    @Synchronized
    fun recordTool(name: String, error: Boolean) {
        rollDayIfNeeded()
        val now = System.currentTimeMillis()
        _snapshot.update { snap ->
            val hours = snap.hours.toMutableMap()
            val agg = hours.getOrPut(hourEpoch(now)) { HourAgg(hourEpoch(now)) }
            agg.calls += 1
            if (error) agg.errors += 1
            val counts = snap.toolCountsToday.toMutableMap()
            counts[name] = (counts[name] ?: 0) + 1
            snap.copy(hours = prune(hours), toolCountsToday = counts)
        }
        persist()
    }

    @Synchronized
    fun recordTransfer(name: String, download: Boolean, bytes: Long, durationMs: Long) {
        if (bytes <= 0) return
        rollDayIfNeeded()
        val now = System.currentTimeMillis()
        _snapshot.update { snap ->
            val list = snap.transfers.toMutableList()
            val head = list.firstOrNull()
            if (head != null && head.name == name && head.download == download &&
                now - head.timeMs < 60_000
            ) {
                // Chunk paralel satu file: gabung jadi satu catatan.
                head.bytes += bytes
                head.durationMs = maxOf(head.durationMs, durationMs)
                head.timeMs = now
            } else {
                list.add(0, TransferRecord(name, download, bytes, durationMs, now))
            }
            snap.copy(transfers = list.take(5))
        }
        persist()
    }

    /** Mulai sampler 5 detik (dipanggil service saat server Start). */
    @Synchronized
    fun startSampling() {
        if (samplerJob?.isActive == true) return
        lastDown = downBytesTotal.get()
        lastUp = upBytesTotal.get()
        lastSampleMs = System.currentTimeMillis()
        samplerJob = scope.launch {
            while (isActive) {
                delay(SAMPLE_MS)
                sample()
            }
        }
    }

    @Synchronized
    fun stopSampling() {
        samplerJob?.cancel()
        samplerJob = null
        persist()
    }

    @Synchronized
    private fun sample() {
        rollDayIfNeeded()
        val now = System.currentTimeMillis()
        val elapsed = (now - lastSampleMs).coerceAtLeast(1)
        val down = downBytesTotal.get()
        val up = upBytesTotal.get()
        val downBps = (down - lastDown) * 1000 / elapsed
        val upBps = (up - lastUp) * 1000 / elapsed
        val downDelta = down - lastDown
        val upDelta = up - lastUp
        lastDown = down
        lastUp = up
        lastSampleMs = now
        val connections = ServerState.status.value.tunnelConnections
        _snapshot.update { snap ->
            val hours = snap.hours.toMutableMap()
            val agg = hours.getOrPut(hourEpoch(now)) { HourAgg(hourEpoch(now)) }
            agg.downBytes += downDelta
            agg.upBytes += upDelta
            if (downBps > agg.peakDownBps) agg.peakDownBps = downBps
            if (upBps > agg.peakUpBps) agg.peakUpBps = upBps
            snap.copy(
                samples = (snap.samples + StatsSample(now, downBps, upBps, connections))
                    .takeLast(MAX_SAMPLES),
                hours = prune(hours),
                uptimeTodayMs = snap.uptimeTodayMs + elapsed,
                peakDownTodayBps = maxOf(snap.peakDownTodayBps, downBps),
                peakUpTodayBps = maxOf(snap.peakUpTodayBps, upBps),
                totalDownToday = snap.totalDownToday + downDelta,
                totalUpToday = snap.totalUpToday + upDelta,
            )
        }
        persist()
    }

    private fun prune(hours: MutableMap<Long, HourAgg>): Map<Long, HourAgg> {
        val cutoff = hourEpoch(System.currentTimeMillis()) - KEEP_HOURS
        hours.keys.removeAll { it < cutoff }
        return hours
    }

    private fun rollDayIfNeeded() {
        val t = today()
        if (t != statsDate) {
            statsDate = t
            _snapshot.update {
                it.copy(
                    toolCountsToday = emptyMap(),
                    uptimeTodayMs = 0,
                    peakDownTodayBps = 0,
                    peakUpTodayBps = 0,
                    totalDownToday = 0,
                    totalUpToday = 0,
                )
            }
        }
    }

    private fun persist() {
        val p = prefs ?: return
        try {
            val snap = _snapshot.value
            val root = JSONObject()
            root.put("date", statsDate)
            root.put("uptimeTodayMs", snap.uptimeTodayMs)
            root.put("peakDown", snap.peakDownTodayBps)
            root.put("peakUp", snap.peakUpTodayBps)
            root.put("totalDown", snap.totalDownToday)
            root.put("totalUp", snap.totalUpToday)
            val hours = JSONArray()
            snap.hours.values.forEach { a ->
                hours.put(
                    JSONObject()
                        .put("h", a.hourEpoch).put("d", a.downBytes)
                        .put("u", a.upBytes).put("pd", a.peakDownBps)
                        .put("pu", a.peakUpBps).put("c", a.calls)
                        .put("e", a.errors)
                )
            }
            root.put("hours", hours)
            val counts = JSONObject()
            snap.toolCountsToday.forEach { (k, v) -> counts.put(k, v) }
            root.put("tools", counts)
            val transfers = JSONArray()
            snap.transfers.forEach { t ->
                transfers.put(
                    JSONObject()
                        .put("n", t.name).put("dl", t.download)
                        .put("b", t.bytes).put("ms", t.durationMs)
                        .put("t", t.timeMs)
                )
            }
            root.put("transfers", transfers)
            p.edit().putString(KEY_JSON, root.toString()).apply()
        } catch (_: Exception) {
            // Statistik gagal simpan tidak boleh mengganggu server.
        }
    }

    private fun load() {
        val raw = prefs?.getString(KEY_JSON, null) ?: return
        try {
            val root = JSONObject(raw)
            statsDate = root.optString("date", today())
            val sameDay = statsDate == today()
            if (!sameDay) statsDate = today()
            val hours = mutableMapOf<Long, HourAgg>()
            val hoursArr = root.optJSONArray("hours") ?: JSONArray()
            for (i in 0 until hoursArr.length()) {
                val o = hoursArr.getJSONObject(i)
                val agg = HourAgg(
                    hourEpoch = o.getLong("h"),
                    downBytes = o.optLong("d"),
                    upBytes = o.optLong("u"),
                    peakDownBps = o.optLong("pd"),
                    peakUpBps = o.optLong("pu"),
                    calls = o.optInt("c"),
                    errors = o.optInt("e"),
                )
                hours[agg.hourEpoch] = agg
            }
            val counts = mutableMapOf<String, Int>()
            if (sameDay) {
                val tools = root.optJSONObject("tools") ?: JSONObject()
                tools.keys().forEach { k -> counts[k] = tools.optInt(k) }
            }
            val transfers = mutableListOf<TransferRecord>()
            val trArr = root.optJSONArray("transfers") ?: JSONArray()
            for (i in 0 until trArr.length()) {
                val o = trArr.getJSONObject(i)
                transfers += TransferRecord(
                    name = o.optString("n"),
                    download = o.optBoolean("dl", true),
                    bytes = o.optLong("b"),
                    durationMs = o.optLong("ms"),
                    timeMs = o.optLong("t"),
                )
            }
            _snapshot.value = StatsSnapshot(
                hours = prune(hours),
                toolCountsToday = counts,
                transfers = transfers.take(5),
                uptimeTodayMs = if (sameDay) root.optLong("uptimeTodayMs") else 0,
                peakDownTodayBps = if (sameDay) root.optLong("peakDown") else 0,
                peakUpTodayBps = if (sameDay) root.optLong("peakUp") else 0,
                totalDownToday = if (sameDay) root.optLong("totalDown") else 0,
                totalUpToday = if (sameDay) root.optLong("totalUp") else 0,
            )
        } catch (_: Exception) {
            // JSON rusak: mulai dari kosong, jangan crash.
        }
    }
}
