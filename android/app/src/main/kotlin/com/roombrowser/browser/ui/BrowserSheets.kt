package com.roombrowser.browser.ui

import android.content.Intent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddToHomeScreen
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.FindInPage
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Password
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.QuestionAnswer
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SafetyCheck
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Tab
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.roombrowser.browser.BrowserViewModel
import com.roombrowser.domain.model.LanguagePresets
import com.roombrowser.domain.model.ProfileId
import com.roombrowser.domain.translate.PageTranslate
import com.roombrowser.qr.QrCodeGenerator
import com.roombrowser.ui.common.GlassBar
import com.roombrowser.ui.common.LocalRoomExtras
import com.roombrowser.ui.common.pressScale
import com.roombrowser.ui.common.ProfileAvatar
import com.roombrowser.ui.common.RoomBottomSheetShape
import com.roombrowser.ui.common.RoomMotion
import com.roombrowser.ui.common.RoomSheetHeader
import com.roombrowser.ui.common.rememberRoomHaptics
import kotlinx.coroutines.launch

/**
 * Floating browser bottom toolbar (glass bar, themed navBar color,
 * tab-count badge) + the redesigned action sheets. All colors follow the
 * per-profile theme.
 *
 * Modern navigation bar: Switch profile / Reload / AI Agent / Tabs /
 * Wallet / More — 6 × 48dp touch targets. Web-history Back/Forward
 * moved UP into the Page Actions sheet as a horizontal circle row
 * (Brave-style), keeping the bar lean while the back/forward affordance
 * stays one tap away.
 *
 * The reload slot doubles as a STOP control while a page is loading
 * (the standard browser pattern), and greys out on the start page
 * where there is nothing to reload. The slot's previous home beside
 * the omnibox was removed so reload has ONE home, not two.
 *
 * The agent slot is UNCONDITIONAL: the pill setting only governs the
 * floating pill, never this button. A slot that swaps identity with a
 * setting was worse than one that is predictable — the agent now has a
 * permanent seat between Reload and Tabs, and the pill (when enabled)
 * is a second, floating way in.
 */
@Composable
fun BrowserBottomBar(
    viewModel: BrowserViewModel,
    onOpenTabs: () -> Unit,
    onOpenAgent: () -> Unit,
    onShowPageActions: () -> Unit,
    onShowQuickSwitcher: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val extras = LocalRoomExtras.current
    val haptics = rememberRoomHaptics()
    val page = viewModel.pageState
    GlassBar(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Switch profile — the most identity-defining action a browser
            // can take, now first under the thumb. Back/Forward live one
            // tap away in the Page Actions sheet's horizontal circle row.
            IconButton(
                onClick = {
                    haptics.tick()
                    onShowQuickSwitcher()
                },
                modifier = Modifier.semantics { contentDescription = "Switch profile" }
            ) {
                Icon(
                    Icons.Filled.Person,
                    contentDescription = null,
                    tint = extras.icon
                )
            }
            // Reload — becomes Stop while a page is loading; disabled on
            // the start page (nothing to reload there). The slot is always
            // reload/stop now the agent left the bar (the pill is the
            // agent's home; pill off falls back to the Page Actions sheet's
            // "AI Agents" row, not to stealing a navigation slot).
            IconButton(
                onClick = {
                    haptics.tick()
                    if (page.loading) viewModel.stopLoading() else viewModel.reload()
                },
                enabled = !page.isHomepage,
                modifier = Modifier.semantics {
                    contentDescription = if (page.loading) "Stop loading" else "Reload page"
                }
            ) {
                // Crossfade between Stop and Reload instead of a hard glyph
                // swap. Finite 160ms both ways, so UiAutomator's
                // waitForIdle still settles; the descs stay on the button.
                AnimatedContent(
                    targetState = page.loading,
                    transitionSpec = {
                        fadeIn(tween(RoomMotion.FADE_MS)) togetherWith
                            fadeOut(tween(RoomMotion.FADE_MS))
                    },
                    label = "refreshStop"
                ) { loading ->
                    Icon(
                        if (loading) Icons.Filled.Close else Icons.Filled.Refresh,
                        contentDescription = null,
                        tint = if (page.isHomepage) extras.icon.copy(alpha = 0.35f) else extras.icon
                    )
                }
            }
            // The agent's permanent seat: pill on or off, this button is
            // always here — one predictable tap to the panel straight from
            // the bar, independent of the floating pill's setting.
            IconButton(
                onClick = {
                    haptics.tick()
                    onOpenAgent()
                },
                modifier = Modifier.semantics { contentDescription = "Open Room Agent" }
            ) {
                Icon(
                    Icons.Filled.AutoAwesome,
                    contentDescription = null,
                    tint = extras.icon
                )
            }
            // Tabs with live count badge
            Box {
                IconButton(
                    onClick = {
                        haptics.tick()
                        onOpenTabs()
                    },
                    modifier = Modifier.semantics { contentDescription = "Open tab grid" }
                ) {
                    Icon(Icons.Filled.Tab, contentDescription = null, tint = extras.icon)
                }
                if (viewModel.tabs.isNotEmpty()) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 4.dp, end = 4.dp)
                            .size(16.dp)
                            .clip(CircleShape)
                            .background(extras.primary),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            viewModel.tabs.size.coerceAtMost(99).toString(),
                            color = extras.onButton,
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }
            // The wallet, which used to be buried under Settings. Sharing did
            // not lose its slot: the Page Actions sheet still has a Share row,
            // and a bar this wide has to spend its six targets on the things a
            // user reaches for mid-page rather than on one already one tap
            // away. The wallet has no other entry point.
            IconButton(
                onClick = {
                    haptics.tick()
                    WalletActivity.launch(
                        context,
                        profileId = viewModel.profileId.value,
                        profileName = viewModel.profile.name
                    )
                },
                modifier = Modifier.semantics { contentDescription = "Wallet" }
            ) {
                Icon(
                    Icons.Filled.AccountBalanceWallet,
                    contentDescription = null,
                    tint = extras.icon
                )
            }
            IconButton(
                onClick = {
                    haptics.tick()
                    onShowPageActions()
                },
                modifier = Modifier.semantics { contentDescription = "Page actions and settings" }
            ) {
                Icon(Icons.Filled.MoreHoriz, contentDescription = null, tint = extras.icon)
            }
        }
    }
}

