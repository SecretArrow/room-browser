package com.roombrowser.browser.ui

import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.findViewTreeViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.findViewTreeSavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.roombrowser.browser.BrowserViewModel
import com.roombrowser.browser.CertificateNotice
import com.roombrowser.browser.PageError
import com.roombrowser.browser.StatCategories
import com.roombrowser.domain.engine.UrlIntelligence
import com.roombrowser.engine.EngineCertificate
import com.roombrowser.ui.common.LoadingBar
import com.roombrowser.ui.common.LocalRoomExtras
import com.roombrowser.ui.common.RoomCard
import com.roombrowser.ui.common.RoomCardShape
import com.roombrowser.ui.common.RoomMotion
import com.roombrowser.ui.common.StatTile
import com.roombrowser.ui.common.pressScale
import com.roombrowser.ui.common.rememberRoomHaptics
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Main browser content: elegant pill omnibox, WebView host, modern homepage
 * and honest error pages. Chrome colors come from the per-profile theme
 * (LocalRoomExtras) so the whole surface restyles with the active theme.
 */
@Composable
fun BrowserContent(
    viewModel: BrowserViewModel,
    onShowShields: () -> Unit,
    onOpenPrivacyDashboard: () -> Unit,
    onOpenDownloads: () -> Unit,
    modifier: Modifier = Modifier
) {
    val page = viewModel.pageState
    val extras = LocalRoomExtras.current
    // A TextFieldValue, not a String: the selection has to survive the
    // double-tap below, and only an explicit range can express "all of it".
    var omniInput by remember(page.url) {
        mutableStateOf(TextFieldValue(if (page.isHomepage) "" else UrlIntelligence.displayUrl(page.url)))
    }
    val context = LocalContext.current
    val haptics = rememberRoomHaptics()
    // Focus lives HERE (BrowserContent scope), not inside the omnibox row:
    // the suggestion overlay below reads it, and the two must agree on one
    // source of truth — a row-local copy would desync the moment the row
    // recomposes for unrelated reasons.
    var omniFocused by remember { mutableStateOf(false) }
    Column(modifier.fillMaxSize()) {
        // ---------- Omnibox row (floating pill) ---------------------------
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // The address pill owns the FULL row width — back/forward moved
            // down to the bottom navigation bar (Brave-style) so the URL
            // never fights nav arrows for space.
            //
            // The pill itself is deliberately NOT clickable. Tapping the
            // address bar has to focus the URL field — that is the only way
            // a user can type a URL, and it is what every other browser
            // does. Site controls live on the leading lock/shield icon.
            // (With a clickable pill the whole bar was one Shields button:
            // tap-to-edit did nothing but open the site-controls sheet, and
            // any UiAutomator tap helper that resolves the field by walking
            // up to its nearest clickable ancestor — `clickSmart` does — hit
            // that button instead of the field, leaving the sheet over the
            // page for the rest of the test.)
            //
            // FOCUS FEEDBACK: the border brightens toward the accent while
            // the field is focused (160ms tween, snap under reduced motion).
            // The caret is still the working feedback; this is the glance
            // one, so the pill visibly "wakes up" when it becomes editable.
            // (omniFocused itself lives in the parent scope — the suggestion
            // overlay below reads the same state.)
            val omniBorder by animateColorAsState(
                targetValue = if (omniFocused) extras.primary else extras.border,
                animationSpec = if (extras.reducedMotion) snap() else tween(RoomMotion.FADE_MS),
                label = "omniBorder"
            )
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(extras.radius.dp))
                    .background(extras.addressBar)
                    .border(0.5.dp, omniBorder, RoundedCornerShape(extras.radius.dp))
                    .heightIn(min = 46.dp)
                    // No vertical padding: the 48dp site-controls target
                    // below now sets this pill's height. The 11.dp that used
                    // to be here existed only to pad a 24dp icon box out to
                    // the 46dp pill, and keeping both would have made the
                    // pill 70dp tall. The row around it is 48dp either way
                    // (the reload/bookmark IconButtons are 48dp), so the
                    // omnibox chrome does not change height at all.
                    .padding(horizontal = 12.dp)
                    .semantics { contentDescription = "Address bar: ${if (page.isHomepage) "search or type URL" else page.url}" },
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Site controls (shields, connection info, per-site
                // toggles) — the lock is the trigger, as in every browser.
                //
                // 48dp, not the 24dp it used to be: this is the ONLY way to
                // the shields sheet, and a 24dp target is half the 48dp
                // minimum Material and the accessibility scanner both ask
                // for — it took a precise tap, and a near miss landed on the
                // URL field instead and opened the keyboard. Only the TARGET
                // grew; the glyph is still 17dp, so it sits 12dp further
                // from the pill's edge now that it is centred in a real
                // button footprint.
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onShowShields)
                        .semantics { contentDescription = "Site controls" },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        if (page.isPrivate) Icons.Filled.Close else if (page.secure) Icons.Filled.Lock else Icons.Filled.Security,
                        contentDescription = null,
                        tint = if (page.secure || page.isPrivate) extras.primary else extras.icon,
                        modifier = Modifier.size(17.dp)
                    )
                }
                Spacer(Modifier.width(4.dp))
                val omniFocus = remember { FocusRequester() }
                // The pointerInput below is keyed on Unit, so it reads the
                // action through rememberUpdatedState rather than capturing
                // the field from the first composition.
                val selectAllText = rememberUpdatedState { omniInput = selectAllIn(omniInput) }
                Box(
                    Modifier
                        .weight(1f)
                        // Not clickable/detectTapGestures: the field's own
                        // tap handler is nested inside and consumes the down
                        // first, which would starve either. This reads raw
                        // changes and consumes nothing.
                        .pointerInput(Unit) {
                            detectDoubleTap { selectAllText.value() }
                        }
                        // Tap anywhere on the bar to edit. No ripple
                        // indication: the caret is the feedback, and a
                        // ripple would paint over the URL.
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { omniFocus.requestFocus() }
                        // Stable a11y hook for the navigation e2e suite
                        // (same pattern as agent_composer_field). It sits on
                        // the field's own container so the node a tap helper
                        // resolves is the node that focuses the field.
                        .semantics { contentDescription = "omni_field" }
                ) {
                    if (omniInput.text.isEmpty()) {
                        Text(
                            if (page.isPrivate) "Private tab — search or type URL" else "Search or type URL",
                            style = MaterialTheme.typography.bodyMedium,
                            color = extras.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    BasicTextField(
                        value = omniInput,
                        onValueChange = { omniInput = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = extras.textPrimary),
                        cursorBrush = SolidColor(extras.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(
                            onGo = {
                                haptics.tick()
                                viewModel.onOmniBoxInput(omniInput.text)
                            }
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(omniFocus)
                            .onFocusChanged { omniFocused = it.isFocused }
                    )
                }
                if (!page.isHomepage) {
                    Spacer(Modifier.width(8.dp))
                    Icon(
                        Icons.Filled.Search,
                        contentDescription = null,
                        tint = extras.icon.copy(alpha = 0.55f),
                        modifier = Modifier.size(17.dp)
                    )
                }
            }
            Spacer(Modifier.width(4.dp))
            // Reload/Stop left the omnibox: it has ONE home now (the bottom
            // bar's second slot, and the Page Actions circle row). Removing
            // the duplicate here reclaims width for the address text and
            // removes a second identical target that confused TalkBack.
            AnimatedVisibility(visible = !page.isHomepage) {
                IconButton(
                    onClick = { viewModel.toggleBookmark() },
                    modifier = Modifier.semantics { contentDescription = "Bookmark this page" }
                ) {
                    Icon(
                        if (viewModel.bookmarks.any { it.url == page.url }) Icons.Filled.Star else Icons.Filled.StarBorder,
                        contentDescription = null,
                        tint = if (viewModel.bookmarks.any { it.url == page.url }) extras.primary else extras.icon
                    )
                }
            }
        }

        AnimatedVisibility(visible = page.loading, enter = fadeIn(), exit = fadeOut()) {
            // The progress read is deliberately HERE, inside the AnimatedVisibility
            // content's own scope, and NOT on the `page` object above: the bar is
            // the only consumer of per-tick progress, and reading the dedicated
            // int state at this leaf keeps every engine progress tick from
            // invalidating the whole BrowserContent scope (omnibox semantics
            // string included). `page.loading` above still flips twice per load —
            // start and finish — which is all the visibility gate ever needed.
            LoadingBar(visible = true, progress = viewModel.pageProgress)
        }

        // ---------- Page / homepage / error --------------------------------
        Box(
            Modifier
                .weight(1f)
                .background(extras.background)
        ) {
            val error = viewModel.pageError
            // Which surface is on screen and why — the one line that says
            // whether a missing page is a blank engine, a stale error, or the
            // start page, and which ViewModel decided it. Logged on CHANGE
            // only, so it costs one line per screen transition.
            LaunchedEffect(error, page.url, page.isHomepage, page.loading) {
                android.util.Log.d(
                    "RoomNav",
                    "vm=${viewModel.navId} surface=${when {
                        error != null -> "error:${error::class.simpleName}@${error.urlOrNull()}"
                        page.isHomepage -> "home"
                        else -> "engine"
                    }} url=${page.url} loading=${page.loading}"
                )
            }
            when {
                error != null -> ErrorPage(
                    error = error,
                    onRetry = { viewModel.reload() }
                )
                page.isHomepage -> Homepage(
                    viewModel = viewModel,
                    onOpenPrivacyDashboard = onOpenPrivacyDashboard,
                    onOmniSubmit = { viewModel.onOmniBoxInput(it) }
                )
                else -> EngineViewHost(viewModel = viewModel)
            }

            // ---------- Omnibox suggestion overlay --------------------------------
            // The user's own past, answering the query being typed. Shown only
            // while the field holds focus AND text — focus without text is
            // browsing, not searching, and text without focus is a URL being
            // read, not typed. Tapping a row loads it and clears the dropdown;
            // the keyboard stays up so the next keystroke can continue.
            val suggestions = if (omniFocused && omniInput.text.isNotBlank()) {
                viewModel.omniboxSuggestions(omniInput.text)
            } else {
                emptyList()
            }
            if (suggestions.isNotEmpty()) {
                Column(
                    Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp)
                        .clip(RoundedCornerShape(extras.radius.dp))
                        .background(extras.addressBar.copy(alpha = 0.98f))
                        .verticalScroll(rememberScrollState())
                        .semantics { contentDescription = "Omnibox suggestions" }
                ) {
                    suggestions.forEach { s ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable {
                                    haptics.tick()
                                    viewModel.loadUrl(s.url)
                                    // Clear, not just blur: the next field read
                                    // must not resurrect this query's list.
                                    omniInput = TextFieldValue("")
                                }
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                if (s.isBookmark) Icons.Filled.Star else Icons.Filled.History,
                                contentDescription = null,
                                tint = if (s.isBookmark) extras.primary else extras.icon,
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    s.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = extras.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    s.url,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = extras.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            // ---------- Arc-style downloads pill --------------------------------
            // While anything is downloading, a small floating pill rides the
            // page's bottom-start corner: the one-glance answer to "is it
            // still going?" without leaving the page. Tapping it jumps to the
            // Downloads screen, where the full controls (pause/resume/cancel)
            // live — the pill itself never hosts a control, so the page keeps
            // every tap the pill does not explicitly claim.
            DownloadsMiniPill(
                downloads = viewModel.downloads,
                onOpenDownloads = onOpenDownloads
            )
        }
    }
}

