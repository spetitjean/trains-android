package com.spetitjean.nrwtrains

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.GET
import retrofit2.http.Query
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

private val BERLIN_ZONE = ZoneId.of("Europe/Berlin")
private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm").withZone(BERLIN_ZONE)
private val BUS_MODES = setOf("BUS", "COACH", "ON_DEMAND", "ODM")

enum class CorridorStation(
    val label: String,
    val shortLabel: String,
    val stopId: String,
    val matchTokens: List<String>
) {
    LEVERKUSEN_MITTE(
        label = "Leverkusen Mitte",
        shortLabel = "Lev. Mitte",
        stopId = "de-DELFI_de:05316:21101_G",
        matchTokens = listOf("leverkusen mitte")
    ),
    LEVERKUSEN_KUEPPERSTEG(
        label = "Leverkusen Küppersteg",
        shortLabel = "Küppersteg",
        stopId = "de-DELFI_de:05316:22201",
        matchTokens = listOf("kuppersteg", "küppersteg")
    ),
    DUESSELDORF_HBF(
        label = "Düsseldorf Hbf",
        shortLabel = "Düsseldorf Hbf",
        stopId = "at-Railway-Current-Reference-Data-2026_de:05111:18235:93:16",
        matchTokens = listOf("dusseldorf hbf", "düsseldorf hbf", "dusseldorf", "düsseldorf")
    );

    fun matchesText(text: String): Boolean {
        val norm = text.lowercase()
        return matchTokens.any { norm.contains(it) }
    }
}

data class TrainConnection(
    val line: String,
    val destination: String,
    val scheduledTime: String,
    val rtDelayMin: Int?,
    val isCanceled: Boolean,
    val trainNumber: String?,
    val tripId: String? = null,
    val history7d: List<String> = emptyList(),
    val isHistoryUpdating: Boolean = false,
    val transferCount: Int = 0,
    val transferSummary: String? = null,
    val legs: List<RouteLeg> = emptyList(),
    val accessSteps: List<AccessStep> = emptyList(),
    val accessSummary: String? = null
)

data class AccessStep(
    val mode: String,
    val line: String?,
    val fromName: String,
    val toName: String,
    val durationMin: Int?,
    val startTime: String?,
    val startEpochSec: Long?
)

data class RouteLeg(
    val line: String,
    val trainNumber: String?,
    val fromName: String,
    val fromTime: String,
    val fromTrack: String?,
    val toName: String,
    val toTime: String,
    val toTrack: String?,
    val fromEpochSec: Long?,
    val toEpochSec: Long?,
    val intermediateStops: List<TripStop> = emptyList()
)

data class TripStop(
    val name: String,
    val stopId: String?,
    val scheduledTime: String,
    val realTime: String?,
    val delayMin: Int?,
    val track: String?,
    val isCanceled: Boolean
)

interface TransitousService {
    @GET("api/v5/stoptimes")
    suspend fun getStopTimes(
        @Query("stopId") stopId: String,
        @Query("n") n: Int,
        @Query("arriveBy") arriveBy: Boolean = false
    ): JsonElement

    @GET("api/v5/trip")
    suspend fun getTrip(
        @Query("tripId") tripId: String
    ): JsonElement

    @GET("api/v5/plan")
    suspend fun getPlan(
        @Query("fromPlace") fromPlace: String,
        @Query("toPlace") toPlace: String,
        @Query("numItineraries") numItineraries: Int = 20
    ): JsonElement
}

object TransitousClient {
    private val json = Json { ignoreUnknownKeys = true }

    private val userAgentInterceptor = Interceptor { chain ->
        val req = chain.request().newBuilder()
            .header("User-Agent", "NRWTrainsAndroid/0.1 (https://github.com/spetitjean/trains_app)")
            .build()
        chain.proceed(req)
    }

