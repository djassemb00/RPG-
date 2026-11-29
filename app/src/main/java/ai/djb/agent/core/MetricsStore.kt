package ai.djb.agent.core

import org.json.JSONArray

/**
 * Persists run records and keeps the file bounded.
 *
 * Kept as a thin wrapper over [JsonStore] rather than folded into [RunMetrics]: the
 * arithmetic must stay testable without a filesystem, and this class is the only part
 * that touches disk.
 */
class MetricsStore(private val store: JsonStore) {

    companion object {
        /** Enough for the 20-run promotion rule with room to see a trend. */
        const val MAX_RECORDS = 300
    }

    fun records(): List<RunMetrics.RunRecord> {
        val arr = store.readArray("metrics.json")
        val out = ArrayList<RunMetrics.RunRecord>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let {
                out += runCatching { RunMetrics.RunRecord.fromJson(it) }.getOrNull() ?: return@let
            }
        }
        return out
    }

    fun append(record: RunMetrics.RunRecord) {
        val arr = store.readArray("metrics.json")
        arr.put(record.toJson())
        val bounded = JSONArray()
        val start = maxOf(0, arr.length() - MAX_RECORDS)
        for (i in start until arr.length()) bounded.put(arr.optJSONObject(i) ?: continue)
        store.writeArray("metrics.json", bounded)
    }

    fun summary(): RunMetrics.Summary = RunMetrics.summarize(records())

    fun clear() = store.writeArray("metrics.json", JSONArray())
}
