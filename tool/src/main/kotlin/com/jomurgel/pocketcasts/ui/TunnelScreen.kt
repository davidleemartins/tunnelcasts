package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewModelScope
import com.jomurgel.pocketcasts.TunnelcastsGraph
import com.jomurgel.pocketcasts.TOOL_NAME
import com.jomurgel.pocketcasts.tunnel.ImportResult
import com.jomurgel.pocketcasts.tunnel.Tunnel
import com.jomurgel.pocketcasts.tunnel.TunnelConfigStore
import com.jomurgel.pocketcasts.tunnel.TunnelConfigSummary
import com.jomurgel.pocketcasts.tunnel.TunnelBusyException
import com.jomurgel.pocketcasts.tunnel.TunnelUnavailableException
import com.jomurgel.pocketcasts.tunnel.describeProbeFailure
import com.jomurgel.pocketcasts.tunnel.firstLocationAnswer
import com.jomurgel.pocketcasts.ui.components.BarAction
import com.jomurgel.pocketcasts.ui.components.SectionLabel
import com.jomurgel.pocketcasts.ui.components.SettingsRow
import com.jomurgel.pocketcasts.ui.components.SlowIcons
import com.jomurgel.pocketcasts.ui.components.TopBar
import com.jomurgel.pocketcasts.ui.theme.SlowStyle
import com.jomurgel.pocketcasts.ui.theme.SlowText
import com.jomurgel.pocketcasts.ui.theme.lp3Dp
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightScrollBarPosition
import com.thelightphone.sdk.ui.LightScrollView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.text.DateFormat
import java.util.Date

/** Result of "Test tunnel". Only what ipinfo.io says about where we appear to be. */
sealed interface TunnelTest {
    data object Idle : TunnelTest
    data object Running : TunnelTest
    data class Passed(val country: String, val city: String, val ip: String) : TunnelTest
    data class Failed(val message: String) : TunnelTest
}

/**
 * Reads ipinfo.io's JSON answer. Only the country, city and IP are kept; a field
 * that's missing or empty reads as "unknown". Anything that isn't a JSON object
 * with an IP counts as a failed test.
 */
internal fun parseProbe(body: String): TunnelTest {
    val fields = try {
        Json.parseToJsonElement(body).jsonObject
    } catch (_: Exception) {
        return TunnelTest.Failed("The test got an answer it couldn't read.")
    }
    fun field(name: String): String? =
        (fields[name] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
    val ip = field("ip") ?: return TunnelTest.Failed("The test got an answer with no IP in it.")
    return TunnelTest.Passed(
        country = field("country") ?: "unknown",
        city = field("city") ?: "unknown",
        ip = ip,
    )
}

class TunnelViewModel(private val store: TunnelConfigStore) : LightViewModel<Unit>() {
    private val _summary = MutableStateFlow<TunnelConfigSummary?>(null)
    val summary = _summary.asStateFlow()

    private val _test = MutableStateFlow<TunnelTest>(TunnelTest.Idle)
    val test = _test.asStateFlow()

    private val _confirmRemove = MutableStateFlow(false)
    val confirmRemove = _confirmRemove.asStateFlow()

    val lastImport = TunnelcastsGraph.lastTunnelImport

    private var testJob: Job? = null

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        refresh()
    }

    /** Picks up a waiting upload, then reads what's stored. */
    fun refresh() {
        viewModelScope.launch {
            _summary.value = withContext(Dispatchers.IO) {
                TunnelcastsGraph.importTunnelUploadIfRunning()
                store.summary()
            }
        }
    }

    fun testTunnel() {
        if (_test.value == TunnelTest.Running) return
        _test.value = TunnelTest.Running
        testJob = viewModelScope.launch {
            _test.value = try {
                val config = withContext(Dispatchers.IO) { store.load() }
                if (config == null) {
                    TunnelTest.Failed("No config is loaded.")
                } else {
                    val body = try {
                        firstLocationAnswer(Tunnel.PROBE_URLS) { Tunnel.probe(config, it) }
                    } finally {
                        config.wipe()
                    }
                    parseProbe(body)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: TunnelBusyException) {
                // A second session would take the download's replies away from it.
                TunnelTest.Failed("A tunnel download is running. Try again when it's finished.")
            } catch (e: TunnelUnavailableException) {
                // Our own wording, never anything from the config.
                TunnelTest.Failed("The tunnel didn't connect. ${e.message}")
            } catch (e: Exception) {
                // Our own words by type; messages can carry details from the network.
                TunnelTest.Failed(describeProbeFailure(e))
            }
        }
    }

    fun removeConfig() {
        if (!_confirmRemove.value) {
            _confirmRemove.value = true
            return
        }
        _confirmRemove.value = false
        testJob?.cancel()
        _test.value = TunnelTest.Idle
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.remove() }
            _summary.value = null
        }
    }

    fun cancelRemove() {
        _confirmRemove.value = false
    }

}