/** Page actions sheet (long-press / menu per spec section 37). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PageActionsSheet(
    viewModel: BrowserViewModel,
    onDismiss: () -> Unit,
    onShowFindBar: () -> Unit,
    onTranslate: () -> Unit,
    onShowQr: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenProfileSettings: () -> Unit,
    onOpenWhatsMyIp: () -> Unit,
    onOpenGoogleSignInCheck: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenAgent: () -> Unit,
    onOpenAiTasks: () -> Unit,
    onOpenAgentSettings: () -> Unit,
    onOpenAgentSessions: () -> Unit,
    onOpenPageAssistant: () -> Unit,
    onOpenBookmarks: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenMacro: () -> Unit,
    onToggleMacroRecording: () -> Unit,
    onOpenNotes: () -> Unit,
    onOpenTwoFactor: () -> Unit,
    onOpenPasswords: () -> Unit,
    onShowQuickSwitcher: () -> Unit,
    onShowShields: () -> Unit = {},
    onOpenDeveloperTools: () -> Unit = {}
) {
    val context = LocalContext.current
    ModalBottomSheet(onDismissRequest = onDismiss, shape = RoomBottomSheetShape) {
        Column(
            Modifier
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState())
        ) {
            RoomSheetHeader("Page Actions")
            // Horizontal circle row — Brave-style quick actions. Back and
            // Forward (web history) live here now they left the bottom bar;
            // Reload mirrors the bottom-bar slot; Share mirrors the list
            // below. Icon-only 48dp chips — no text labels (they clipped on
            // narrow screens), the label lives in the semantics desc.
            CircleActionRow(
                viewModel = viewModel,
                context = context,
                onDismiss = onDismiss
            )
            SheetSectionLabel("Tabs")
            SheetAction(Icons.Filled.Add, "New tab") { viewModel.loadUrl("about:home", newTab = true); onDismiss() }
            SheetAction(Icons.Filled.Lock, "New private tab") { viewModel.startPrivateTab(); onDismiss() }

            // The profile's own stores. Notes, 2FA and Passwords are the three
            // surfaces the vault owns; Bookmarks/Downloads/History are the
            // libraries the engine fills. They were scattered top and bottom of
            // this sheet before, with Passwords reachable only from settings.
            SheetSectionLabel("Your data")
            SheetAction(Icons.Filled.StarBorder, "Bookmarks") { onOpenBookmarks(); onDismiss() }
            SheetAction(Icons.Filled.History, "History") { onOpenHistory(); onDismiss() }
            SheetAction(Icons.Filled.Download, "Downloads") { onOpenDownloads(); onDismiss() }
            // Macro sits directly above Notes, per the owner's menu spec:
            // one row opens the library, one starts a recording on the
            // active tab (disabled on the homepage — there is no page to
            // probe there, and the recorder says so itself when refused).
            SheetAction(Icons.Filled.AutoAwesome, "Macro") { onOpenMacro() }
            SheetAction(
                Icons.Filled.FiberManualRecord,
                if (viewModel.macroRecordState == com.roombrowser.browser.macro.MacroRecordState.IDLE)
                    "Record macro" else "Macro recording: controls in the bar"
            ) { onToggleMacroRecording(); onDismiss() }
            SheetAction(Icons.Filled.Description, "Notes") { onOpenNotes() }
            SheetAction(Icons.Filled.Password, "2FA Management") { onOpenTwoFactor() }
            SheetAction(Icons.Filled.Key, "Passwords") { onOpenPasswords() }

            SheetSectionLabel("This page")
            SheetAction(Icons.Filled.FindInPage, "Find in page") { onShowFindBar() }
            SheetAction(Icons.Filled.Language, "Translate") { onTranslate() }
            SheetAction(Icons.Filled.VolumeUp, "Read aloud") {
                viewModel.startReadAloud()
                onDismiss()
            }
            SheetAction(Icons.Filled.DesktopWindows, if (viewModel.pageState.desktopMode) "Desktop site: ON" else "Desktop site: OFF") {
                viewModel.toggleDesktopMode(); onDismiss()
            }
            SheetAction(Icons.Filled.MenuBook, "Reader mode") { viewModel.enterReaderMode(); onDismiss() }
            SheetAction(
                Icons.Filled.Star,
                if (viewModel.bookmarks.any { it.url == viewModel.pageState.url }) "Remove bookmark" else "Add bookmark"
            ) { viewModel.toggleBookmark(); onDismiss() }
            SheetAction(Icons.Filled.PictureAsPdf, "Save page as PDF") {
                viewModel.savePageAsPdf()
                onDismiss()
            }
            SheetAction(Icons.Filled.QrCodeScanner, "QR: share this page as code") { onShowQr() }
            SheetAction(Icons.Filled.Share, "Share") {
                val url = viewModel.pageState.url
                if (url != "about:home") {
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, url)
                    }
                    context.startActivity(Intent.createChooser(share, "Share link"))
                }
                onDismiss()
            }
            SheetAction(Icons.Filled.AddToHomeScreen, "Add to Home screen") {
                addShortcutToHomeScreen(context, viewModel)
                onDismiss()
            }
            SheetAction(Icons.Filled.SafetyCheck, "Shields") { onDismiss(); onShowShields() }

            // Developer Tools reads the live engine session, and a private
            // tab's session is precisely what must not be inspectable — so the
            // row is absent there rather than disabled, and no inspector is
            // ever created for one.
            if (!viewModel.pageState.isPrivate) {
                SheetSectionLabel("Developer")
                SheetAction(Icons.Filled.Build, "Developer tools") { onOpenDeveloperTools(); onDismiss() }
            }

            SheetSectionLabel("Appearance")
            SheetAction(Icons.Filled.Palette, "Theme studio") {
                com.roombrowser.theme.ui.ThemeStudioActivity.launch(
                    context, viewModel.profileId.value
                )
                onDismiss()
            }

            SheetSectionLabel("AI Agent")
            SheetAction(Icons.Filled.AutoAwesome, "AI Agents") { onOpenAgent() }
            SheetAction(Icons.Filled.Schedule, "AI Tasks") { onOpenAiTasks() }
            // The parenthetical "(providers & models)" is gone on purpose:
            // this row sits directly under "AI Agents" in the same section,
            // so the suffix was repeating the section, widening the row and
            // wrapping the label on a narrow screen — for no information.
            SheetAction(Icons.Filled.SmartToy, "AI Agent Settings") { onOpenAgentSettings() }
            SheetAction(Icons.Filled.Forum, "AI Agent chats") { onOpenAgentSessions() }
            // "Ask this page": a one-shot assistant grounded in THIS page's
            // own text — summarize, key points, plain-language explain,
            // translate, or a free-form question. It rides the same provider
            // the Room Agent uses; with none configured the sheet says so
            // and offers the setup doors instead of guessing.
            SheetAction(Icons.Filled.QuestionAnswer, "Ask this page") { onOpenPageAssistant() }

            SheetSectionLabel("Settings")
            SheetAction(Icons.Filled.Settings, "Browser settings") { onOpenSettings() }
            SheetAction(Icons.Filled.Person, "Profile settings") { onOpenProfileSettings() }
            SheetAction(Icons.Filled.SwapHoriz, "Switch profile") { onShowQuickSwitcher(); onDismiss() }
            SheetAction(Icons.Filled.Public, "What's My IP") { onOpenWhatsMyIp() }
            SheetAction(Icons.Filled.Lock, "Google sign-in check") { onOpenGoogleSignInCheck() }
            SheetAction(Icons.Filled.Info, "About Room Browser") { onOpenAbout() }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** Real pinned-shortcut request via ShortcutManager (API 26+). */
