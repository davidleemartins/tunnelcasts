package com.jomurgel.pocketcasts.tunnel

/** What Tool Manager's "Load config" button reports back. */
data class LoadConfigOutcome(val succeeded: Boolean, val message: String)

/**
 * Turns an import into the button's message. The messages go back to the browser, so they never
 * include anything from the file.
 *
 * The tool also loads an upload by itself when it's open, or when it next opens, so by the time
 * someone presses the button the file may already be loaded and gone. [loadedAt] is when the
 * stored config was read from its upload, already formatted for the phone, or null if no config
 * is stored, so that case reads as done, not as a missing file.
 */
fun loadConfigOutcome(result: ImportResult, loadedAt: String?): LoadConfigOutcome = when (result) {
    is ImportResult.Imported ->
        LoadConfigOutcome(true, "Config loaded. The uploaded file has been deleted.")
    ImportResult.NothingWaiting ->
        if (loadedAt != null) {
            LoadConfigOutcome(
                true,
                "Your config is already loaded. Tunnelcasts read your upload on $loadedAt and " +
                    "deleted it, so there was nothing new to load.",
            )
        } else {
            LoadConfigOutcome(
                false,
                "There's no file in Tunnel config and no config is loaded. Upload your .conf " +
                    "to Tunnel config, then press Load config.",
            )
        }
    is ImportResult.Rejected ->
        LoadConfigOutcome(false, "That file wasn't loaded: ${result.reason} It has been deleted.")
    ImportResult.KeyStoreFailed ->
        LoadConfigOutcome(false, "The phone's key store didn't work, so nothing was stored. The upload has been deleted.")
    ImportResult.UploadNotDeleted ->
        LoadConfigOutcome(false, "The uploaded file couldn't be deleted. Delete it in Tool Manager.")
}