/**
 * The floating one-glance downloads indicator (Arc-style).
 *
 * WHY A PILL AND NOT A TOAST. A toast dies and cannot be revisited; a
 * notification leaves the app. The pill stays for the whole transfer and
 * disappears on its own once nothing is RUNNING/QUEUED — present while it
 * is useful, gone when it is not.
 *
 * Material is the LIVE rows (the ViewModel's Room flow), so the percent
 * ticks in place. One line: the top-most active download's name and
 * percent (or "N downloads" when more than one runs — the count is the
 * glanceable fact there, a carousel is not). Failed/finished rows never
 * appear here; their home is the Downloads screen.
 */
@Composable
private fun DownloadsMiniPill(
    downloads: List<com.roombrowser.data.db.DownloadEntity>,
    onOpenDownloads: () -> Unit
) {
    val extras = LocalRoomExtras.current
    val haptics = rememberRoomHaptics()
    // The active set, in list order (newest first — the repo returns that).
    val active = remember(downloads) {
        downloads.filter {
            it.status == com.roombrowser.data.repo.DownloadStatus.RUNNING.name ||
                it.status == com.roombrowser.data.repo.DownloadStatus.QUEUED.name ||
                it.status == com.roombrowser.data.repo.DownloadStatus.PAUSED.name
        }
    }
    AnimatedVisibility(
        visible = active.isNotEmpty(),
        enter = fadeIn(tween(RoomMotion.FADE_MS)) + slideInVertically(
            initialOffsetY = { it / 2 }, animationSpec = tween(RoomMotion.FADE_MS)
        ),
        exit = fadeOut(tween(RoomMotion.FADE_MS)) + slideOutVertically(
            targetOffsetY = { it / 2 }, animationSpec = tween(RoomMotion.FADE_MS)
        )
    ) {
        val lead = active.first()
        val percent = com.roombrowser.domain.download.DownloadFormat.percent(
            lead.downloadedBytes, lead.totalBytes
        )
        val label = when {
            active.size > 1 -> "${active.size} downloads"
            percent != null -> "${lead.fileName.take(18)} · $percent%"
            else -> lead.fileName.take(18)
        }
        Row(
            Modifier
                .padding(start = 12.dp, bottom = 10.dp)
                .clip(RoundedCornerShape(50))
                .background(extras.background.copy(alpha = 0.96f))
                .border(1.dp, extras.border, RoundedCornerShape(50))
                .heightIn(min = 48.dp)
                .clickable {
                    haptics.tick()
                    onOpenDownloads()
                }
                .semantics { contentDescription = "Downloads in progress" }
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Filled.Download,
                contentDescription = null,
                tint = extras.primary,
                modifier = Modifier.size(15.dp)
            )
            Spacer(Modifier.width(7.dp))
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = extras.textPrimary,
                maxLines = 1
            )
        }
    }
}