private fun addShortcutToHomeScreen(context: android.content.Context, viewModel: BrowserViewModel) {
    runCatching {
        val url = viewModel.pageState.url
        if (url == "about:home") return
        val shortcutManager = context.getSystemService(android.content.pm.ShortcutManager::class.java)
        if (shortcutManager?.isRequestPinShortcutSupported == true) {
            val intent = Intent(context, com.roombrowser.browser.BrowserActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                putExtra(com.roombrowser.browser.BrowserActivity.EXTRA_PROFILE_ID, viewModel.profileId.value)
                putExtra(com.roombrowser.browser.BrowserActivity.EXTRA_INITIAL_URL, url)
            }
            val info = android.content.pm.ShortcutInfo.Builder(context, "site-${url.hashCode()}")
                .setShortLabel(viewModel.pageState.title.ifBlank { url }.take(10))
                .setIntent(intent)
                .build()
            shortcutManager.requestPinShortcut(info, null)
        }
    }
}

/**
 * Context sheet for a long-pressed link — Chrome's tap-hold menu.
 *
 * The material is [BrowserViewModel.linkMenu]: the engine's hit-test pair
 * (target URL + the image's own src when the hit involved a picture). The
 * sheet EXECUTES NOTHING directly — every choice re-enters through the
 * ViewModel's normal paths (loadUrl for the opens, download() for the saves,
 * clipboard for the copies), so the menu is material, not a new trust path.
 * The URL is shown in full (a truncated one is what a user clicks past).
 *
 * The platform hit test carries NO anchor text, so there is no "copy link
 * text" row: the only value the old one could offer was the URL wearing a
 * label it does not own.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LinkContextSheet(
    viewModel: BrowserViewModel,
    menu: BrowserViewModel.LinkMenu,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val extras = LocalRoomExtras.current
    val haptics = rememberRoomHaptics()
    fun close() { viewModel.linkMenu = null; onDismiss() }
    fun copyToClipboard(value: String) {
        val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        clipboard.setPrimaryClip(
            android.content.ClipData.newPlainText("link", value)
        )
    }
    ModalBottomSheet(onDismissRequest = { close() }, shape = RoomBottomSheetShape) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 16.dp)
        ) {
            RoomSheetHeader("Link options")
            // The full target URL — one line, ellipsized in the MIDDLE so both
            // ends of a long path stay readable (the start is the identity).
            Text(
                menu.url,
                style = MaterialTheme.typography.bodySmall,
                color = extras.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 6.dp)
            )
            SheetSectionLabel("Open")
            SheetAction(Icons.Filled.OpenInNew, "Open in new tab") {
                viewModel.loadUrl(menu.url, newTab = true); close()
            }
            SheetAction(Icons.Filled.Tab, "Open in background tab") {
                // The REAL background open: the tab lands in the strip, the
                // reading tab keeps the screen. This row used to call the
                // same loadUrl(newTab = true) the row above it did — a
                // foreground hijack wearing a background label.
                viewModel.openLinkInBackgroundTab(menu.url); close()
            }
            SheetAction(Icons.Filled.VisibilityOff, "Open in private tab") {
                viewModel.loadUrl(menu.url, newTab = true, isPrivate = true); close()
            }
            SheetSectionLabel("Copy")
            SheetAction(Icons.Filled.ContentCopy, "Copy link address") {
                copyToClipboard(menu.url); close()
            }
            SheetSectionLabel("More")
            SheetAction(Icons.Filled.Share, "Share link") {
                val share = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(android.content.Intent.EXTRA_TEXT, menu.url)
                }
                context.startActivity(android.content.Intent.createChooser(share, "Share link"))
                close()
            }
            SheetAction(Icons.Filled.Download, "Download link") {
                // The engine's own UA, not a fresh one: the fetch must present
                // the same identity as the page that offered it. Name from
                // the URL (a long-press carries no Content-Disposition).
                val name = com.roombrowser.browser.engine.DownloadEngine.guessFileName(
                    menu.url, null, ""
                )
                viewModel.download(
                    menu.url, name, "",
                    userAgent = null, contentLength = -1, referer = viewModel.pageState.url
                )
                close()
            }
            // The picture's own rows — the engine resolved the image slot
            // from the hit test (the anchor for a linked picture, the asset
            // for a bare one), not a file-extension guess. "Open image" only
            // when the asset is NOT already the menu's target, else it would
            // duplicate "Open in new tab" on a bare image.
            if (menu.image.isNotBlank() && menu.image != menu.url) {
                SheetSectionLabel("Image")
                SheetAction(Icons.Filled.Public, "Open image") {
                    viewModel.loadUrl(menu.image, newTab = true); close()
                }
                SheetAction(Icons.Filled.ContentCopy, "Copy image address") {
                    copyToClipboard(menu.image); close()
                }
                SheetAction(Icons.Filled.Download, "Save image") {
                    val name = com.roombrowser.browser.engine.DownloadEngine.guessFileName(
                        menu.image, null, ""
                    )
                    viewModel.download(
                        menu.image, name, "",
                        userAgent = null, contentLength = -1, referer = viewModel.pageState.url
                    )
                    close()
                }
            }
        }
    }
}

@Composable
private fun SheetSectionLabel(text: String) {
    val extras = LocalRoomExtras.current
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = extras.primary,
        modifier = Modifier.padding(start = 8.dp, top = 12.dp, bottom = 2.dp)
    )
}

@Composable
private fun SheetAction(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val extras = LocalRoomExtras.current
    val haptics = rememberRoomHaptics()
    // GNOME's press vocabulary: the whole row shrinks 4% under the finger
    // and springs back with the overshoot easing — no ripple in it.
    val interaction = remember { MutableInteractionSource() }
    Row(
        Modifier
            .fillMaxWidth()
            .pressScale(interaction, extras.reducedMotion)
            .clip(RoundedCornerShape((extras.radius * 0.7f).dp))
            .clickable(interactionSource = interaction, indication = null, enabled = enabled) {
                haptics.tick()
                onClick()
            }
            // Addressable + announced as one action (TalkBack reads the
            // label instead of raw child texts; UI tests target the row
            // itself, which carries the click action).
            .semantics { contentDescription = label }
            .padding(horizontal = 8.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(32.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(extras.primary.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = if (enabled) extras.primary else extras.textSecondary,
                modifier = Modifier.size(18.dp)
            )
        }
        Spacer(Modifier.width(14.dp))
        Text(
            label,
            style = MaterialTheme.typography.bodyLarge,
            color = if (enabled) extras.textPrimary else extras.textSecondary
        )
    }
}

/** Profile quick switcher (spec section 5). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileQuickSwitcherSheet(
    viewModel: BrowserViewModel,
    onDismiss: () -> Unit,
    onSwitch: (ProfileId) -> Unit
) {
    val extras = LocalRoomExtras.current
    val scope = rememberCoroutineScope()
    var showCreateDialog by remember { mutableStateOf(false) }
    // In-flight flag for the create. It lives HERE and not in the dialog
    // because this is where the launch and both of its outcomes are: a
    // failure has to re-arm the button so the user can fix the name and try
    // again, and only this scope knows when that happened.
    var creating by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onDismiss, shape = RoomBottomSheetShape) {
        Column(
            Modifier
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState())
        ) {
            RoomSheetHeader("Switch Profile")
            Text(
                "Switching closes the current browsing context completely before opening the next profile.",
                style = MaterialTheme.typography.bodyMedium,
                color = extras.textSecondary
            )
            Spacer(Modifier.height(12.dp))
            viewModel.allProfiles.forEach { profile ->
                val current = profile.id == viewModel.profileId
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape((extras.radius * 0.7f).dp))
                        .clickable(enabled = !current) { onSwitch(profile.id) }
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ProfileAvatar(profile.icon, profile.colorArgb, size = 38)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            profile.name + if (current) "  (current)" else "",
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (current) extras.primary else extras.textPrimary
                        )
                        Text(
                            "Switch to this profile",
                            style = MaterialTheme.typography.labelMedium,
                            color = extras.textSecondary
                        )
                    }
                }
            }
            // ---- Create New Profile (always the LAST action) ----------------
            // Create-then-switch: the new profile row exists (and the dialog
            // is closed) BEFORE onSwitch runs the profile-switch executor —
            // the current session is never torn down for a profile that
            // failed to materialize. On failure the dialog stays and a
            // snackbar explains.
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape((extras.radius * 0.7f).dp))
                    .clickable { showCreateDialog = true }
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(extras.primary.copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Filled.Add,
                        contentDescription = null,
                        tint = extras.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(
                        "Create New Profile",
                        style = MaterialTheme.typography.bodyLarge,
                        color = extras.textPrimary
                    )
                    Text(
                        "Add another profile and switch to it",
                        style = MaterialTheme.typography.labelMedium,
                        color = extras.textSecondary
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
    if (showCreateDialog) {
        QuickCreateProfileDialog(
            initialName = viewModel.suggestedProfileName(),
            creating = creating,
            onDismiss = { showCreateDialog = false; creating = false },
            onCreate = { name ->
                // Second guard behind the button's own `enabled`: a tap that
                // was already in flight when the recomposition landed must
                // not start a SECOND createProfileFromSwitcher. The
                // duplicate-name check inside it is not transactional, so two
                // concurrent creates can both pass it and leave two
                // identically named profiles racing the switch below.
                if (!creating) {
                    creating = true
                    scope.launch {
                        runCatching { viewModel.createProfileFromSwitcher(name) }
                            .onSuccess { created ->
                                creating = false
                                showCreateDialog = false
                                // EXISTING switch path — BrowserActivity.switchProfile
                                // runs the 7-step process-restart protocol.
                                onSwitch(created.id)
                            }
                            .onFailure { failure ->
                                // Snackbar + stay: the dialog remains open, the
                                // current profile/session is untouched, and the
                                // button re-arms for another attempt.
                                creating = false
                                viewModel.postMessage(failure.message ?: "Could not create profile")
                            }
                    }
                }
            }
        )
    }
}

/**
 * Minimal create dialog for the quick switcher: a name field only — icon and
 * color are picked automatically (the full editor lives on the main screen).
 *
 * [creating] is the owner's in-flight flag: the dialog stays on screen until
 * the suspend create returns, so the button has to go dead for that window.
 */
