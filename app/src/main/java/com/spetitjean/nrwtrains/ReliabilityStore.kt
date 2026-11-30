package com.spetitjean.nrwtrains

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.net.HttpURLConnection
import java.net.URL


@Serializable
private data class StationReliability(
    val by_train: Map<String, List<String>> = emptyMap(),
    val by_line: Map<String, List<String>> = emptyMap()
)

@Serializable
private data class ReliabilityPayload(
    val generated_at: String? = null,
    val by_train: Map<String, List<String>> = emptyMap(),
    val by_line: Map<String, List<String>> = emptyMap(),
    val by_station: Map<String, StationReliability> = emptyMap()
)

class ReliabilityStore(
    private val cacheFile: File? = null,
    initialByTrain: Map<String, List<String>> = emptyMap(),
    initialByLine: Map<String, List<String>> = emptyMap()
) {
    @Volatile
    private var byTrain: Map<String, List<String>> = initialByTrain

    @Volatile
    private var byLine: Map<String, List<String>> = initialByLine

    @Volatile
    var lastUpdatedAt: String? = null
        private set

    fun historyFor(trainNumber: String?, line: String): List<String> {
        val normTrain = normalizeTrainNumber(trainNumber)
        if (normTrain != null && byTrain.containsKey(normTrain)) {
            return byTrain.getValue(normTrain)
        }

        val candidates = buildLineCandidates(line)
        for (candidate in candidates) {
            byLine[candidate]?.let { return it }
        }

        return listOf("No 7d history")
    }

    suspend fun refreshFromUrl(urlString: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 10_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "NRWTrainsApp/1.0")
            }
            conn.inputStream.bufferedReader().use { reader ->
                val raw = reader.readText()
                applyPayloadJson(raw, persistCache = true)
            }
            conn.disconnect()
            true
        }.getOrElse { false }
    }

    fun applyPayloadJson(raw: String, persistCache: Boolean = false) {
        val parsed = json.decodeFromString<ReliabilityPayload>(raw)
        byTrain = parsed.by_train
        byLine = parsed.by_line
        lastUpdatedAt = parsed.generated_at
        if (persistCache) {
            val targetFile = cacheFile ?: return
            runCatching {
                targetFile.parentFile?.mkdirs()
                targetFile.writeText(raw)
            }
        }
    }

    private fun normalizeTrainNumber(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val match = Regex("\\d+").find(raw.trim()) ?: return null
        val stripped = match.value.trimStart('0')
        return stripped.ifEmpty { "0" }
    }

    private fun buildLineCandidates(line: String): List<String> {
        val trimmed = line.trim()
        val compactUpper = trimmed.uppercase().replace("\\s+".toRegex(), "")
        val withoutParens = compactUpper.replace("\\([^)]*\\)".toRegex(), "")
        val base = withoutParens.removePrefix("BUS").removePrefix("SEV")

        val prefixes = listOf("", "NX", "ERB", "RRB", "VIA", "TRI", "P", "E", "R", "Z", "BUS", "SEV")
        return buildList {
            if (trimmed.isNotEmpty()) add(trimmed)
            if (compactUpper.isNotEmpty()) add(compactUpper)
            if (withoutParens.isNotEmpty()) add(withoutParens)
            if (base.isNotEmpty()) {
                for (prefix in prefixes) {
                    add("$prefix$base")
                }
            }
        }.distinct()
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private const val CACHE_FILENAME = "reliability_7d_cache.json"

        fun create(context: Context): ReliabilityStore {
            val cacheFile = File(context.filesDir, CACHE_FILENAME)
            val store = ReliabilityStore(cacheFile = cacheFile)
            if (cacheFile.exists()) {
                runCatching {
                    val cached = cacheFile.readText()
                    if (cached.isNotBlank()) {
                        store.applyPayloadJson(cached, persistCache = false)
                        return store
                    }
                }
            }
            runCatching {
                context.assets.open("reliability_7d.json").bufferedReader().use { reader ->
                    val bundled = reader.readText()
                    if (bundled.isNotBlank()) {
                        store.applyPayloadJson(bundled, persistCache = false)
                    }
                }
            }
            return store
        }
    }


@Volatile
    private var byStation: Map<String, StationReliability> = emptyMap()

    fun historyFor(
        trainNumber: String?,
        line: String,
        stationName: String? = null
    ): List<String> {
        if (!stationName.isNullOrBlank()) {
            val stationBlock = findStationBlock(stationName)
            if (stationBlock != null) {
                val normTrain = normalizeTrainNumber(trainNumber)
                if (normTrain != null && stationBlock.by_train.containsKey(normTrain)) {
                    return stationBlock.by_train.getValue(normTrain)
                }
                for (candidate in buildLineCandidates(line)) {
                    stationBlock.by_line[candidate]?.let { return it }
                }
                return listOf("No 7d history at $stationName")
            }
            return listOf("No 7d history at $stationName")
        }

        val normTrain = normalizeTrainNumber(trainNumber)
        if (normTrain != null && byTrain.containsKey(normTrain)) {
            return byTrain.getValue(normTrain)
        }
        for (candidate in buildLineCandidates(line)) {
            byLine[candidate]?.let { return it }
        }
        return listOf("No 7d history")
    }

    private fun findStationBlock(stationName: String): StationReliability? {
        byStation[stationName]?.let { return it }
        val target = stationName.trim().lowercase()
        return byStation.entries.firstOrNull { it.key.trim().lowercase() == target }?.value
    }
}