class TunnelScreen(sealedActivity: SealedLightActivity) :
    SlowcastScreen<TunnelViewModel>(sealedActivity) {

    override val viewModelClass: Class<TunnelViewModel>
        get() = TunnelViewModel::class.java

    override fun createViewModel() = TunnelViewModel(TunnelcastsGraph.tunnelConfigStore(lightContext))

    @Composable
    override fun Content() {
        val summary by viewModel.summary.collectAsState()
        val test by viewModel.test.collectAsState()
        val confirmRemove by viewModel.confirmRemove.collectAsState()
        val lastImport by viewModel.lastImport.collectAsState()

        // Laid out like Slowcast's own settings: the same top bar, rows and text styles.
        Frame(
            showMiniPlayer = false,
            topBar = {
                TopBar(
                    title = "Tunnel",
                    left = BarAction.Icon(SlowIcons.BACK, "Back") { goBack(null) },
                    right = null,
                )
            },
        ) {
            LightScrollView(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                scrollBarPosition = LightScrollBarPosition.Inside,
            ) {
                importMessage(lastImport)?.let { Line(it, secondary = true) }

                val current = summary
                if (current == null) {
                    Line("No config loaded")
                    Line(
                        "In Tool Manager, open $TOOL_NAME, upload your WireGuard .conf to " +
                            "Tunnel config, then press Load config or come back here.",
                        secondary = true,
                    )
                    SettingsRow("Check for upload", viewModel::refresh)
                } else {
                    Line("Config loaded")
                    Line(
                        "Read from your upload ${formatDate(current.uploadedAtMillis)}. The upload was deleted.",
                        secondary = true,
                    )
                    Line("Server: ${current.endpointHost}", secondary = true)

                    SectionLabel("TEST")
                    SettingsRow(
                        label = if (test == TunnelTest.Running) "Testing…" else "Test tunnel",
                        onClick = viewModel::testTunnel,
                        enabled = test != TunnelTest.Running,
                    )
                    when (val t = test) {
                        is TunnelTest.Passed -> {
                            Line("Country: ${t.country}", secondary = true)
                            Line("City: ${t.city}", secondary = true)
                            Line("IP: ${t.ip}", secondary = true)
                        }
                        is TunnelTest.Failed -> Line(t.message, secondary = true)
                        else -> Unit
                    }

                    SectionLabel("CONFIG")
                    if (confirmRemove) {
                        SettingsRow("Tap again to remove", viewModel::removeConfig)
                        SettingsRow("Keep it", viewModel::cancelRemove)
                    } else {
                        SettingsRow("Remove config", viewModel::removeConfig)
                    }
                }
            }
        }
    }

    @Composable
    private fun Line(text: String, secondary: Boolean = false) {
        SlowText(
            text = text,
            style = if (secondary) SlowStyle.META else SlowStyle.TITLE,
            secondary = secondary,
            modifier = Modifier.padding(start = 40.lp3Dp(), end = 80.lp3Dp(), top = 12.lp3Dp()),
        )
    }

    private fun importMessage(result: ImportResult?): String? = when (result) {
        null, ImportResult.NothingWaiting -> null
        is ImportResult.Imported -> "Loaded the uploaded config and deleted the upload."
        is ImportResult.Rejected -> "The uploaded file wasn't loaded and has been deleted. ${result.reason}"
        ImportResult.KeyStoreFailed -> "The phone's key store didn't work, so nothing was stored. The upload has been deleted."
        ImportResult.UploadNotDeleted -> "The uploaded file couldn't be deleted. Delete it in Tool Manager."
    }

    private fun formatDate(millis: Long): String =
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(millis))
}