@Composable
private fun QuickCreateProfileDialog(
    initialName: String,
    creating: Boolean,
    onDismiss: () -> Unit,
    onCreate: (String) -> Unit
) {
    var name by remember { mutableStateOf(initialName) }
    val blank = name.isBlank()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New Profile") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Name") },
                singleLine = true,
                // The blank case used to be invisible: the button looked
                // armed and did nothing. Say so on the field instead.
                isError = blank,
                // The slot is passed unconditionally (empty when the name is
                // fine) rather than as a null: Material reserves the
                // supporting-text row for as long as the slot exists, so the
                // dialog keeps one height and the Create button does not jump
                // under the user's thumb the moment they type a first letter.
                supportingText = {
                    if (blank) {
                        Text("Enter a name for the new profile.")
                    }
                }
            )
        },
        confirmButton = {
            // Was `onClick = { if (name.isNotBlank()) onCreate(name.trim()) }`
            // with no `enabled`: a blank name made the button a silent no-op,
            // and because the dialog only closes once the suspend create has
            // returned, a second tap launched a second creation. Both guards
            // belong in `enabled`, where they are also visible to the user.
            Button(
                enabled = !blank && !creating,
                onClick = { onCreate(name.trim()) }
            ) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

/** Site privacy panel (spec section 11). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShieldsSheet(viewModel: BrowserViewModel, onDismiss: () -> Unit) {
    val shields = viewModel.shieldsState
    val extras = LocalRoomExtras.current
    var confirmClearSiteData by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onDismiss, shape = RoomBottomSheetShape) {
        Column(
            Modifier
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState())
        ) {
            RoomSheetHeader(shields.host.ifBlank { "Privacy Shield" })
            com.roombrowser.ui.common.RoomCard {
                Column(Modifier.padding(14.dp)) {
                    ShieldStat("Ads blocked", shields.adsBlocked)
                    ShieldStat("Trackers blocked", shields.trackersBlocked)
                    ShieldStat("HTTPS upgrades", shields.httpsUpgrades)
                }
            }
            Spacer(Modifier.height(12.dp))
            TextButton(onClick = { viewModel.toggleShieldsForSite(!shields.shieldsDisabled) }) {
                Text(if (shields.shieldsDisabled) "Enable protection for this site" else "Disable protection for this site")
            }
            // PER-SITE, FOR REAL NOW. This row used to end in a whole-PROFILE
            // wipe and had to be worded as one; the engine's
            // clearSiteData(origin) closes that gap, so the button in the
            // per-site sheet finally does what its host and neighbours say.
            TextButton(onClick = { confirmClearSiteData = true }) {
                Text("Clear site data")
            }
            Text(
                "Clears the cookies and local storage of ${shields.host.ifBlank { "this site" }} only. " +
                    "Sign-ins on every other site in this profile stay. This site's IndexedDB and " +
                    "service workers are not removable per-site (the platform offers no API for them).",
                style = MaterialTheme.typography.bodySmall,
                color = extras.textSecondary,
                modifier = Modifier.padding(start = 12.dp, end = 8.dp, bottom = 4.dp)
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "JavaScript: ${if (viewModel.profileSettings().javascriptEnabled) "allowed by profile settings" else "blocked by profile settings"}",
                style = MaterialTheme.typography.bodyMedium,
                color = extras.textSecondary
            )
            TextButton(onClick = {
                viewModel.setSiteSetting { it.copy(jsEnabled = !(it.jsEnabled ?: viewModel.profileSettings().javascriptEnabled)) }
            }) { Text("Toggle JavaScript for this site") }
            TextButton(onClick = {
                viewModel.setSiteSetting { it.copy(cookiesBlocked = !(it.cookiesBlocked ?: false)) }
            }) { Text("Toggle cookies for this site") }
            Spacer(Modifier.height(24.dp))
        }
    }
    if (confirmClearSiteData) {
        com.roombrowser.main.ui.ConfirmDialog(
            title = "Clear data for this site?",
            text = "Clears ${shields.host.ifBlank { "this site" }}'s cookies and local " +
                "storage on this profile. You are signed out of THIS site only — every " +
                "other site keeps its sign-ins. To wipe the whole profile, use Profile " +
                "settings → Danger zone.",
            // NOT "Clear site data": that exact string is the sheet's own
            // button, and a distinct confirm label keeps the two separately
            // addressable for anything matching on text.
            confirmLabel = "Clear this site's data",
            onDismiss = { confirmClearSiteData = false },
            onConfirm = {
                viewModel.clearSiteDataForCurrentSite()
                confirmClearSiteData = false
            }
        )
    }
}

@Composable
private fun ShieldStat(label: String, value: Int) {
    val extras = LocalRoomExtras.current
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = extras.textSecondary, modifier = Modifier.weight(1f))
        Text("$value", style = MaterialTheme.typography.titleMedium, color = extras.primary)
    }
}

/** Find-in-page bar. */
@Composable
fun FindInPageBar(
    matches: Pair<Int, Int>?,
    onFind: (String) -> Unit,
    onNext: (String) -> Unit,
    onPrevious: (String) -> Unit,
    onClose: () -> Unit
) {
    val extras = LocalRoomExtras.current
    val haptics = rememberRoomHaptics()
    var query by remember { mutableStateOf("") }
    // The engine reports 0-based position; the label shows 1-based — "0/17"
    // reads as an error, "1/17" reads as where you are.
    val (activeMatch, matchCount) = matches ?: (0 to 0)
    Column(
        Modifier
            .fillMaxWidth()
            // Rendered at window top level (over the browser shell): stay
            // below the status bar and beside display cutouts.
            .windowInsetsPadding(
                WindowInsets.systemBars
                    .union(WindowInsets.displayCutout)
                    .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
            )
            .background(extras.surface.copy(alpha = 0.97f))
            .padding(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query,
                onValueChange = {
                    query = it
                    onFind(it)
                },
                placeholder = { Text("Find in page") },
                singleLine = true,
                // Zero matches IS an error state — the user is searching for
                // something the page does not contain, and every browser
                // marks that with the error color so the query can be fixed.
                isError = query.isNotBlank() && matchCount == 0,
                shape = RoundedCornerShape((extras.radius * 0.75f).dp),
                modifier = Modifier.weight(1f)
            )
            // "3/17": position and total, the answer every find bar owes.
            // Shown only once the engine has answered (matches != null):
            // "0/0" while a search is in flight would claim a miss that has
            // not been established.
            if (query.isNotBlank() && matches != null) {
                Text(
                    if (matchCount > 0) "${activeMatch + 1}/$matchCount" else "0/0",
                    style = MaterialTheme.typography.labelMedium,
                    color = extras.textSecondary,
                    modifier = Modifier.padding(horizontal = 8.dp)
                )
            }
            // Empty query has nothing to navigate between: the arrows stay
            // enabled-looking-but-dead otherwise, which reads as broken.
            IconButton(
                onClick = {
                    haptics.tick()
                    onPrevious(query)
                },
                enabled = query.isNotBlank()
            ) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Previous match", tint = extras.icon) }
            IconButton(
                onClick = {
                    haptics.tick()
                    onNext(query)
                },
                enabled = query.isNotBlank()
            ) { Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "Next match", tint = extras.icon) }
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, contentDescription = "Close find bar", tint = extras.icon) }
        }
    }
}

