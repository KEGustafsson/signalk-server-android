package fi.pocketsk

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.core.net.toUri

/**
 * Opens the first of [intents] that this phone has a screen for; false when it has none for any of
 * them. Builds differ in the settings pages they have, so a page of its own is named first and the
 * more general one after it.
 */
internal fun Activity.open(vararg intents: Intent): Boolean = intents.any {
    try {
        startActivity(it)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}

/** Opens [url] in the phone's browser; where there is none, says the address, to be typed elsewhere. */
internal fun Activity.browse(url: String) {
    if (!open(Intent(Intent.ACTION_VIEW, url.toUri()))) Toast.makeText(this, getString(R.string.no_browser, url), Toast.LENGTH_LONG).show()
}