/**
 * Calls [onDoubleTap] on the second UP of two taps in the view's double-tap
 * window and slop. Nothing is consumed, and firing on the up (after the
 * field has placed its caret) is what makes the selection stick.
 */
private suspend fun PointerInputScope.detectDoubleTap(onDoubleTap: () -> Unit) {
    awaitPointerEventScope {
        var lastDownTime = 0L
        var lastDownPosition = Offset.Zero
        var secondDownTime = 0L
        while (true) {
            val event = awaitPointerEvent()
            for (change in event.changes) {
                if (change.changedToDownIgnoreConsumed()) {
                    val isSecondTap = lastDownTime != 0L &&
                        change.uptimeMillis - lastDownTime <= viewConfiguration.doubleTapTimeoutMillis &&
                        (change.position - lastDownPosition).getDistance() <= viewConfiguration.touchSlop
                    lastDownTime = change.uptimeMillis
                    lastDownPosition = change.position
                    secondDownTime = if (isSecondTap) change.uptimeMillis else 0L
                } else if (
                    secondDownTime != 0L &&
                    change.changedToUpIgnoreConsumed() &&
                    change.uptimeMillis - secondDownTime <= viewConfiguration.longPressTimeoutMillis
                ) {
                    secondDownTime = 0L
                    onDoubleTap()
                }
            }
        }
    }
}

