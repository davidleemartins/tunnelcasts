package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.tunnel.ImportResult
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
    when (val result = TunnelcastsGraph.importTunnelUpload(ctx)) {
        is ImportResult.Imported ->
            LightJobResult.Success(outputFilePath = null, message = "Config loaded. The uploaded file has been deleted.")
        ImportResult.NothingWaiting ->
            LightJobResult.Error("There's no file in Tunnel config. Upload your .conf there first.")
        is ImportResult.Rejected ->
            LightJobResult.Error("That file wasn't loaded: ${result.reason} It has been deleted.")
        ImportResult.KeyStoreFailed ->
            LightJobResult.Error("The phone's key store didn't work, so nothing was stored. The upload has been deleted.")
        ImportResult.UploadNotDeleted ->
            LightJobResult.Error("The uploaded file couldn't be deleted. Delete it in Tool Manager.")
    }
}
