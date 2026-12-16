package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.tunnel.loadConfigOutcome
import com.thelightphone.sdk.LightJob
import com.thelightphone.sdk.LightJobHandler
import com.thelightphone.sdk.LightJobResult
import java.text.DateFormat
import java.util.Date

const val TUNNEL_IMPORT_JOB_KEY = "tunnel-import"

/**
 * Tool Manager's "Load config" button. Reads the uploaded tunnel config, stores it encrypted and
 * deletes the upload. The messages go back to the browser, so they never include anything from
 * the file.
 */
@LightJob(TUNNEL_IMPORT_JOB_KEY)
val importTunnelConfig: LightJobHandler = { ctx, _ ->
    val result = TunnelcastsGraph.importTunnelUpload(ctx)
    // Only the time it was read, never anything from the config itself.
    val loadedAt = runCatching { TunnelcastsGraph.tunnelConfigStore(ctx).summary()?.uploadedAtMillis }
        .getOrNull()
        ?.let { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it)) }
    val outcome = loadConfigOutcome(result, loadedAt)
    if (outcome.succeeded) {
        LightJobResult.Success(outputFilePath = null, message = outcome.message)
    } else {
        LightJobResult.Error(outcome.message)
    }
}