/**
 * Error pages (spec section 52): No Internet / SSL / DNS / generic.
 */
@Composable
private fun ErrorPage(
    error: PageError,
    onRetry: () -> Unit
) {
    val context = LocalContext.current
    val extras = LocalRoomExtras.current
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        val (title, message) = when (error) {
            is PageError.NoInternet ->
                "No Internet" to "This device is not online. Check Wi-Fi or mobile data, then try again."
            is PageError.Unreachable ->
                "Site Unreachable" to "Your connection is working, but this site did not answer. It may be down right now, or this network may be blocking it."
            is PageError.Ssl ->
                "Connection Not Secure" to (error.message + " " + CertificateNotice.WHY)
            is PageError.DnsFailure ->
                "DNS Resolution Failed" to "Your connection is working, but this site's address could not be resolved. A private DNS setting or a Wi-Fi sign-in page may be in the way."
            is PageError.Generic -> "Page Problem" to (error.message ?: "The page could not be loaded.")
        }
        Box(
            Modifier
                .size(64.dp)
                .clip(RoomCardShape)
                .background(extras.surfaceAlt),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Filled.WarningAmber,
                contentDescription = null,
                tint = extras.primary,
                modifier = Modifier.size(32.dp)
            )
        }
        Spacer(Modifier.height(20.dp))
        Text(title, style = MaterialTheme.typography.headlineSmall, color = extras.textPrimary)
        Spacer(Modifier.height(10.dp))
        Text(
            message,
            style = MaterialTheme.typography.bodyMedium,
            color = extras.textSecondary,
            modifier = Modifier.padding(horizontal = 8.dp)
        )
        if (error is PageError.Ssl) {
            Spacer(Modifier.height(16.dp))
            CertificateBlock(error.certificate)
            Spacer(Modifier.height(12.dp))
            Text(
                CertificateNotice.TRUST_HINT,
                style = MaterialTheme.typography.bodySmall,
                color = extras.textSecondary,
                modifier = Modifier.padding(horizontal = 8.dp)
            )
        }
        Spacer(Modifier.height(24.dp))
        Button(onClick = onRetry) { Text("Try Again") }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = {
            runCatching { context.openWirelessSettings() }
        }) { Text("Network Settings") }
    }
}

