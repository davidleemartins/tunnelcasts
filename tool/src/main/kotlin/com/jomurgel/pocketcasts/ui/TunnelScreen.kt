package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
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
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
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
                        Tunnel.probe(config)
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
                // The class name only; messages can carry details from the network.
                TunnelTest.Failed("The test didn't get through (${e::class.simpleName}).")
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
    LightScreen<Unit, TunnelViewModel>(sealedActivity) {

    override val viewModelClass: Class<TunnelViewModel>
        get() = TunnelViewModel::class.java

    override fun createViewModel() = TunnelViewModel(TunnelcastsGraph.tunnelConfigStore(lightContext))

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val summary by viewModel.summary.collectAsState()
        val test by viewModel.test.collectAsState()
        val confirmRemove by viewModel.confirmRemove.collectAsState()
        val lastImport by viewModel.lastImport.collectAsState()

        LightTheme(colors = themeColors) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .swipeBack { goBack(null) }
                    .background(LightThemeTokens.colors.background),
            ) {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(icon = LightIcons.BACK, onClick = { goBack(null) }),
                    center = LightTopBarCenter.Text("Tunnel"),
                    rightButton = null,
                    modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
                )

                LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    importMessage(lastImport)?.let { Line(it, detail = true) }

                    val current = summary
                    if (current == null) {
                        Line("No config loaded")
                        Line(
                            "In Tool Manager, open $TOOL_NAME, upload your WireGuard .conf to " +
                                "Tunnel config, then press Load config or come back here.",
                            detail = true,
                        )
                        Action("CHECK FOR UPLOAD") { viewModel.refresh() }
                    } else {
                        Line("Config loaded")
                        Line("Uploaded ${formatDate(current.uploadedAtMillis)}", detail = true)
                        Line("Server: ${current.endpointHost}", detail = true)

                        Action(if (test == TunnelTest.Running) "TESTING…" else "TEST TUNNEL") { viewModel.testTunnel() }
                        when (val t = test) {
                            is TunnelTest.Passed -> {
                                Line("Country: ${t.country}", detail = true)
                                Line("City: ${t.city}", detail = true)
                                Line("IP: ${t.ip}", detail = true)
                            }
                            is TunnelTest.Failed -> Line(t.message, detail = true)
                            else -> Unit
                        }

                        if (confirmRemove) {
                            Action("TAP AGAIN TO REMOVE") { viewModel.removeConfig() }
                            Action("KEEP IT") { viewModel.cancelRemove() }
                        } else {
                            Action("REMOVE CONFIG") { viewModel.removeConfig() }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Line(text: String, detail: Boolean = false) {
        LightText(
            text = text,
            variant = if (detail) LightTextVariant.Detail else LightTextVariant.Copy,
            lighten = detail,
            modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.25f.gridUnitsAsDp()),
        )
    }

    @Composable
    private fun Action(label: String, onClick: () -> Unit) {
        LightText(
            text = label,
            variant = LightTextVariant.Heading,
            modifier = Modifier
                .fillMaxWidth()
                .lightClickable(onClick = onClick)
                .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.75f.gridUnitsAsDp()),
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