/**
 * Read-aloud bar: shows while the narrator is live, pauses/resumes the
 * engine, and stops it. The bar mirrors FindInPageBar's placement (window
 * top level, under the status bar) so both transient controls sit in one
 * predictable spot.
 */
@Composable
fun ReadAloudBar(
    state: com.roombrowser.browser.PageNarrator.State,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit
) {
    val extras = LocalRoomExtras.current
    val haptics = rememberRoomHaptics()
    Column(
        Modifier
            .fillMaxWidth()
            // Same top-level placement as the find bar: stay below the status
            // bar and beside display cutouts.
            .windowInsetsPadding(
                WindowInsets.systemBars
                    .union(WindowInsets.displayCutout)
                    .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
            )
            .background(extras.surface.copy(alpha = 0.97f))
            .padding(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Filled.VolumeUp,
                contentDescription = null,
                tint = extras.primary,
                modifier = Modifier.size(20.dp)
            )
            Text(
                // Chunk progress: the honest granularity TTS pause offers.
                // "3/17" reads the same way the find bar's count does, so the
                // two bars feel like one family.
                if (state.isPaused) "Paused — ${state.chunkIndex + 1}/${state.chunkCount}"
                else "Read aloud — ${state.chunkIndex + 1}/${state.chunkCount}",
                style = MaterialTheme.typography.bodyMedium,
                color = extras.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 10.dp)
            )
            IconButton(
                onClick = {
                    haptics.tick()
                    if (state.isPaused) onResume() else onPause()
                }
            ) {
                Icon(
                    if (state.isPaused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                    contentDescription = if (state.isPaused) "Resume reading aloud" else "Pause reading aloud",
                    tint = extras.icon
                )
            }
            IconButton(
                onClick = {
                    haptics.tick()
                    onStop()
                }
            ) {
                Icon(
                    Icons.Filled.Stop,
                    contentDescription = "Stop reading aloud",
                    tint = extras.icon
                )
            }
        }
    }
}