/**
 * The certificate the connection presented, or the sentence saying the engine
 * did not report one. Drawn only on the certificate error page — see
 * [CertificateNotice] for why those two shapes are never merged.
 */
@Composable
private fun CertificateBlock(certificate: EngineCertificate?) {
    val extras = LocalRoomExtras.current
    val rows = CertificateNotice.rows(certificate)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoomCardShape)
            .background(extras.surfaceAlt)
            .padding(12.dp)
    ) {
        if (rows.isEmpty()) {
            Text(
                CertificateNotice.NOT_REPORTED,
                style = MaterialTheme.typography.bodySmall,
                color = extras.textSecondary
            )
            return@Column
        }
        rows.forEach { row ->
            Text(
                row.label,
                style = MaterialTheme.typography.labelSmall,
                color = extras.textSecondary
            )
            Text(
                row.value,
                style = MaterialTheme.typography.bodySmall,
                color = extras.textPrimary
            )
            Spacer(Modifier.height(6.dp))
        }
    }
}

private fun android.content.Context.openWirelessSettings() {
    startActivity(
        android.content.Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    )
}

@Composable
private fun EngineViewHost(viewModel: BrowserViewModel) {
    // Pull-to-refresh, Chrome's most-used page gesture after scrolling. The
    // engine host is a View-world interop, and a WebView emits no Compose
    // nested-scroll signals for a Compose pull-to-refresh to listen to, so the
    // container is the View one: SwipeRefreshLayout carries the FrameLayout,
    // and decides scroll-up reachability through the WebView's own state
    // (onChildScrollUpCallback below — without it the gesture would swallow
    // every upward scroll of the page).
    //
    // Refresh = reload(), the toolbar's own reload, not a loadUrl(url): reload
    // keeps history, scroll position and form state the way a pull-to-refresh
    // is expected to. The indicator holds the profile accent. The spinner is
    // NOT driven from the outside: writing swipe.isRefreshing on every load
    // state tick fought the widget's own reset logic (it clears itself when a
    // refresh completes), and a write that lands after the widget's reset
    // re-arms a spinner nobody can dismiss — the engine's own LoadingBar
    // already shows load progress.
    //
    // THE TREE-OWNER PLUMBING is load-bearing. AndroidView injects the
    // Compose tree owners (lifecycle, view model store, saved state) into the
    // view it returns — the SwipeRefreshLayout here — but NOT into children
    // added to it afterwards by hand, and the engine attaches its WebView to
    // the inner FrameLayout exactly that way (attachTo below). A WebView that
    // reaches the window without a ViewTreeLifecycleOwner does not load:
    // the androidx.webkit pieces the engine wires (profile data-directory
    // binding, the proxy controller) sit behind those owners, and every
    // navigation simply never starts — no request, no error, a blank surface
    // (E2E run 48768598573: the mock server recorded NOTHING for any test,
    // while the suites that attach the WebView straight into a bare
    // FrameLayout stayed green). Copying the owners from the SwipeRefreshLayout
    // into the FrameLayout before the first attach restores the same
    // environment the WebView had when the FrameLayout itself was the root.
    val extras = LocalRoomExtras.current
    val accent = extras.primary.toArgb()
    AndroidView(
        factory = { context ->
            androidx.swiperefreshlayout.widget.SwipeRefreshLayout(context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setColorSchemeColors(accent)
                setOnRefreshListener { viewModel.reload() }
                val frame = FrameLayout(context).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                // The owners the SwipeRefreshLayout itself received from
                // AndroidView, handed down to the container the WebView will
                // actually live in — set BEFORE addView, so the child is born
                // into a tree that already answers them. These are View
                // EXTENSION functions (androidx.lifecycle / androidx.savedstate
                // @JvmName files — the import form is how androidx itself
                // calls them): the receiver is this SwipeRefreshLayout, so no
                // explicit view argument.
                setViewTreeLifecycleOwner(findViewTreeLifecycleOwner())
                setViewTreeViewModelStoreOwner(findViewTreeViewModelStoreOwner())
                setViewTreeSavedStateRegistryOwner(findViewTreeSavedStateRegistryOwner())
                addView(frame)
                // Scroll-up reachability is the ENGINE's, not this container's:
                // SwipeRefreshLayout's own canChildScrollUp() would consult
                // mTarget — the FrameLayout, a plain container that never
                // scrolls — and answer false forever, arming the gesture over
                // every page scroll. The callback receives mTarget, so look
                // one level down: whatever view the engine attached (a View
                // method — no engine type named here, see EngineBoundaryTest)
                // knows whether its content is scrolled up. Empty container =
                // no page yet = pull-to-refresh is exactly what should fire.
                setOnChildScrollUpCallback { _, child ->
                    val group = child as? ViewGroup
                    group != null && (0 until group.childCount).any {
                        group.getChildAt(it).canScrollVertically(-1)
                    }
                }
            }
        },
        update = { swipe ->
            // THE CIRCLE VIEW IS CHILD 0. SwipeRefreshLayout's constructor
            // calls createProgressView(), which addView(mCircleView)s the
            // spinner BEFORE the factory ever adds the engine frame — so the
            // frame is child 1, and the original getChildAt(0) here returned
            // the CircleImageView. Casting THAT to FrameLayout threw a
            // ClassCastException inside the AndroidView update callback on
            // every recomposition, killing the ':browser' activity before the
            // engine could come up (CI runs 794-799: every engine suite red
            // with the mock server never seeing a single request, while the
            // suites that attach into their own bare FrameLayout stayed
            // green). Locate the frame by TYPE, not by index, and skip the
            // attach when it is absent (teardown): a lambda return is
            // prohibited in the update block, so the null case falls through
            // as a no-op.
            (0 until swipe.childCount)
                .map { swipe.getChildAt(it) }
                .filterIsInstance<FrameLayout>()
                .firstOrNull()
                ?.also { frame ->
                    // Swap-in semantics for the ACTIVE tab's engine.
                    // Attaching and detaching is the ENGINE's business —
                    // GeckoView requires its session to be released before
                    // another is attached, and a bare addView/removeView
                    // cannot express that — so the host hands the swap to
                    // the ViewModel, which goes through the facade. This
                    // runs on EVERY engine swap (activeSession is Compose
                    // state), even when pageState alone would not have
                    // recomposed, and it also fires the navigation/restore
                    // queued while the engine had no parent (see
                    // BrowserViewModel.runWhenAttached).
                    viewModel.attachActiveSessionTo(frame)
                }
        },
        onRelease = { swipe ->
            viewModel.detachAttachedSession()
            swipe.removeAllViews()
        },
        modifier = Modifier.fillMaxSize()
    )
}