    private val okHttp = OkHttpClient.Builder()
        .addInterceptor(userAgentInterceptor)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    val service: TransitousService = Retrofit.Builder()
        .baseUrl("https://api.transitous.org/")
        .client(okHttp)
        .addConverterFactory(json.asConverterFactory("application/json; charset=UTF-8".toMediaType()))
        .build()
        .create(TransitousService::class.java)
}

fun normalizeTrainNumber(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    val digits = raw.replace(Regex("\\D"), "").trimStart('0')
    return digits.ifEmpty { null }
}

private fun extractTrainNumber(label: String, item: JsonObject, inner: JsonObject): String? {
    for (field in listOf("tripShortName", "tripId")) {
        val raw = inner.str(field) ?: item.str(field) ?: ""
        val match = Regex("(?:^|[:_\\-\\s/])(\\d{4,6})(?:$|[:_\\-\\s/])").find(raw)
        if (match != null) {
            return normalizeTrainNumber(match.groupValues[1])
        }
    }
    if (label.trim().matches(Regex("\\d{4,6}"))) {
        return normalizeTrainNumber(label.trim())
    }
    return null
}

private fun parseInstantFlexible(el: JsonElement?): Instant? {
    if (el == null || el !is JsonPrimitive) return null
    el.doubleOrNull?.let { num ->
        val sec = if (num > 1e12) (num / 1000.0).toLong() else num.toLong()
        return Instant.ofEpochSecond(sec)
    }
    val s = el.contentOrNull?.trim().orEmpty()
    if (s.isEmpty() || s == "null" || s == "None") return null
    return runCatching { Instant.parse(s) }.getOrNull()
}

private fun firstInstant(sources: List<JsonObject>, keys: List<String>): Instant? {
    for (src in sources) {
        for (k in keys) {
            val inst = parseInstantFlexible(src[k])
            if (inst != null) return inst
        }
    }
    return null
}

