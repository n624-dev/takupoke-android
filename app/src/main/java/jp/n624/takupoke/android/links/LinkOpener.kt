package jp.n624.takupoke.android.links

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import jp.n624.takupoke.core.links.LinkOpeningMode
import java.net.URI

/** Opens a page in a Custom Tab above the app, or in the default browser or the app of its scheme. */
object LinkOpener {
    /** False when no app could open the link. `mode` comes from [LinkOpeningMode.destination]. */
    fun open(context: Context, url: URI, mode: LinkOpeningMode): Boolean {
        val uri = Uri.parse(url.toString()).normalizeScheme()
        return try {
            when (mode) {
                LinkOpeningMode.inApp ->
                    CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, uri)
                LinkOpeningMode.external ->
                    context.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
            }
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            // Another app can register the scheme for an activity it does not export.
            false
        }
    }
}
