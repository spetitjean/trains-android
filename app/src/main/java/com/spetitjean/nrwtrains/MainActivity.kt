package com.spetitjean.nrwtrains

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class DeparturesUiState(
    val sourceStation: CorridorStation = CorridorStation.LEVERKUSEN_MITTE,
    val targetStation: CorridorStation = CorridorStation.DUESSELDORF_HBF,
    val connectionsLimit: Int = 10,
    val isLoading: Boolean = false,
    val connections: List<TrainConnection> = emptyList(),
    val inspectedStopTimes: Int = 0,
    val errorMessage: String? = null,
    val selectedConnection: TrainConnection? = null,
    val tripStops: List<TripStop> = emptyList(),
    val isLoadingTrip: Boolean = false,
    val tripError: String? = null
)

class DeparturesViewModel(application: Application) : AndroidViewModel(application) {
    private val reliabilityStore = ReliabilityStore.create(application)
    private var historySyncJob: Job? = null

    private val _uiState = MutableStateFlow(DeparturesUiState())
    val uiState: StateFlow<DeparturesUiState> = _uiState.asStateFlow()

    init {
        loadConnections()
    }
    
    fun setSourceStation(station: CorridorStation) {
        if (_uiState.value.sourceStation == station) return
        val nextTarget = if (_uiState.value.targetStation == station) {
            if (station == CorridorStation.DUESSELDORF_HBF) {
                CorridorStation.LEVERKUSEN_MITTE
            } else {
                CorridorStation.DUESSELDORF_HBF
            }
        } else {
            _uiState.value.targetStation
        }
        _uiState.value = _uiState.value.copy(
            sourceStation = station,
            targetStation = nextTarget,
            selectedConnection = null,
            tripStops = emptyList(),
            tripError = null
        )
        loadConnections(source = station, target = nextTarget)
    }

    fun setTargetStation(station: CorridorStation) {
        if (_uiState.value.targetStation == station) return
        val nextSource = if (_uiState.value.sourceStation == station) {
            if (station == CorridorStation.LEVERKUSEN_MITTE) {
                CorridorStation.DUESSELDORF_HBF
            } else {
                CorridorStation.LEVERKUSEN_MITTE
            }
        } else {
            _uiState.value.sourceStation
        }
        _uiState.value = _uiState.value.copy(
            sourceStation = nextSource,
            targetStation = station,
            selectedConnection = null,
            tripStops = emptyList(),
            tripError = null
        )
        loadConnections(source = nextSource, target = station)
    }

    fun swapStations() {
        val current = _uiState.value
        _uiState.value = current.copy(
            sourceStation = current.targetStation,
            targetStation = current.sourceStation,
            selectedConnection = null,
            tripStops = emptyList(),
            tripError = null
        )
        loadConnections(source = current.targetStation, target = current.sourceStation)
    }

    fun setLimitAndRefresh(limit: Int) {
        _uiState.value = _uiState.value.copy(connectionsLimit = limit)
        loadConnections(limit = limit)
    }

