package jp.n624.takupoke.android.account

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.browser.customtabs.CustomTabsIntent
import jp.n624.takupoke.core.mapping.AuthorizationBrowser
import jp.n624.takupoke.core.mapping.MappingError
import jp.n624.takupoke.core.mapping.MappingOIDC
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/** Opens the sign-in page in a Custom Tab, which shares the browser's existing Microsoft sign-in. */
class CustomTabBrowser(private val context: Context) : AuthorizationBrowser {
    override suspend fun authorize(url: String): String {
        val callback = CompletableDeferred<String>()
        SignInActivity.pending = callback
        try {
            context.startActivity(SignInActivity.intent(context).putExtra(SignInActivity.PAGE, url))
            return callback.await()
        } finally {
            if (SignInActivity.pending === callback) SignInActivity.pending = null
        }
    }
}

/**
 * Invisible owner of the Custom Tab. It comes back to the front either with the callback address or, when
 * the user closed the tab, without one. A sign-in does not survive the end of the process.
 */
class SignInActivity : Activity() {
    private var opened = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        opened = savedInstanceState?.getBoolean(OPENED) ?: false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(OPENED, opened)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // A new sign-in can reach an activity that an earlier one left behind.
        if (intent.hasExtra(PAGE)) opened = false
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        val request = pending
        val callback = intent.data
        val page = intent.getStringExtra(PAGE)
        when {
            request == null -> finish()
            callback != null -> {
                request.complete(callback.toString())
                finish()
            }
            opened || page == null -> {
                request.completeExceptionally(CancellationException("Sign-in was closed"))
                finish()
            }
            else -> open(page, request)
        }
    }

    private fun open(page: String, request: CompletableDeferred<String>) {
        opened = true
        try {
            CustomTabsIntent.Builder().setShareState(CustomTabsIntent.SHARE_STATE_OFF).build().launchUrl(this, Uri.parse(page))
        } catch (_: ActivityNotFoundException) {
            request.completeExceptionally(MappingError.Authentication())
            finish()
        }
    }

    internal companion object {
        const val PAGE = "page"
        private const val OPENED = "opened"

        /** The sign-in in progress. Only the main thread uses it. */
        var pending: CompletableDeferred<String>? = null

        fun intent(context: Context): Intent = Intent(context, SignInActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}

/**
 * Receives the callback address from the browser and closes the Custom Tab by bringing [SignInActivity] back.
 * Any app can call it, so [MappingOIDC] checks the exact address and the random state.
 */
class SignInCallbackActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val callback = intent.data
        if (callback?.scheme == MappingOIDC.REDIRECT_SCHEME && SignInActivity.pending != null) {
            startActivity(SignInActivity.intent(this).setData(callback))
        }
        finish()
    }
}
