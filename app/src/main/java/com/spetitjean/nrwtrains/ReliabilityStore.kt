package com.spetitjean.nrwtrains

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private data class ReliabilityPayload(
    val generated_at: String? = null,
    val by_train: Map<String, List<String>> = emptyMap(),
    val by_line: Map<String, List<String>> = emptyMap()
)

class ReliabilityStore(
    private val byTrain: Map<String, List<String>>,
    private val byLine: Map<String, List<String>>
) {
    fun historyFor(trainNumber: String?, line: String): List<String> {
        val normTrain = normalizeTrainNumber(trainNumber)
        if (normTrain != null && byTrain.containsKey(normTrain)) {
            return byTrain.getValue(normTrain)
        }
        if (byLine.containsKey(line)) {
            return byLine.getValue(line)
        }
        return listOf("No 7d history")
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun fromAssets(context: Context, assetName: String = "reliability_7d.json"): ReliabilityStore {
            return runCatching {
                val raw = context.assets.open(assetName).bufferedReader().use { it.readText() }
                val parsed = json.decodeFromString<ReliabilityPayload>(raw)
                ReliabilityStore(
                    byTrain = parsed.by_train,
                    byLine = parsed.by_line
                )
            }.getOrElse {
                ReliabilityStore(emptyMap(), emptyMap())
            }
        }
    }
}