private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.bool(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull ?: false

private fun extractRawItems(root: JsonElement): List<JsonObject> {
    if (root is JsonArray) return root.mapNotNull { it as? JsonObject }
    if (root is JsonObject) {
        for (key in listOf("stopTimes", "departures", "stoptimes", "items")) {
            val arr = root[key] as? JsonArray
            if (arr != null) return arr.mapNotNull { it as? JsonObject }
        }
    }
    return emptyList()
}

private fun isNorthOfLeverkusenMitte(destLower: String): Boolean {
    val southHints = listOf("köln", "bonn", "koblenz", "aachen", "troisdorf", "siegburg", "remagen", "andernach")
    return southHints.none { destLower.contains(it) }
}

private val ALLOWED_RAIL_MODES = setOf(
    "SUBURBAN", "REGIONAL_RAIL", "RAIL", "LONG_DISTANCE", "HIGHSPEED_RAIL"
)

private val LEVERKUSEN_SOUTH_HINTS = listOf(
    "leverkusen", "mitte", "wiesdorf", "küppersteg", "kuppersteg",
    "köln", "koeln", "bonn", "troisdorf", "siegburg", "koblenz"
)

private fun isSouthOfDusseldorfHbf(destLower: String): Boolean {
    return LEVERKUSEN_SOUTH_HINTS.any { destLower.contains(it) }
}

private fun isDefinitelyNotLeverkusenBound(destLower: String): Boolean {
    val nonCorridorHints = listOf(
        "duisburg", "essen", "dortmund", "oberhausen", "mönchengladbach",
        "moenchengladbach", "kaarst", "kleve", "solingen", "wuppertal",
        "hamm", "basel", "interlaken", "vennhauser", "theodor-heuss", "medienhafen",
        "am seestern", "uni ost", "holthausen", "lörick", "loerick", "messe nord"
    )
    return nonCorridorHints.any { destLower.contains(it) }
}

suspend fun fetchConnectionsForRoute(
    source: CorridorStation,
    target: CorridorStation,
    limit: Int = 10,
    reliabilityStore: ReliabilityStore? = null
): Pair<List<TrainConnection>, Int> {
    if (source == target) {
        return emptyList<TrainConnection>() to 0
    }

    val numItineraries = (limit * 3).coerceIn(12, 36)
    val payload = TransitousClient.service.getPlan(
        fromPlace = source.stopId,
        toPlace = target.stopId,
        numItineraries = numItineraries
    )
    val rootObj = payload as? JsonObject ?: return emptyList<TrainConnection>() to 0
    val itineraries = (rootObj["itineraries"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

    val results = mutableListOf<TrainConnection>()
    val seen = mutableSetOf<String>()

    for (itin in itineraries) {
        val legs = (itin["legs"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        fun isRailLeg(leg: JsonObject): Boolean {
            val mode = (leg.str("mode") ?: "").uppercase()
            val label = (leg.str("routeShortName") ?: leg.str("displayName") ?: mode).trim()
            return mode != "WALK" &&
                mode !in BUS_MODES &&
                !label.contains("flixbus", ignoreCase = true) &&
                !label.matches(Regex("SB?\\d+"))
        }

        val firstRailIdx = legs.indexOfFirst { isRailLeg(it) }
        if (firstRailIdx == -1) continue

        val preLegs = legs.subList(0, firstRailIdx)
        val accessSteps = preLegs.mapNotNull { leg ->
            val mode = (leg.str("mode") ?: "").uppercase()
            val fromObj = leg.obj("from") ?: JsonObject(emptyMap())
            val toObj = leg.obj("to") ?: JsonObject(emptyMap())
            val fromName = fromObj.str("name")?.trim().orEmpty()
            val toName = toObj.str("name")?.trim().orEmpty()
            val durSec = leg["duration"]?.let {
                runCatching { it.toString().trim('"').toDouble().toInt() }.getOrNull()
            }
            // Skip trivial within-station walk hops
            if (mode == "WALK" && (fromName == toName || (durSec != null && durSec < 60))) {
                return@mapNotNull null
            }
            val line = leg.str("routeShortName")?.trim() ?: leg.str("displayName")?.trim()
            val startInst = firstInstant(
                listOf(fromObj, leg),
                listOf("departure", "scheduledDeparture", "startTime", "scheduledStartTime")
            )
            AccessStep(
                mode = mode.ifEmpty { "LEG" },
                line = line,
                fromName = fromName.ifEmpty { source.stopId },
                toName = toName.ifEmpty { target.stopId },
                durationMin = durSec?.let { ((it + 30) / 60).coerceAtLeast(1) },
                startTime = startInst?.let { TIME_FMT.format(it) },
                startEpochSec = startInst?.epochSecond
            )
        }

        val accessSummary = if (accessSteps.isNotEmpty()) {
            accessSteps.joinToString(" -> ") { step ->
                val who = if (step.mode == "WALK") "Walk" else (step.line?.let { "Bus $it" } ?: step.mode)
                val dur = step.durationMin?.let { " (${it}m)" } ?: ""
                "$who$dur to ${step.toName}"
            }
        } else null

        val transitLegs = legs.subList(firstRailIdx, legs.size).filter { isRailLeg(it) }
        if (transitLegs.isEmpty()) continue

        val transferCount = (transitLegs.size - 1).coerceAtLeast(0)
        val viaStations = if (transferCount > 0) {
            transitLegs.dropLast(1).mapNotNull { tLeg ->
                tLeg.obj("to")?.str("name")?.takeIf { it.isNotBlank() }
            }.distinct()
        } else {
            emptyList()
        }
        val transferSummary = if (transferCount > 0) {
            val suffix = if (viaStations.isNotEmpty()) " at ${viaStations.joinToString(", ")}" else ""
            val labelWord = if (transferCount == 1) "Change" else "$transferCount changes"
            "$labelWord$suffix"
        } else {
            null
        }

        val leg = transitLegs.first()
        val fromObj = leg.obj("from") ?: JsonObject(emptyMap())
        val toObj = leg.obj("to") ?: JsonObject(emptyMap())
        val tripToObj = leg.obj("tripTo") ?: JsonObject(emptyMap())

        val mode = (leg.str("mode") ?: "").uppercase()
        val label = (leg.str("routeShortName") ?: leg.str("displayName") ?: mode.ifEmpty { "?" }).trim()
        val destination = tripToObj.str("name")
            ?: leg.str("headsign")
            ?: toObj.str("name")
            ?: "Unknown"

        val sources = listOf(fromObj, leg, itin)
        val schedInst = firstInstant(
            sources,
            listOf("scheduledDeparture", "scheduledStartTime", "schedDeparture")
        )
        val rtInst = firstInstant(
            sources,
            listOf("departure", "startTime", "realTimeDeparture", "time")
        )

        val delayMin = if (schedInst != null && rtInst != null) {
            ((rtInst.epochSecond - schedInst.epochSecond) / 60.0).roundToInt()
        } else null

        val trainNumber = leg.str("tripShortName")
            ?: leg.str("displayName")
            ?: extractTrainNumber(label, leg, fromObj)
        val tripId = leg.str("tripId")
        val schedStr = schedInst?.let { TIME_FMT.format(it) } ?: "?"
        val canceled = leg.bool("cancelled")
            || leg.bool("canceled")
            || fromObj.bool("cancelled")
            || fromObj.bool("canceled")
            || toObj.bool("cancelled")
            || toObj.bool("canceled")

        val dedupKey = "${trainNumber ?: ""}|$label|$schedStr|$destination"
        if (!seen.add(dedupKey)) continue

        val routeLegs = transitLegs.map { tLeg ->
            val lFrom = tLeg.obj("from") ?: JsonObject(emptyMap())
            val lTo = tLeg.obj("to") ?: JsonObject(emptyMap())
            val lMode = (tLeg.str("mode") ?: "").uppercase()
            val lLabel = (tLeg.str("routeShortName") ?: tLeg.str("displayName") ?: lMode.ifEmpty { "?" }).trim()
            val lTrainNum = tLeg.str("tripShortName")
                ?: tLeg.str("displayName")
                ?: extractTrainNumber(lLabel, tLeg, lFrom)

            val lFromSched = firstInstant(listOf(lFrom, tLeg), listOf("scheduledDeparture", "scheduledStartTime"))
            val lFromRt = firstInstant(listOf(lFrom, tLeg), listOf("departure", "startTime", "realTimeDeparture"))
            val lFromInst = lFromRt ?: lFromSched

            val lToSched = firstInstant(listOf(lTo, tLeg), listOf("scheduledArrival", "scheduledEndTime"))
            val lToRt = firstInstant(listOf(lTo, tLeg), listOf("arrival", "endTime", "realTimeArrival"))
            val lToInst = lToRt ?: lToSched

            val midStopObjs = (tLeg["intermediateStops"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
            val midStops = midStopObjs.mapNotNull { mObj ->
                val mPlace = mObj.obj("place") ?: mObj
                val mName = mPlace.str("name") ?: mObj.str("name") ?: return@mapNotNull null
                val mStopId = mPlace.str("stopId") ?: mObj.str("stopId")
                val mSched = firstInstant(listOf(mObj, mPlace), listOf("scheduledArrival", "scheduledDeparture", "scheduledTime"))
                val mRt = firstInstant(listOf(mObj, mPlace), listOf("arrival", "departure", "realTimeArrival", "realTimeDeparture", "time"))
                val mDelay = if (mSched != null && mRt != null) {
                    ((mRt.epochSecond - mSched.epochSecond) / 60.0).roundToInt()
                } else null
                val mTrack = mObj.str("track") ?: mObj.str("scheduledTrack") ?: mPlace.str("track") ?: mPlace.str("scheduledTrack")
                val mCancel = mObj.bool("cancelled") || mObj.bool("canceled") || mPlace.bool("cancelled") || mPlace.bool("canceled")

                TripStop(
                    name = mName,
                    stopId = mStopId,
                    scheduledTime = mSched?.let { TIME_FMT.format(it) } ?: "?",
                    realTime = mRt?.let { TIME_FMT.format(it) },
                    delayMin = mDelay,
                    track = mTrack,
                    isCanceled = mCancel
                )
            }

            RouteLeg(
                line = lLabel,
                trainNumber = lTrainNum,
                fromName = lFrom.str("name") ?: source.stopId,
                fromTime = lFromInst?.let { TIME_FMT.format(it) } ?: "?",
                fromTrack = lFrom.str("track") ?: lFrom.str("scheduledTrack"),
                toName = lTo.str("name") ?: destination,
                toTime = lToInst?.let { TIME_FMT.format(it) } ?: "?",
                toTrack = lTo.str("track") ?: lTo.str("scheduledTrack"),
                fromEpochSec = lFromInst?.epochSecond,
                toEpochSec = lToInst?.epochSecond,
                intermediateStops = midStops
            )
        }

        val rawHistory = reliabilityStore?.historyFor(trainNumber, label)
        val hasHistory = rawHistory != null && rawHistory.isNotEmpty() && rawHistory != listOf("No 7d history")

        results.add(
            TrainConnection(
                line = label,
                destination = destination,
                scheduledTime = schedStr,
                rtDelayMin = delayMin,
                isCanceled = canceled,
                trainNumber = trainNumber,
                tripId = tripId,
                history7d = if (hasHistory) rawHistory else listOf("Updating 7d history in background..."),
                isHistoryUpdating = !hasHistory,
                transferCount = transferCount,
                transferSummary = transferSummary,
                legs = routeLegs,
                accessSteps = accessSteps,
                accessSummary = accessSummary
            )
        )

        if (results.size >= limit) break
    }

    return results to itineraries.size
}

suspend fun fetchTripStops(tripId: String): List<TripStop> {
    val payload = TransitousClient.service.getTrip(tripId = tripId)
    val rootObj = payload as? JsonObject ?: return emptyList()
    val legs = (rootObj["legs"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

    val collectedStops = mutableListOf<JsonObject>()
    for (leg in legs) {
        val mode = (leg.str("mode") ?: "").uppercase()
        if (mode in BUS_MODES) continue

        leg.obj("from")?.let { collectedStops.add(it) }
        val inter = (leg["intermediateStops"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        collectedStops.addAll(inter)
        leg.obj("to")?.let { collectedStops.add(it) }
    }

    return collectedStops.mapNotNull { stopObj ->
        val place = stopObj.obj("place") ?: stopObj
        val name = place.str("name")
            ?: stopObj.str("name")
            ?: stopObj.str("stopName")
            ?: return@mapNotNull null

        val stopId = place.str("stopId")
            ?: place.str("id")
            ?: stopObj.str("stopId")

        val sources = listOf(stopObj, place)
        val schedInst = firstInstant(
            sources,
            listOf(
                "scheduledDeparture", "scheduledArrival",
                "scheduledTime", "schedDeparture", "schedArrival"
            )
        )
        val rtInst = firstInstant(
            sources,
            listOf(
                "departure", "arrival",
                "realTimeDeparture", "realTimeArrival", "time"
            )
        )

        val delayMin = if (schedInst != null && rtInst != null) {
            ((rtInst.epochSecond - schedInst.epochSecond) / 60.0).roundToInt()
        } else null

        val track = stopObj.str("track")
            ?: stopObj.str("scheduledTrack")
            ?: place.str("track")
            ?: place.str("scheduledTrack")

        val canceled = stopObj.bool("cancelled")
            || stopObj.bool("canceled")
            || place.bool("cancelled")
            || place.bool("canceled")

        TripStop(
            name = name,
            stopId = stopId,
            scheduledTime = schedInst?.let { TIME_FMT.format(it) } ?: "?",
            realTime = rtInst?.let { TIME_FMT.format(it) },
            delayMin = delayMin,
            track = track,
            isCanceled = canceled
        )
    }
}