    fun loadConnections(
        source: CorridorStation = _uiState.value.sourceStation,
        target: CorridorStation = _uiState.value.targetStation,
        limit: Int = _uiState.value.connectionsLimit
    ) {
        historySyncJob?.cancel()
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, errorMessage = null)
            try {
                val (list, inspected) = fetchConnectionsForRoute(
                    source = source,
                    target = target,
                    limit = limit,
                    reliabilityStore = reliabilityStore
                )
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    connections = list,
                    inspectedStopTimes = inspected
                )
                if (list.any { it.isHistoryUpdating }) {
                    startSilentHistoryBackgroundUpdate(list)
                }
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    errorMessage = e.localizedMessage ?: "Failed to load departures"
                )
            }
        }
    }

    private fun startSilentHistoryBackgroundUpdate(currentList: List<TrainConnection>) {
        historySyncJob?.cancel()
        historySyncJob = viewModelScope.launch {
            val missing = currentList.filter { it.isHistoryUpdating }
            if (missing.isEmpty()) return@launch

            val resolvedMap = withContext(Dispatchers.IO) {
                // While testing locally before GitHub is set up, you can either load from
                // assets/local cache in ReliabilityStore.create(application) or point
                // RELIABILITY_URL to your raw GitHub file once pushed.
                if (RELIABILITY_URL.isNotBlank()) {
                    reliabilityStore.refreshFromUrl(RELIABILITY_URL)
                }

                val map = mutableMapOf<String, List<String>>()
                for (conn in missing) {
                    val key = "${conn.trainNumber ?: ""}|${conn.line}|${conn.scheduledTime}|${conn.destination}"
                    val rechecked = reliabilityStore.historyFor(conn.trainNumber, conn.line)
                    val found = rechecked.isNotEmpty() && rechecked != listOf("No 7d history")
                    map[key] = if (found) {
                        rechecked
                    } else {
                        listOf("No 7d history (checked in background)")
                    }
                }
                map
            }

            val updatedConnections = _uiState.value.connections.map { conn ->
                val key = "${conn.trainNumber ?: ""}|${conn.line}|${conn.scheduledTime}|${conn.destination}"
                val synced = resolvedMap[key]
                if (conn.isHistoryUpdating && synced != null) {
                    conn.copy(history7d = synced, isHistoryUpdating = false)
                } else {
                    conn
                }
            }
            _uiState.value = _uiState.value.copy(connections = updatedConnections)
        }
    }
    fun selectConnection(connection: TrainConnection) {
        val tripId = connection.tripId
        if (tripId.isNullOrBlank()) {
            _uiState.value = _uiState.value.copy(
                selectedConnection = connection,
                tripStops = emptyList(),
                isLoadingTrip = false,
                tripError = "No tripId available for this departure"
            )
            return
        }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                selectedConnection = connection,
                tripStops = emptyList(),
                isLoadingTrip = true,
                tripError = null
            )
            try {
                val stops = fetchTripStops(tripId)
                _uiState.value = _uiState.value.copy(
                    isLoadingTrip = false,
                    tripStops = stops,
                    tripError = if (stops.isEmpty()) "No stops returned for trip" else null
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoadingTrip = false,
                    tripError = e.localizedMessage ?: "Failed to load stops"
                )
            }
        }
    }

    fun clearSelectedConnection() {
        _uiState.value = _uiState.value.copy(
            selectedConnection = null,
            tripStops = emptyList(),
            isLoadingTrip = false,
            tripError = null
        )
    }

    private companion object {
        // Leave blank ("") while testing strictly locally, or set to:
        // "https://raw.githubusercontent.com/<OWNER>/<REPO>/main/data/reliability_7d.json"
        const val RELIABILITY_URL = ""
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme {
                DeparturesScreen()
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DeparturesScreen(vm: DeparturesViewModel = viewModel()) {
    val state by vm.uiState.collectAsState()
    val limitOptions = listOf(5, 10, 20)

    BackHandler(enabled = state.selectedConnection != null) {
        vm.clearSelectedConnection()
    }

    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        val selected = state.selectedConnection
        if (selected != null) {
            TripDetailView(
                connection = selected,
                stops = state.tripStops,
                isLoading = state.isLoadingTrip,
                errorMessage = state.tripError,
                onBack = { vm.clearSelectedConnection() },
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(16.dp)
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(16.dp)
            ) {
                Text(
                    text = "${state.sourceStation.shortLabel} -> ${state.targetStation.shortLabel}",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Showing ${state.connections.size} / ${state.connectionsLimit} (inspected ${state.inspectedStopTimes})",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = "From:",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    CorridorStation.entries.forEach { station ->
                        FilterChip(
                            selected = state.sourceStation == station,
                            onClick = { vm.setSourceStation(station) },
                            label = { Text(station.shortLabel) }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                Text(
                    text = "To:",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    CorridorStation.entries.forEach { station ->
                        FilterChip(
                            selected = state.targetStation == station,
                            onClick = { vm.setTargetStation(station) },
                            label = { Text(station.shortLabel) }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    limitOptions.forEach { opt ->
                        FilterChip(
                            selected = state.connectionsLimit == opt,
                            onClick = { vm.setLimitAndRefresh(opt) },
                            label = { Text("n=$opt") }
                        )
                    }
                    OutlinedButton(
                        onClick = { vm.swapStations() },
                        contentPadding = PaddingValues(horizontal = 10.dp)
                    ) {
                        Text("Swap")
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    Button(
                        onClick = { vm.loadConnections() },
                        contentPadding = PaddingValues(horizontal = 12.dp)
                    ) {
                        Text("Refresh")
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                when {
                    state.isLoading -> {
                        CircularProgressIndicator(modifier = Modifier.align(Alignment.CenterHorizontally))
                    }
                    state.errorMessage != null -> {
                        Text(
                            text = state.errorMessage ?: "",
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    else -> {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            itemsIndexed(state.connections) { index, conn ->
                                ConnectionCard(
                                    rank = index + 1,
                                    conn = conn,
                                    onClick = { vm.selectConnection(conn) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionCard(rank: Int, conn: TrainConnection, onClick: () -> Unit) {
    val delayText = conn.rtDelayMin?.let { d ->
        val sign = if (d >= 0) "+" else ""
        " ($sign${d}m)"
    } ?: ""
    val statusText = if (conn.isCanceled) " [CANCELED]" else delayText

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = "$rank. ${conn.line} -> ${conn.destination}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            val changeText = if (conn.transferCount > 0) {
                conn.transferSummary ?: "${conn.transferCount} change(s)"
            } else {
                "Direct"
            }
            Text(
                text = "dep ${conn.scheduledTime}$statusText | train ${conn.trainNumber ?: "?"} | $changeText",
                style = MaterialTheme.typography.bodyMedium
            )
            if (conn.accessSummary != null) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "Access: ${conn.accessSummary}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Last 7d: ${conn.history7d.joinToString(", ")}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun TripDetailView(
    connection: TrainConnection,
    stops: List<TripStop>,
    isLoading: Boolean,
    errorMessage: String?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Button(onClick = onBack, contentPadding = PaddingValues(horizontal = 12.dp)) {
                Text("Back")
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${connection.line} -> ${connection.destination}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                val detailChangeText = if (connection.transferCount > 0) {
                    connection.transferSummary ?: "${connection.transferCount} change(s)"
                } else {
                    "Direct"
                }
                Text(
                    text = "train ${connection.trainNumber ?: "?"} | dep ${connection.scheduledTime} | $detailChangeText",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Last 7d: ${connection.history7d.joinToString(", ")}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(12.dp))

        when {
            connection.legs.isNotEmpty() -> {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (connection.accessSteps.isNotEmpty()) {
                        item(key = "access_steps") {
                            AccessStepsCard(steps = connection.accessSteps)
                        }
                    }
                    connection.legs.forEachIndexed { legIdx, leg ->
                        item(key = "leg_$legIdx") {
                            RouteLegCard(legIndex = legIdx + 1, leg = leg)
                        }
                        if (legIdx < connection.legs.lastIndex) {
                            val nextLeg = connection.legs[legIdx + 1]
                            val waitMin = if (leg.toEpochSec != null && nextLeg.fromEpochSec != null) {
                                ((nextLeg.fromEpochSec - leg.toEpochSec) / 60L).coerceAtLeast(0L)
                            } else null
                            item(key = "change_$legIdx") {
                                TransferBanner(stationName = leg.toName, waitMinutes = waitMin)
                            }
                        }
                    }
                }
            }
            isLoading -> {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.CenterHorizontally))
            }
            errorMessage != null -> {
                Text(
                    text = errorMessage,
                    color = MaterialTheme.colorScheme.error
                )
            }
            else -> {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    itemsIndexed(stops) { idx, stop ->
                        TripStopRow(index = idx + 1, stop = stop)
                    }
                }
            }
        }
    }
}

@Composable
private fun TripStopRow(index: Int, stop: TripStop) {
    val delayBadge = when {
        stop.isCanceled -> " [CANCELED]"
        stop.delayMin != null -> {
            val sign = if (stop.delayMin >= 0) "+" else ""
            " ($sign${stop.delayMin}m)"
        }
        else -> ""
    }
    val rtPart = stop.realTime?.let { " -> rt $it" } ?: ""
    val trackPart = stop.track?.let { " | Gl. $it" } ?: ""

    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stop.scheduledTime,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "$index. ${stop.name}$delayBadge",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                if (rtPart.isNotEmpty() || trackPart.isNotEmpty()) {
                    Text(
                        text = "${rtPart.removePrefix(" -> ")}${if (rtPart.isNotEmpty() && trackPart.isNotEmpty()) " " else ""}${trackPart.removePrefix(" | ")}".trim(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}


@Composable
private fun RouteLegCard(legIndex: Int, leg: RouteLeg) {
    val fromGl = leg.fromTrack?.let { " | Gl. $it" } ?: ""
    val toGl = leg.toTrack?.let { " | Gl. $it" } ?: ""
    val trainTag = leg.trainNumber?.takeIf { it != leg.line }?.let { " ($it)" } ?: ""

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = "Leg $legIndex: ${leg.line}$trainTag",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "${leg.fromTime}  ${leg.fromName}$fromGl",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            if (leg.intermediateStops.isNotEmpty()) {
                Spacer(modifier = Modifier.height(6.dp))
                Column(
                    modifier = Modifier.padding(start = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    leg.intermediateStops.forEachIndexed { sIdx, stop ->
                        TripStopRow(index = sIdx + 1, stop = stop)
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
            } else {
                Spacer(modifier = Modifier.height(4.dp))
            }
            Text(
                text = "${leg.toTime}  ${leg.toName}$toGl",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun TransferBanner(stationName: String, waitMinutes: Long?) {
    val waitText = waitMinutes?.let { " (${it} min wait)" } ?: ""
    Card(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "Change train at $stationName$waitText",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
        )
    }
}


@Composable
private fun AccessStepsCard(steps: List<AccessStep>) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = "Access to rail",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            steps.forEach { step ->
                val modeLabel = if (step.mode == "WALK") "Walk" else (step.line?.let { "Bus $it" } ?: step.mode)
                val timePrefix = step.startTime?.let { "$it " } ?: ""
                val durSuffix = step.durationMin?.let { " (${it} min)" } ?: ""
                Text(
                    text = "$timePrefix$modeLabel$durSuffix: ${step.fromName} -> ${step.toName}",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}
