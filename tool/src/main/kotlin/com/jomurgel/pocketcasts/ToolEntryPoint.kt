package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.tunnel.TunnelConfigStore
import com.thelightphone.sdk.EntryPoint
import com.thelightphone.sdk.LightEntryPoint
import com.thelightphone.sdk.shared.LightServerData
import com.thelightphone.toolmanager.ClientLeafNode
import com.thelightphone.toolmanager.ClientToolManifest
import com.thelightphone.toolmanager.FileBrowserSpec
import com.thelightphone.toolmanager.JobSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

@EntryPoint
object ToolEntryPoint : LightEntryPoint {
    override suspend fun onToolCreate(
        serverData: StateFlow<LightServerData?>,
    ) {
        // No push registration needed yet; sync is pull-based in v1.
    }

    override suspend fun onPushNotification(
        data: ByteArray,
    ) {
        // Not used in v1.
    }

    /**
     * One upload folder for the tunnel config, and a button that loads it. The folder is never
     * backed up: the tool deletes whatever lands there as soon as it has read it.
     */
    override fun getToolManagerManifest(): ClientToolManifest = ClientToolManifest(
        title = TOOL_NAME,
        roots = listOf(
            ClientLeafNode(
                FileBrowserSpec(
                    label = "Tunnel config",
                    path = TunnelConfigStore.UPLOAD_FOLDER,
                    headerText = "Upload your WireGuard .conf file here, then press Load config. " +
                        "Tunnelcasts keeps it encrypted on the phone and deletes the uploaded copy.",
                ),
                canBeBackedUp = false,
            ),
            ClientLeafNode(
                JobSpec(
                    "Load config",
                    TUNNEL_IMPORT_JOB_KEY,
                    headerText = "Reads the file you uploaded to Tunnel config, stores it encrypted " +
                        "and deletes the upload. Opening Tunnelcasts on the phone does the same.",
                    buttonText = "Load config",
                ),
            ),
        ),
    )

    override suspend fun onToolManagerDataUpdate() {
        super.onToolManagerDataUpdate()
        // Only possible if the tool is already running; otherwise "Load config" or opening the
        // tool picks the upload up.
        withContext(Dispatchers.IO) { AppGraph.importTunnelUploadIfRunning() }
    }
}
