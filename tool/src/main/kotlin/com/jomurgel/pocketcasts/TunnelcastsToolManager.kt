package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.tunnel.TunnelConfigStore
import com.thelightphone.toolmanager.ClientLeafNode
import com.thelightphone.toolmanager.ClientToolManifest
import com.thelightphone.toolmanager.FileBrowserSpec
import com.thelightphone.toolmanager.JobSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * What Tunnelcasts shows in Tool Manager: one upload folder for the tunnel config, and a button
 * that loads it. The folder is never backed up: the tool deletes whatever lands there as soon
 * as it has read it.
 */
internal fun tunnelcastsToolManagerManifest(): ClientToolManifest = ClientToolManifest(
    title = TOOL_NAME,
    roots = listOf(
        ClientLeafNode(
            FileBrowserSpec(
                label = "Tunnel config",
                path = TunnelConfigStore.UPLOAD_FOLDER,
                headerText = "Upload your WireGuard .conf file here. When Tunnelcasts is running, it reads " +
                    "your file as soon as it arrives and deletes it, so the file disappears from " +
                    "this folder. That means it worked. If it's still here, press Load config or " +
                    "open Tunnelcasts on the phone. The config is kept encrypted on the phone.",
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

/**
 * Tool Manager says files changed. Only possible to act on if the tool is already running;
 * otherwise "Load config" or opening the tool picks the upload up.
 */
internal suspend fun tunnelcastsToolManagerDataUpdate() {
    withContext(Dispatchers.IO) { TunnelcastsGraph.importTunnelUploadIfRunning() }
}
