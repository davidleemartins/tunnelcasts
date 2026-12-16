package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.tunnel.loadConfigOutcome
import com.thelightphone.sdk.LightJob
import com.thelightphone.sdk.LightJobHandler
import com.thelightphone.sdk.LightJobResult

const val TUNNEL_IMPORT_JOB_KEY = "tunnel-import"

/**
 * Tool Manager's "Load config" button. Reads the uploaded tunnel config, stores it encrypted and
 * deletes the upload. The messages go back to the browser, so they never include anything from
 * the file.
 */
@LightJob(TUNNEL_IMPORT_JOB_KEY)
val importTunnelConfig: LightJobHandler = { ctx, _ ->
    val result = TunnelcastsGraph.importTunnelUpload(ctx)
    val stored = runCatching { TunnelcastsGraph.tunnelConfigStore(ctx).hasConfig() }.getOrDefault(false)
    val outcome = loadConfigOutcome(result, stored)
    if (outcome.succeeded) {
        LightJobResult.Success(outputFilePath = null, message = outcome.message)
    } else {
        LightJobResult.Error(outcome.message)
    }
}