@Composable
private fun Homepage(
    viewModel: BrowserViewModel,
    onOpenPrivacyDashboard: () -> Unit,
    onOmniSubmit: (String) -> Unit
) {
    val settings = viewModel.profileSettings()
    val extras = LocalRoomExtras.current
    val greeting = remember {
        val hour = SimpleDateFormat("HH", Locale.getDefault()).format(Date()).toInt()
        when {
            hour < 5 -> "Good night"
            hour < 12 -> "Good morning"
            hour < 18 -> "Good afternoon"
            else -> "Good evening"
        }
    }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Master switch over every homepage block. The private-tab notice
        // below stays outside it: that is a safety message, not start-page content.
        if (settings.homepageEnabled) {
            if (settings.showClock) {
                // GNOME.org's hero: the display weight (800) IS the visual
                // signature, paired with the site's geometric triangle motif
                // drawn in the accent at ~10% opacity — calm, airy, playful.
                Box(Modifier.fillMaxWidth()) {
                    GnomeTriangles(
                        Modifier
                            .align(Alignment.TopEnd)
                            .size(120.dp)
                    )
                    Text(
                        greeting,
                        style = MaterialTheme.typography.displaySmall,
                        color = extras.textPrimary,
                        modifier = Modifier.padding(bottom = 20.dp)
                    )
                }
                Spacer(Modifier.height(4.dp))
            }
        }
        if (viewModel.pageState.isPrivate) {
            RoomCard {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Filled.Shield,
                            contentDescription = null,
                            tint = extras.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Private tab", style = MaterialTheme.typography.titleMedium, color = extras.textPrimary)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "No browsing history will be saved for this tab. Session cookies are cleared when private tabs close (subject to platform limitations — see PRIVACY.md).",
                        style = MaterialTheme.typography.bodyMedium,
                        color = extras.textSecondary
                    )
                }
            }
            Spacer(Modifier.height(20.dp))
        }

        if (settings.homepageEnabled) {
            if (settings.showPrivacyStats) {
                val stats = viewModel.privacyStats
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StatTile(
                        value = (stats[StatCategories.AD] ?: 0).toString(),
                        label = "ads blocked",
                        modifier = Modifier.weight(1f)
                    )
                    StatTile(
                        value = ((stats[StatCategories.TRACKER] ?: 0) + (stats[StatCategories.CROSS_SITE_TRACKER] ?: 0)).toString(),
                        label = "trackers blocked",
                        modifier = Modifier.weight(1f)
                    )
                    StatTile(
                        value = (stats[StatCategories.HTTPS_UPGRADE] ?: 0).toString(),
                        label = "HTTPS upgrades",
                        modifier = Modifier.weight(1f)
                    )
                }
                TextButton(onClick = onOpenPrivacyDashboard) { Text("Privacy Dashboard") }
                Spacer(Modifier.height(20.dp))
            }

            if (settings.homepageShortcuts.isNotEmpty()) {
                Text(
                    "Quick Access",
                    style = MaterialTheme.typography.labelMedium,
                    color = extras.primary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp)
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    settings.homepageShortcuts.take(4).forEach { url ->
                        val host = UrlIntelligence.hostOf(url) ?: url
                        val tileInteraction = remember { MutableInteractionSource() }
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .pressScale(tileInteraction, extras.reducedMotion)
                                .clip(RoomCardShape)
                                .clickable(
                                    interactionSource = tileInteraction,
                                    indication = null
                                ) { viewModel.loadUrl(url) }
                                .padding(6.dp)
                        ) {
                            Box(
                                Modifier
                                    .size(54.dp)
                                    .clip(CircleShape)
                                    .background(extras.surfaceAlt)
                                    .border(0.5.dp, extras.border, CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    host.substringBefore('.').take(1).uppercase(),
                                    style = MaterialTheme.typography.titleLarge,
                                    color = extras.primary
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                host.substringBefore('.'),
                                style = MaterialTheme.typography.labelMedium,
                                color = extras.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            if (settings.showRecentSites && viewModel.recentHistory.isNotEmpty()) {
                Spacer(Modifier.height(20.dp))
                Text(
                    "Recent",
                    style = MaterialTheme.typography.labelMedium,
                    color = extras.primary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 6.dp)
                )
                viewModel.recentHistory.take(5).forEach { item ->
                    val rowInteraction = remember { MutableInteractionSource() }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .pressScale(rowInteraction, extras.reducedMotion)
                            // The one card radius, like every other row surface in
                            // the app — this was a hardcoded 14dp, the odd one out
                            // against the library rows and the quick-access tiles.
                            .clip(RoomCardShape)
                            .clickable(
                                interactionSource = rowInteraction,
                                indication = null
                            ) { viewModel.loadUrl(item.url) }
                            .padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(extras.surfaceAlt),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                (item.title.ifBlank { item.url }).take(1).uppercase(),
                                style = MaterialTheme.typography.labelLarge,
                                color = extras.primary
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(
                            item.title.ifBlank { item.url },
                            style = MaterialTheme.typography.bodyMedium,
                            color = extras.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

/**
 * The GNOME.org geometric motif: a corner of upright triangles in the
 * accent color at the site's ~10.8% pattern opacity. Purely decorative
 * (contentDescription null), drawn with Canvas paths, never interactive.
 */
@Composable
private fun GnomeTriangles(modifier: Modifier) {
    val extras = LocalRoomExtras.current
    Canvas(modifier) {
        val accent = extras.primary.copy(alpha = 0.108f)
        val unit = size.minDimension / 6f
        var y = 0f
        var row = 0
        while (y < size.height) {
            var x = 0f
            repeat(row + 1) { _ ->
                val path = Path().apply {
                    moveTo(x, y + unit)
                    lineTo(x + unit / 2f, y)
                    lineTo(x + unit, y + unit)
                    close()
                }
                drawPath(path, color = accent)
                x += unit
            }
            y += unit * 0.72f
            row++
        }
    }
}

/**
 * The URL a page error was raised FOR.
 *
 * The error surface renders ABOVE the page surface, so whose failure it is
 * decides whether the screen is telling the truth: an error whose URL is not
 * the active tab's belongs to a tab no longer in front (see
 * BrowserViewModel.openNewTab/selectTab, which clear it).
 */
private fun PageError.urlOrNull(): String = when (this) {
    is PageError.NoInternet -> url
    is PageError.Unreachable -> url
    is PageError.Ssl -> url
    is PageError.DnsFailure -> url
    is PageError.Generic -> url
}