/** Translate dialog — opens the Google Translate wrapper in a new tab. */
@Composable
fun TranslateDialog(viewModel: BrowserViewModel, onDismiss: () -> Unit) {
    var target by remember { mutableStateOf(viewModel.profileSettings().translateTargetLanguage) }
    val pageUrl = viewModel.pageState.url
    // Read at composition: the new tab must inherit the CURRENT tab's privacy,
    // or a private page's address is written into a persisted normal tab.
    val isPrivate = viewModel.pageState.isPrivate
    // PageTranslate owns both the validity rule and the URL, so the button's
    // enabled state and the URL can never disagree. The field is validated by
    // the same LanguagePresets check the settings picker uses.
    val code = target.trim()
    val valid = LanguagePresets.isSupported(code)
    val translatable = PageTranslate.isTranslatable(pageUrl)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Translate this page?") },
        text = {
            Column {
                Text("Uses Google Translate's web wrapper. Some sites may not work.")
                if (!translatable) {
                    Spacer(Modifier.height(8.dp))
                    Text("This page has no address a translator can open. Load a web page first.")
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = target,
                    onValueChange = { target = it },
                    label = { Text("Target language code (e.g. id, en, ja)") },
                    singleLine = true,
                    isError = target.isNotEmpty() && !valid,
                    supportingText = {
                        if (target.isNotEmpty() && !valid) {
                            Text("Not a recognised language code.")
                        }
                    }
                )
            }
        },
        confirmButton = {
            Button(
                enabled = valid && translatable,
                onClick = {
                    PageTranslate.urlFor(pageUrl, code)?.let { url ->
                        viewModel.loadUrl(url, newTab = true, isPrivate = isPrivate)
                    }
                    onDismiss()
                }
            ) { Text("Translate") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

/** QR share dialog — shows a generated QR for the current page. */
@Composable
fun QrShareDialog(content: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("QR Code") },
        text = {
            // An AlertDialog body does not scroll on its own. In landscape,
            // or at a large font scale, the dialog is capped well below the
            // 240dp code plus its title and button row — the bottom of the
            // code was simply clipped off with no way to reach it.
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (content != "about:home") {
                    AndroidView(
                        factory = { ctx ->
                            android.widget.ImageView(ctx).apply {
                                setImageBitmap(QrCodeGenerator.generate(content, 512))
                            }
                        },
                        modifier = Modifier.size(240.dp)
                    )
                } else {
                    Text("Open a page first, then share it as a QR code.")
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}

/** Reader mode screen with typography controls. */
@Composable
fun ReaderScreen(
    content: BrowserViewModel.ReaderContent,
    onClose: () -> Unit
) {
    val extras = LocalRoomExtras.current
    var fontSize by remember { mutableFloatStateOf(16f) }
    // The reading surface used to be two hardcoded hexes (#FCF8F0 / #101014)
    // with `dark` starting at false, so reader mode opened bright cream on a
    // dark device and ignored the profile's Theme Studio spec entirely —
    // while the control row below it, styled from the real scheme, sat on
    // that foreign background. `dark` is now an OVERRIDE of the theme's own
    // mode rather than an absolute: left alone the page is the themed
    // background, flipped it is the scheme's inverseSurface, which Theme.kt
    // populates as the opposite-luminance surface of whatever palette is
    // active. Either way the colors come from the spec.
    var dark by remember { mutableStateOf(extras.dark) }
    var lineSpacing by remember { mutableFloatStateOf(1.4f) }
    val inverted = dark != extras.dark
    val pageColor = if (inverted) MaterialTheme.colorScheme.inverseSurface else extras.background
    val inkColor = if (inverted) MaterialTheme.colorScheme.inverseOnSurface else extras.textPrimary
    // No inverse counterpart exists for the secondary text role, so the
    // byline is derived from the ink it sits next to instead of the flat
    // Color.Gray it used to be — that gray was unreadable on a dark page.
    val bylineColor = if (inverted) inkColor.copy(alpha = 0.72f) else extras.textSecondary
    androidx.compose.foundation.layout.Box(
        Modifier
            .fillMaxSize()
            .background(pageColor)
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(
                    WindowInsets.systemBars.union(WindowInsets.displayCutout)
                )
                .verticalScroll(rememberScrollState())
                .padding(20.dp)
        ) {
            Text(
                content.title,
                style = MaterialTheme.typography.headlineSmall,
                color = inkColor
            )
            if (content.byline.isNotBlank()) {
                Text(
                    content.byline,
                    style = MaterialTheme.typography.labelMedium,
                    color = bylineColor
                )
            }
            Spacer(Modifier.height(12.dp))
            // Rendered as pre-formatted text: the extraction strips scripts/styles
            Text(
                text = content.html.replace(Regex("<[^>]+>"), " ")
                    .replace(Regex("\\s{2,}"), " ")
                    .trim(),
                fontSize = fontSize.sp,
                lineHeight = (fontSize * lineSpacing).sp,
                color = inkColor
            )
        }
        Row(
            Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(
                    WindowInsets.systemBars
                        .union(WindowInsets.displayCutout)
                        .only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
                )
                .padding(12.dp)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(onClick = { if (fontSize > 12f) fontSize -= 2f }) { Text("A-") }
            OutlinedButton(onClick = { if (fontSize < 28f) fontSize += 2f }) { Text("A+") }
            OutlinedButton(onClick = { dark = !dark }) { Text(if (dark) "Light" else "Dark") }
            OutlinedButton(onClick = { lineSpacing = if (lineSpacing < 1.8f) 1.8f else 1.4f }) { Text("Spacing") }
            Button(onClick = onClose) { Text("Exit") }
        }
    }
}

/**
 * Brave-style horizontal circle row at the top of [PageActionsSheet].
 *
 * Four quick actions — Back, Forward, Reload, Share — sit as 48dp tinted
 * icon-only chips (text labels clipped on narrow screens, so they went;
 * each chip keeps its label as the semantics contentDescription).
 * Back/Forward moved here from the bottom bar (replaced by profile-switch
 * + reload/stop there); Reload and Share mirror the bottom-bar slot and
 * the list row below. Each chip is addressable as one action so TalkBack
 * and UI tests target it directly.
 */
@Composable
private fun CircleActionRow(
    viewModel: BrowserViewModel,
    context: android.content.Context,
    onDismiss: () -> Unit
) {
    val extras = LocalRoomExtras.current
    val haptics = rememberRoomHaptics()
    val page = viewModel.pageState
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically
    ) {
        CircleAction(
            icon = Icons.AutoMirrored.Filled.ArrowBack,
            label = "Back",
            enabled = page.canGoBack,
            onClick = { haptics.tick(); viewModel.goBack(); onDismiss() }
        )
        CircleAction(
            icon = Icons.AutoMirrored.Filled.ArrowForward,
            label = "Forward",
            enabled = page.canGoForward,
            onClick = { haptics.tick(); viewModel.goForward(); onDismiss() }
        )
        CircleAction(
            icon = if (page.loading) Icons.Filled.Close else Icons.Filled.Refresh,
            label = if (page.loading) "Stop" else "Reload",
            enabled = !page.isHomepage,
            onClick = {
                haptics.tick()
                if (page.loading) viewModel.stopLoading() else viewModel.reload()
                onDismiss()
            }
        )
        CircleAction(
            icon = Icons.Filled.Share,
            label = "Share",
            enabled = page.url != "about:home",
            onClick = {
                haptics.tick()
                val url = page.url
                if (url != "about:home") {
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, url)
                    }
                    context.startActivity(Intent.createChooser(share, "Share"))
                }
                onDismiss()
            }
        )
    }
}

@Composable
private fun CircleAction(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val extras = LocalRoomExtras.current
    // Icon-only chip: the visible label clipped on narrow screens, so the
    // name lives solely in the semantics desc (TalkBack + UI tests).
    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(
                if (enabled) extras.primary.copy(alpha = 0.12f)
                else extras.primary.copy(alpha = 0.06f)
            )
            .clickable(enabled = enabled) { onClick() }
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (enabled) extras.primary else extras.textSecondary,
            modifier = Modifier.size(22.dp)
        )
    }
}
