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
                headerText = "Upload your WireGuard .conf file here. Tunnelcasts loads it by itself if it's " +
                    "open, or the next time you open it, or press Load config. It keeps the config " +
                    "encrypted on the phone and deletes the uploaded copy.",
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
