package com.roombrowser.browser.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.print.PrintAttributes
import android.print.PrintManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.FragmentActivity
import com.roombrowser.browser.AgentActivity
import com.roombrowser.browser.BrowserViewModel
import com.roombrowser.domain.assistant.PageContext
import com.roombrowser.domain.engine.UrlIntelligence
import com.roombrowser.domain.model.ProfileId
import com.roombrowser.security.BiometricGate
import com.roombrowser.ui.common.LocalRoomExtras
import kotlinx.coroutines.launch

/** Screen routing inside the browser activity. */
sealed interface BrowserRoute {
    data object Browser : BrowserRoute
    data object Tabs : BrowserRoute
    data object Bookmarks : BrowserRoute
    data object History : BrowserRoute
    data object Downloads : BrowserRoute
    data object PrivacyDashboard : BrowserRoute
    data object Settings : BrowserRoute
    data object ProfileSettings : BrowserRoute
    data object About : BrowserRoute
}

/**
 * The route an agent-requested screen name maps to, or null when that name is
 * not one of this activity's screens (the others are activities of their own,
 * started by BrowserViewModel.openScreen). Internal so a unit test can hold it
 * against AgentAppActions — a name that maps to nothing would otherwise be a
 * tool that silently does nothing.
 */
internal fun agentRoute(screen: String): BrowserRoute? = when (screen) {
    "home" -> BrowserRoute.Browser
    "tabs" -> BrowserRoute.Tabs
    "bookmarks" -> BrowserRoute.Bookmarks
    "history" -> BrowserRoute.History
    "downloads" -> BrowserRoute.Downloads
    "privacy" -> BrowserRoute.PrivacyDashboard
    "settings" -> BrowserRoute.Settings
    "profile_settings" -> BrowserRoute.ProfileSettings
    "about" -> BrowserRoute.About
    else -> null
}

/**
 * A request to open [url] in the engine.
 *
 * The nonce is load-bearing. An engine launch can arrive twice with the SAME
 * url — a deep link re-delivered, a share target, `am start` on an already
 * running engine — and on a running engine it arrives at onNewIntent, not
 * onCreate. A bare String compares equal to the previous request, so the
 * effect keyed on it would not re-run and the second launch would be
 * silently ignored; the nonce makes every request a new one.
 */
data class LaunchRequest(val url: String, val nonce: Long)

/**
 * The browser shell: omnibox, toolbar, WebView host, homepage, error
 * pages, IP conflict warning, find-in-page and reader mode.
 */
@Composable
fun BrowserScreen(
    activity: Activity,
    viewModel: BrowserViewModel,
    launchRequest: LaunchRequest?,
    onSwitchProfile: (targetProfileId: ProfileId) -> Unit,
    openAgentSignal: Int = 0,
    openDownloadsSignal: Int = 0
) {
    var route by remember { mutableStateOf<BrowserRoute>(BrowserRoute.Browser) }
    var agentPanelExpanded by rememberSaveable { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val message by viewModel.snackbar.collectAsState()

    LaunchedEffect(message) {
        message?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.snackbar.value = null
        }
    }

    // A message WITH an action: a finished download's "Open", a closed tab's
    // "Undo". Same host and same dismissal rules as the actionless one above —
    // one snackbar at a time, whichever kind is newest.
    val actionMessage by viewModel.uiMessage.collectAsState()
    LaunchedEffect(actionMessage) {
        actionMessage?.let { msg ->
            val result = snackbarHostState.showSnackbar(
                msg.message,
                actionLabel = msg.actionLabel,
                withDismissAction = true,
                duration = SnackbarDuration.Long
            )
            viewModel.uiMessage.value = null
            if (result == SnackbarResult.ActionPerformed) msg.onAction()
        }
    }

    val fileChooser = viewModel.pendingFileChooser
    val launchedChooser = remember { mutableStateOf<Any?>(null) }
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        viewModel.answerFileChooser(fileChooserUris(result.resultCode, result.data))
    }
    LaunchedEffect(fileChooser) {
        val request = fileChooser ?: return@LaunchedEffect
        // A recomposition must not relaunch a picker that is already open.
        if (launchedChooser.value === request) return@LaunchedEffect
        launchedChooser.value = request
        filePicker.launch(request.intent)
    }

    // The page's date/time fields. The engine bridges the tap out (its
    // WebViews hold no window a dialog could attach to -- the whole reason
    // a date field used to do nothing), and only this layer can show the
    // native picker. The guard mirrors the file chooser's: a recomposition
    // must not re-show a dialog that is already up.
    val datePick = viewModel.pendingDatePick
    val shownDatePick = remember { mutableStateOf<Any?>(null) }
    LaunchedEffect(datePick) {
        val request = datePick ?: return@LaunchedEffect
        if (shownDatePick.value === request) return@LaunchedEffect
        shownDatePick.value = request
        DateTimePickDialogs.show(activity, request) { answer ->
            viewModel.answerDatePick(answer)
        }
    }

    // The page's script dialogs — alert()/confirm()/prompt(). The same root
    // cause as the date fields: Chromium's own modal needs a window the
    // engine's WebViews never hold, so the engine settles the call only
    // through the listener and THIS dialog is what the user sees. Unlike
    // the pickers above it renders straight from state — dismissal is the
    // answer arriving, so no launch guard is needed.
    val jsDialog = viewModel.pendingJsDialog
    if (jsDialog != null) {
        JsAlertDialog(request = jsDialog) { ok, text ->
            viewModel.answerJsDialog(ok, text)
        }
    }

    // A page dropdown — Chromium's select popup is a dialog with the same
    // windowless problem, so it shares the pickers' bridge and the pickers'
    // launch guard: a recomposition must not re-show a dialog already up.
    val selectPick = viewModel.pendingSelectPick
    val shownSelectPick = remember { mutableStateOf<Any?>(null) }
    LaunchedEffect(selectPick) {
        val request = selectPick ?: return@LaunchedEffect
        if (shownSelectPick.value === request) return@LaunchedEffect
        shownSelectPick.value = request
        DateTimePickDialogs.showSelect(activity, request) { answer ->
            viewModel.answerSelectPick(answer)
        }
    }

    // Legacy (API 28) download storage. The ViewModel bumps the counter when
    // a download is enqueued without the permission this Android version
    // needs to save it; the system dialog itself is fired HERE, because only
    // an Activity can carry a permission request. The guard mirrors the file
    // chooser above: a recomposition must not relaunch a dialog already up.
    // Enqueue is never gated on the answer — see the ViewModel's
    // maybeAskLegacyStoragePermission for the why.
    val storagePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> viewModel.respondStoragePermission(granted) }
    val storageAskCount = viewModel.storagePermissionRequests
    // Saveable, unlike the chooser guard above: the ViewModel counter outlives
    // an activity recreation, and a plain `remember` would restart at 0 and
    // re-raise the dialog after a rotation.
    var storageAskLaunched by rememberSaveable { mutableStateOf(0) }
    LaunchedEffect(storageAskCount) {
        if (storageAskCount > 0 && storageAskCount != storageAskLaunched) {
            storageAskLaunched = storageAskCount
            storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    val printRequest = viewModel.pendingPrint
    LaunchedEffect(printRequest) {
        val request = printRequest ?: return@LaunchedEffect
        viewModel.answerPrint()
        val adapter = viewModel.tabSession(request.tabId)?.printAdapter(request.jobName)
        val printManager = activity.getSystemService(Context.PRINT_SERVICE) as? PrintManager
        if (adapter == null || printManager == null) {
            viewModel.showMessage("Could not save this page as PDF")
            return@LaunchedEffect
        }
        printManager.print(request.jobName, adapter, PrintAttributes.Builder().build())
    }

    val agentMessage by viewModel.agent.messages.collectAsState()
    LaunchedEffect(agentMessage) {
        agentMessage?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.agent.messages.value = null
        }
    }

    LaunchedEffect(launchRequest) {
        viewModel.refreshAllProfiles()
        if (launchRequest != null) viewModel.loadUrl(launchRequest.url, newTab = true)
    }

    var showPageActions by remember { mutableStateOf(false) }
    var showQuickSwitcher by remember { mutableStateOf(false) }
    var showShields by remember { mutableStateOf(false) }
    var showFindBar by remember { mutableStateOf(false) }
    var showTranslateDialog by remember { mutableStateOf(false) }
    var showQrDialog by remember { mutableStateOf(false) }
    // System-Back exit confirmation — a page with no back history left must
    // NEVER leave the app without an explicit user decision (user mandate:
    // "kalau yang dibuka bukan url dasar jangan keluarkan app, cukup tampilkan
    // konfirmasi dulu").
    var showExitConfirm by remember { mutableStateOf(false) }
    var showPageAssistant by remember { mutableStateOf(false) }
    var pageAssistantPage by remember { mutableStateOf<PageContext?>(null) }

    // ---- Internal route back-stack ----
    // The routes below used to have a FIXED parent mapping (ProfileSettings
    // and About always returned to Settings), which meant Back could land on
    // a screen the user never visited. A real stack fixes that: every route
    // change pushes the route it left, Back pops it, and the fixed mappings
    // survive only as the fallback for a stack that is empty (deep link,
    // agent app_open).
    val routeBackstack = remember { mutableStateListOf<BrowserRoute>() }
    fun navigateTo(target: BrowserRoute) {
        if (target == route) return
        routeBackstack.add(route)
        route = target
    }
    fun navigateBack() {
        if (routeBackstack.isNotEmpty()) {
            route = routeBackstack.removeAt(routeBackstack.size - 1)
        } else {
            // Fallback for a stack that never got built (external entry):
            // the parent mapping this activity always had.
            route = when (route) {
                BrowserRoute.ProfileSettings, BrowserRoute.About -> BrowserRoute.Settings
                else -> BrowserRoute.Browser
            }
        }
    }

    // A macro run request handed over by the Macro library (another
    // process): consume once, then run. LaunchedEffect(keys) guards the
    // recomposition double-fire the way the chooser launchers above do.
    val macroRunRequest = viewModel.macroRunPending
    LaunchedEffect(macroRunRequest) {
        val request = macroRunRequest ?: return@LaunchedEffect
        viewModel.takeMacroRunRequest()
        viewModel.macroRunFromLibrary(request)
    }

    // "Switch Profile" decision from the network warning activity: re-open
    // the quick switcher once the engine resumes (counter, so every new
    // request re-fires the LaunchedEffect).
    val switcherSignal by viewModel.quickSwitcherSignal.collectAsState()
    LaunchedEffect(switcherSignal) {
        if (switcherSignal > 0) showQuickSwitcher = true
    }

    // A screen the agent asked for (app_open). The request is cleared the
    // moment it is applied, so a request that arrives while another screen is
    // already open still lands, and the user's own later navigation is theirs.
    val screenRequest by viewModel.screenRequest.collectAsState()
    LaunchedEffect(screenRequest) {
        val target = screenRequest?.let { agentRoute(it) } ?: return@LaunchedEffect
        route = target
        viewModel.screenRequest.value = null
    }

    // Where the agent is drawn is a setting, but every entry point to it is
    // this one call: the pill, the page menu and the session picker all mean
    // "open the agent", and none of them should have to know which surface
    // that is. The agent itself is the same either way — the activity renders
    // this same ViewModel.
    fun openAgent() {
        if (viewModel.agent.settings.chatInOwnScreen) {
            AgentActivity.launch(activity, viewModel.profileId.value)
        } else {
            agentPanelExpanded = true
        }
    }

    // The browser was brought back by the full-screen agent's fallback path,
    // which had no live ViewModel to render. Counter rather than a flag, so a
    // second arrival re-fires.
    LaunchedEffect(openAgentSignal) {
        if (openAgentSignal > 0) openAgent()
    }

    // The finished-download notification's contentIntent landed here: show the
    // Downloads screen this profile owns. The same counter-not-flag contract
    // as the agent signal above, for the same reason — every notification tap
    // is a new request, and only a changed value re-fires the effect.
    LaunchedEffect(openDownloadsSignal) {
        if (openDownloadsSignal > 0) navigateTo(BrowserRoute.Downloads)
    }

    // AI settings & chat history live in their OWN activities (default
    // process) — the browser surface simply launches them and, for chat
    // history, receives the picked session back as a result.
    val agentSessionsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val sessionId = result.data?.getLongExtra(
            com.roombrowser.agent.ui.AgentSessionsActivity.EXTRA_SESSION_ID, -1L
        ) ?: -1L
        if (sessionId > 0) {
            viewModel.agent.openSession(sessionId)
            openAgent()
        }
    }

    fun launchAgentSettings() {
        com.roombrowser.agent.ui.AgentSettingsActivity.launch(
            activity, viewModel.profileId.value
        )
    }

    fun launchLocalAi() {
        com.roombrowser.agent.ui.LocalAiActivity.launch(activity, viewModel.profileId.value)
    }

    fun launchAiTasks() {
        com.roombrowser.agent.ui.AiTasksActivity.launch(activity)
    }

    fun launchNotes() {
        NotesActivity.launch(activity, viewModel.profileId.value, viewModel.profile.name)
    }

    fun launchMacro() {
        MacroActivity.launch(activity, viewModel.profileId.value, viewModel.profile.name)
    }

    /** The sheet's Record row: start, or — already recording — park the user
     *  on the recording bar that is already on screen. */
    fun toggleMacroRecording() {
        when (viewModel.macroRecordState) {
            com.roombrowser.browser.macro.MacroRecordState.IDLE ->
                viewModel.macroStartRecording()
            else -> Unit // the bar's own controls handle pause/stop/cancel
        }
    }

    fun launchWhatsMyIp() {
        WhatsMyIpActivity.launch(activity, viewModel.profileId.value)
    }

    fun launchGoogleSignInCheck() {
        GoogleSignInCheckActivity.launch(activity, viewModel.profileId.value)
    }

    fun launchTwoFactor() {
        TwoFactorActivity.launch(activity, viewModel.profileId.value, viewModel.profile.name)
    }

    fun launchPasswords() {
        PasswordsActivity.launch(activity, viewModel.profileId.value, viewModel.profile.name)
    }

    fun launchAgentSessions() {
        agentSessionsLauncher.launch(
            Intent(activity, com.roombrowser.agent.ui.AgentSessionsActivity::class.java).apply {
                putExtra(
                    com.roombrowser.agent.ui.AgentSessionsActivity.EXTRA_PROFILE_ID,
                    viewModel.profileId.value
                )
            }
        )
    }

    Scaffold(
        // Whole-scaffold background follows the profile theme — the glass
        // bottom bar and every routed screen sit on a cohesive canvas.
        containerColor = LocalRoomExtras.current.background,
        // Keyboard: same semantics as the previous adjustResize window — the
        // whole browser UI (toolbar included) rides above the IME, and the
        // inset is then marked consumed on the content Box below so no
        // descendant pads for the keyboard a second time.
        modifier = Modifier.imePadding(),
        // Insets are applied EXPLICITLY (bottomBar + content Box below) —
        // deterministic, no double-counting, on every API level 28..35+.
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            // HTML5 fullscreen media hides ALL browser chrome: no toolbar
            // competing with the video for the bottom of the screen. With an
            // empty bottomBar the Scaffold's content padding collapses, so
            // the media container below owns the full window height.
            if (!viewModel.isFullscreen) {
                BrowserBottomBar(
                    // THE fix for the 3-button collision: the toolbar is padded
                    // above the system Back / Home / Recents bar (plus display
                    // cutouts in landscape).
                    modifier = Modifier.windowInsetsPadding(
                        WindowInsets.systemBars
                            .union(WindowInsets.displayCutout)
                            .only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
                    ),
                    viewModel = viewModel,
                    onOpenTabs = { navigateTo(BrowserRoute.Tabs) },
                    onOpenAgent = { openAgent() },
                    onShowPageActions = { showPageActions = true },
                    onShowQuickSwitcher = { showQuickSwitcher = true }
                )
            }
        }
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(padding)
                // Below the status bar / beside cutouts: omnibox, tab strip
                // and every routed screen start INSIDE the safe area — EXCEPT
                // while HTML5 fullscreen media is showing, where the media
                // container must fill the whole window (the system bars
                // themselves are hidden then, see FullscreenMediaHost).
                .windowInsetsPadding(
                    if (viewModel.isFullscreen) {
                        WindowInsets(0, 0, 0, 0)
                    } else {
                        WindowInsets.systemBars
                            .union(WindowInsets.displayCutout)
                            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                    }
                )
                // The Scaffold above already rides the whole UI above the
                // keyboard, so the IME inset is SPENT by the time anything in
                // here reads it. Marking it consumed is what makes that true
                // for descendants: without it a child that pads for the IME
                // itself (the agent composer did) adds the keyboard's height a
                // second time and its last row is measured into nothing.
                .consumeWindowInsets(WindowInsets.ime)
        ) {
            when (route) {
                BrowserRoute.Browser -> Column(Modifier.fillMaxSize()) {
                    // The macro surfaces ride ABOVE the page, below the agent
                    // panel: the recording indicator and the playback HUD are
                    // chrome state, and they must stay visible through every
                    // step the engine takes.
                    MacroRecordingBar(
                        viewModel = viewModel,
                        onOpenEditor = {
                            viewModel.lastRecording?.let { seed ->
                                MacroEditorActivity.launchWithSeed(
                                    activity, viewModel.profileId.value, seed
                                )
                            }
                        }
                    )
                    MacroRunHud(viewModel = viewModel)
                    Box(Modifier.weight(1f)) {
                        BrowserContent(
                            viewModel = viewModel,
                            modifier = Modifier.fillMaxSize(),
                            onShowShields = { showShields = true },
                            onOpenPrivacyDashboard = { navigateTo(BrowserRoute.PrivacyDashboard) },
                            onOpenDownloads = { navigateTo(BrowserRoute.Downloads) }
                        )
                        // The pick scrim covers ONLY the page — the recording
                        // bar and the playback HUD above stay live, and the
                        // page never receives a tap while picking is armed.
                        MacroPickOverlay(
                            viewModel = viewModel,
                            modifier = Modifier.matchParentSize()
                        )
                    }
                }
                BrowserRoute.Tabs -> TabGridScreen(viewModel = viewModel, onClose = { navigateBack() })
                BrowserRoute.Bookmarks -> BookmarksScreen(viewModel = viewModel, onClose = { navigateBack() })
                BrowserRoute.History -> HistoryScreen(viewModel = viewModel, onClose = { navigateBack() })
                BrowserRoute.Downloads -> DownloadsScreen(viewModel = viewModel, onClose = { navigateBack() })
                BrowserRoute.PrivacyDashboard -> PrivacyDashboardScreen(viewModel = viewModel, onClose = { navigateBack() })
                BrowserRoute.Settings -> BrowserSettingsScreen(viewModel = viewModel, onClose = { navigateBack() })
                BrowserRoute.ProfileSettings -> ProfileSettingsScreen(viewModel = viewModel, onClose = { navigateBack() })
                BrowserRoute.About -> AboutScreen(onClose = { navigateBack() })
            }

            // The floating AI agent panel lives above the browsing surface.
            if (route == BrowserRoute.Browser && !viewModel.isFullscreen) {
                com.roombrowser.agent.ui.AgentPanelHost(
                    viewModel = viewModel,
                    expanded = agentPanelExpanded,
                    onExpandedChange = { agentPanelExpanded = it },
                    onOpenSettings = { launchAgentSettings() },
                    onOpenSessions = { launchAgentSessions() }
                )
            }

            // Developer Tools docks in the same slot, for the same reasons: it
            // is app UI over the live page, and composing above the engine view
            // is also what keeps it out of a page screenshot.
            //
            // Composed only here, so any other route hides it — deliberately
            // without closing it: the tab grid is the only way to switch tabs,
            // and a dock that closed there could never retarget to the tab the
            // user picked. Nothing is stranded, because the Back handler below
            // is guarded on this route too.
            if (route == BrowserRoute.Browser && !viewModel.isFullscreen) {
                com.roombrowser.devtools.DeveloperToolsHost(
                    viewModel = viewModel,
                    manager = viewModel.devtools
                )
            }

            // Fullscreen media (HTML5). The ENGINE renders the media inside
            // its own view now — the app is told the state and nothing else —
            // so all that is left here is dropping the chrome and hiding the
            // system bars, which the host below does.
            if (viewModel.isFullscreen) {
                FullscreenMediaHost(activity = activity)
            }
        }
    }

    // ------------------------------------------------------------------
    // System Back button — a browser must NEVER die on the first press.
    // Priority (most specific first):
    //   fullscreen video → reader mode → find-in-page → a running macro →
    //   developer tools → agent panel → sub-screen route (REAL back-stack
    //   now, not a fixed parent map) → web history → exit dialog →
    //   background.
    // ModalBottomSheets/dialogs register their own (later = higher
    // priority) callbacks, so they close themselves before this runs.
    // The web-history branch WORKS: canGoBack is live-tracked via
    // doUpdateVisitedHistory, so Back walks pages like a real browser —
    // session, scroll and form state ride the engine's own history entry.
    // When no history is left — homepage included — the SAME explicit
    // choice (Exit / Go to start page / Stay) stands between the user and
    // leaving the app. No first press ever backgrounds the app alone.
    // ------------------------------------------------------------------
    BackHandler {
        when {
            viewModel.isFullscreen -> viewModel.exitFullscreen()
            viewModel.readerContent != null -> viewModel.exitReaderMode()
            showFindBar -> {
                viewModel.clearFindInPage()
                showFindBar = false
            }
            // A macro in flight owns Back: the user's instinct when
            // automation misbehaves is Back, and the run must stop before
            // anything else is navigated.
            viewModel.macroBackHandled() -> Unit
            // Developer Tools docks in the same slot as the agent panel, so it
            // takes Back first — it is the overlay the user most recently
            // raised and the one covering the page. Only on the browser route,
            // where it is actually composed.
            route == BrowserRoute.Browser && viewModel.devtools.isOpen ->
                viewModel.devtools.close()
            // The agent panel is composed ONLY on the browser route, so the
            // Back that collapses it must be scoped the same way — an
            // unscoped branch used to eat a press on a sub-screen to close a
            // panel the user could not even see.
            route == BrowserRoute.Browser && agentPanelExpanded -> agentPanelExpanded = false
            // Sub-screens pop the route stack (the screen the user actually
            // came from), falling back to the fixed parent when the stack is
            // empty (agent app_open, deep entry).
            route != BrowserRoute.Browser -> navigateBack()
            viewModel.pageState.canGoBack -> viewModel.goBack()
            // No web history left: the explicit three-way choice, homepage
            // included — "Back exits straight from the start page" was the
            // one contract the owner overruled.
            else -> showExitConfirm = true
        }
    }

    // ---------- Sheets & dialogs ----------

    if (showPageActions) {
        PageActionsSheet(
            viewModel = viewModel,
            onDismiss = { showPageActions = false },
            onShowFindBar = { showFindBar = true; showPageActions = false },
            onTranslate = { showTranslateDialog = true; showPageActions = false },
            onShowQr = { showQrDialog = true; showPageActions = false },
            onOpenSettings = { navigateTo(BrowserRoute.Settings); showPageActions = false },
            onOpenProfileSettings = { navigateTo(BrowserRoute.ProfileSettings); showPageActions = false },
            onOpenWhatsMyIp = { launchWhatsMyIp(); showPageActions = false },
            onOpenGoogleSignInCheck = { launchGoogleSignInCheck(); showPageActions = false },
            onOpenAbout = { navigateTo(BrowserRoute.About); showPageActions = false },
            onOpenAgent = { openAgent(); showPageActions = false },
            onOpenAiTasks = { launchAiTasks(); showPageActions = false },
            onOpenAgentSettings = { launchAgentSettings(); showPageActions = false },
            onOpenAgentSessions = { launchAgentSessions(); showPageActions = false },
            onOpenPageAssistant = {
                showPageAssistant = true
                showPageActions = false
                // Capture the grounding fresh: the sheet may sit open while
                // the page is still loading.
                viewModel.assistantPageContext { pageAssistantPage = it }
            },
            onOpenBookmarks = { navigateTo(BrowserRoute.Bookmarks); showPageActions = false },
            onOpenDownloads = { navigateTo(BrowserRoute.Downloads); showPageActions = false },
            onOpenHistory = { navigateTo(BrowserRoute.History); showPageActions = false },
            onOpenMacro = { launchMacro(); showPageActions = false },
            onToggleMacroRecording = { toggleMacroRecording() },
            onOpenNotes = { launchNotes(); showPageActions = false },
            onOpenTwoFactor = { launchTwoFactor(); showPageActions = false },
            onOpenPasswords = { launchPasswords(); showPageActions = false },
            onShowQuickSwitcher = { showQuickSwitcher = true; showPageActions = false },
            onShowShields = { showShields = true; showPageActions = false },
            onOpenDeveloperTools = { viewModel.toggleDeveloperTools(); showPageActions = false }
        )
    }

    // A long-pressed link's context sheet. The ViewModel owns the menu state
    // (the engine's listener fires it); BackHandler below does NOT need a
    // branch — ModalBottomSheet registers its own Back callback, which fires
    // before this composable's and closes the sheet first.
    viewModel.linkMenu?.let { menu ->
        LinkContextSheet(
            viewModel = viewModel,
            menu = menu,
            onDismiss = { }
        )
    }

    // The page assistant re-reads providers on the controller's refresh()
    // (called from the sheet's own LaunchedEffect below) — Room's
    // cross-process ping can lag behind the settings screens — and its
    // answer dies with the sheet: the next open starts honest.
    if (showPageAssistant) {
        PageAssistantSheet(
            controller = viewModel.pageAssistant,
            page = pageAssistantPage,
            onDismiss = {
                showPageAssistant = false
                viewModel.pageAssistant.reset()
            },
            onOpenAgentSettings = { launchAgentSettings(); showPageAssistant = false },
            onOpenLocalAi = { launchLocalAi(); showPageAssistant = false }
        )
    }

    if (showQuickSwitcher) {
        ProfileQuickSwitcherSheet(
            viewModel = viewModel,
            onDismiss = { showQuickSwitcher = false },
            onSwitch = { target ->
                showQuickSwitcher = false
                onSwitchProfile(target)
            }
        )
    }

    if (showShields) {
        ShieldsSheet(
            viewModel = viewModel,
            onDismiss = { showShields = false }
        )
    }

    // The one sheet NOT driven by a local boolean: the PAGE decides when a
    // permission request arrives, so it is rendered from viewModel state.
    // Gated on the browsing route — a background tab's request is already
    // refused upstream, and raising a camera prompt over the bookmarks list
    // would ask about a page the user cannot see. It stays pending until they
    // come back, rather than being lost.
    if (route == BrowserRoute.Browser) {
        SitePermissionHost(viewModel = viewModel)
    }

    // HTTP Basic/Digest auth challenge. NOT gated on the route: the WebView
    // holds the whole navigation open until the handler is answered, so a
    // challenge that is merely deferred reads as a page that never loads.
    // Only ONE can be outstanding at a time (the ViewModel cancels the rest),
    // which is also why the dialog cannot be dismissed into limbo — every
    // exit path settles the handler.
    viewModel.pendingHttpAuth?.let { challenge ->
        HttpAuthDialog(
            host = challenge.host,
            realm = challenge.realm,
            onSignIn = { user, password -> viewModel.submitHttpAuth(user, password) },
            onCancel = { viewModel.dismissHttpAuth() }
        )
    }

    // The sealed-circle passphrase. Same contract as the credential challenge above:
    // every exit answers it. It does not hold the engine open — the resolve that asked
    // is suspended instead — but a dialog left unanswered is a tab that never loads.
    viewModel.pendingCirclePassphrase?.let { circleId ->
        CirclePassphraseDialog(
            circleId = circleId,
            onSubmit = { viewModel.submitCirclePassphrase(it) },
            onCancel = { viewModel.dismissCirclePassphrase() }
        )
    }

    if (showFindBar) {
        FindInPageBar(
            matches = viewModel.findMatches,
            onFind = { viewModel.findInPage(it) },
            onNext = { viewModel.findInPageNavigate(true, it) },
            onPrevious = { viewModel.findInPageNavigate(false, it) },
            onClose = {
                viewModel.clearFindInPage()
                showFindBar = false
            }
        )
    }

    // The narration bar rides the same window-top-level slot as the find
    // bar: visible wherever the user is in this screen, closed only by its
    // own Stop (or a natural finish) — switching tabs does not kill it,
    // because it reads a SNAPSHOT of the page it was started on.
    viewModel.narration?.let { state ->
        ReadAloudBar(
            state = state,
            onPause = { viewModel.pauseReadAloud() },
            onResume = { viewModel.resumeReadAloud() },
            onStop = { viewModel.stopReadAloud() }
        )
    }

    if (showTranslateDialog) {
        TranslateDialog(
            viewModel = viewModel,
            onDismiss = { showTranslateDialog = false }
        )
    }

    if (showQrDialog) {
        QrShareDialog(
            content = viewModel.pageState.url,
            onDismiss = { showQrDialog = false }
        )
    }

    // ---------- Password vault sheets (render points only) ----------
    // The offer appears when the user focuses a login form on a page whose
    // host family has saved logins (vault unlocked for the session) — or in
    // its LOCKED variant when the vault is still locked, in which case the
    // only action is the user's explicit unlock (never an automatic prompt).
    // The save prompt appears after a login form submits — including while
    // the vault is LOCKED; the biometric gate for "Save"/"Unlock" needs an
    // Activity, which the ViewModel does not have, so those actions borrow
    // this one through a callback (never started from recomposition).
    viewModel.vaultOffer?.let { offer ->
        VaultOfferSheet(
            host = offer.host,
            credentials = offer.credentials,
            locked = offer.locked,
            onPick = { viewModel.fillVaultCredential(it) },
            onUnlock = {
                viewModel.unlockVaultForOffer { onSuccess, onFailure ->
                    val fragmentActivity = activity as? FragmentActivity
                    if (fragmentActivity != null) {
                        BiometricGate.unlock(fragmentActivity, "Password vault", onSuccess, onFailure)
                    } else {
                        // No fragment host = no biometric prompt = no unlock.
                        onFailure()
                    }
                }
            },
            onDismiss = { viewModel.dismissVaultOffer() }
        )
    }

    viewModel.vaultSavePrompt?.let { prompt ->
        VaultSaveSheet(
            host = prompt.host,
            username = prompt.username,
            onSave = {
                viewModel.savePromptedLogin { onSuccess, onFailure ->
                    val fragmentActivity = activity as? FragmentActivity
                    if (fragmentActivity != null) {
                        BiometricGate.unlock(fragmentActivity, "Password vault", onSuccess, onFailure)
                    } else {
                        // No fragment host = no biometric prompt = no unlock.
                        onFailure()
                    }
                }
            },
            onNotNow = { viewModel.dismissVaultSavePrompt() }
        )
    }

    // ---------- Wallet dApp confirmation sheet (render point only) ------
    // The engine (bound to this profile, shared with the wallet dashboard)
    // owns the pending-request queue; the FIRST pending request renders as
    // a confirmation sheet. The sheet itself settles the request through
    // engine.decideDappRequest (Approve or Reject — outside-tap/back =
    // reject), after which it leaves composition on its own; onDismiss is
    // deliberately empty for that reason. The queue is read through the
    // ViewModel's MIRROR flow (walletRequests) — reading the engine's own
    // flow here would lazy-load the crypto stack during first composition
    // and stall the first frames; the engine reference is only resolved
    // inside the non-empty branch, i.e. strictly after the deferred bind.
    val pendingWalletRequests by viewModel.walletRequests.collectAsState()
    pendingWalletRequests.firstOrNull()?.let { request ->
        WalletDappRequestSheet(
            request = request,
            engine = viewModel.walletEngine,
            onDismiss = { }
        )
    }

    // ---------- System-Back exit confirmation (no history left) ----------
    // Fired by the BackHandler's last branch: the current tab has no back
    // history left — a fresh page or the start page — so leaving requires an
    // EXPLICIT choice. "Exit App" keeps the engine + tabs alive via
    // moveTaskToBack (nothing is killed), "Go to Start Page" returns this
    // tab to about:home with a clean per-tab history, "Stay Here" (or an
    // outside-tap) simply stays. The same three choices everywhere: no Back
    // press ever backgrounds the app on its own.
    if (showExitConfirm) {
        val page = viewModel.pageState
        val host = UrlIntelligence.hostOf(page.url)?.let { "You are viewing $it." }
        AlertDialog(
            onDismissRequest = { showExitConfirm = false },
            title = { Text("Exit Room Browser?") },
            text = {
                Text(
                    if (host != null) {
                        "$host This tab has no back history left. Your tabs, sessions and " +
                            "the engine stay alive in the background."
                    } else {
                        "This tab has no back history left. Your tabs, sessions and the " +
                            "engine stay alive in the background."
                    }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showExitConfirm = false
                        activity.moveTaskToBack(true)
                    },
                    modifier = Modifier.semantics { contentDescription = "exit_app_confirm" }
                ) { Text("Exit App") }
            },
            dismissButton = {
                Column {
                    TextButton(
                        onClick = {
                            showExitConfirm = false
                            viewModel.goHome()
                        },
                        modifier = Modifier.semantics { contentDescription = "exit_go_start_page" }
                    ) { Text("Go to Start Page") }
                    TextButton(
                        onClick = { showExitConfirm = false },
                        modifier = Modifier.semantics { contentDescription = "exit_stay_here" }
                    ) { Text("Stay Here") }
                }
            }
        )
    }

    viewModel.readerContent?.let { reader ->
        ReaderScreen(
            content = reader,
            onClose = { viewModel.exitReaderMode() }
        )
    }
    // NOTE: the profile network warning is NOT a dialog anymore — a pending
    // decision launches the full-screen NetworkWarningActivity (BrowserActivity
    // owns the launch loop; while the gate stands no URL can load).
}

private fun fileChooserUris(resultCode: Int, data: Intent?): Array<Uri>? {
    if (resultCode != Activity.RESULT_OK || data == null) return null
    val clip = data.clipData
    if (clip != null) return Array(clip.itemCount) { clip.getItemAt(it).uri }
    return data.data?.let { arrayOf(it) }
}

/**
 * The sealed-circle passphrase prompt.
 *
 * The circle id is rendered shortened and as content, never as the title: it is
 * attacker-chosen text, and the title is where the user reads what is being asked.
 * The answer is remembered for every sealed circle in this profile — a sealed circle
 * uses the same passphrase as its siblings — and a "Forget" action in the profile's
 * network settings is the undo.
 */
@Composable
private fun CirclePassphraseDialog(
    circleId: String,
    onSubmit: (String) -> Unit,
    onCancel: () -> Unit
) {
    var passphrase by remember(circleId) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Sealed circle") },
        text = {
            Column(
                modifier = Modifier.imePadding(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = circleId.take(11) + "..." + circleId.takeLast(6),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "This circle is sealed. Its passphrase is remembered for the " +
                        "circles you open in this profile.",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    label = { Text("Passphrase") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "octpass_input" }
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSubmit(passphrase) },
                enabled = passphrase.isNotEmpty(),
                modifier = Modifier.semantics { contentDescription = "octpass_submit" }
            ) { Text("Open") }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text("Cancel") }
        }
    )
}

/**
 * The page's script-blocked dialogs: `alert()`, `confirm()`, `prompt()`.
 *
 * Chromium's own modal for these needs a window the engine's WebViews never
 * hold (the tab strip keeps engines across activity recreation), so the call
 * is bridged out and settled here. Every way out answers — OK, Cancel, an
 * outside tap, system Back — because an unanswered call leaves the page's
 * script waiting forever. The message is rendered as content, never the
 * title: like an auth realm it is page-controlled text, and the title is
 * kept to what the browser itself asserts.
 */
@Composable
private fun JsAlertDialog(
    request: BrowserViewModel.JsDialogRequest,
    onAnswer: (Boolean, String?) -> Unit
) {
    var prompt by remember(request.nonce) { mutableStateOf(request.defaultValue) }
    AlertDialog(
        onDismissRequest = { onAnswer(false, null) },
        title = {
            Text(
                when (request.kind) {
                    BrowserViewModel.Kind.ALERT -> "From this page"
                    BrowserViewModel.Kind.CONFIRM -> "Confirm"
                    BrowserViewModel.Kind.PROMPT -> "This page asks"
                }
            )
        },
        text = {
            Column(
                modifier = Modifier.imePadding(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(request.message, style = MaterialTheme.typography.bodyMedium)
                Text(
                    request.url,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (request.kind == BrowserViewModel.Kind.PROMPT) {
                    OutlinedTextField(
                        value = prompt,
                        onValueChange = { prompt = it },
                        singleLine = true,
                        label = { Text("Response") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { contentDescription = "js_prompt_input" }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onAnswer(true, if (request.kind == BrowserViewModel.Kind.PROMPT) prompt else null)
                },
                modifier = Modifier.semantics { contentDescription = "js_dialog_ok" }
            ) { Text("OK") }
        },
        dismissButton = {
            TextButton(
                onClick = { onAnswer(false, null) },
                modifier = Modifier.semantics { contentDescription = "js_dialog_cancel" }
            ) {
                Text(if (request.kind == BrowserViewModel.Kind.ALERT) "Close" else "Cancel")
            }
        }
    )
}

/**
 * The HTTP Basic/Digest credential prompt.
 *
 * Every way out of this dialog settles the WebView's auth handler, because
 * an unsettled handler is a navigation that hangs forever with no error page
 * and no spinner: Sign in proceeds, Cancel and an outside tap/system Back
 * both cancel. The realm is shown verbatim — it is attacker-controlled text
 * from the server, so it is rendered as content below the host, never as the
 * title, and the host (which the user can trust) is what the title asserts.
 *
 * The fields are deliberately NOT prefilled from the vault: WebView's
 * built-in credential store is per-origin and silently reusable, and the
 * audit's scope was making the challenge answerable at all.
 */
@Composable
private fun HttpAuthDialog(
    host: String,
    realm: String,
    onSignIn: (String, String) -> Unit,
    onCancel: () -> Unit
) {
    var user by remember(host, realm) { mutableStateOf("") }
    var password by remember(host, realm) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Sign in to $host") },
        text = {
            Column(
                modifier = Modifier.imePadding(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (realm.isNotBlank()) {
                    Text(
                        text = realm,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                OutlinedTextField(
                    value = user,
                    onValueChange = { user = it },
                    singleLine = true,
                    label = { Text("Username") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "httpauth_user" }
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    label = { Text("Password") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "httpauth_password" }
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSignIn(user, password) },
                enabled = user.isNotBlank(),
                modifier = Modifier.semantics { contentDescription = "httpauth_submit" }
            ) { Text("Sign in") }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text("Cancel") }
        }
    )
}

/**
 * The app's side of HTML5 fullscreen media: the scaffold above drops its
 * bottom bar and its status-bar/cutout padding while this is composed, and the
 * system status/navigation bars are hidden through
 * [WindowInsetsControllerCompat].
 *
 * NO VIEW IS HOSTED HERE ANY MORE. The WebView edition was handed the
 * fullscreen view by `onShowCustomView` and had to render it edge-to-edge
 * itself (and `FullscreenMediaHost` did exactly that). The facade hands the
 * app a STATE instead — the engine puts the fullscreen content inside its own
 * view — so the container, its release path and the "child already has a
 * parent" hazard it guarded against are all gone.
 *
 * The previous [WindowInsetsControllerCompat.getSystemBarsBehavior] is
 * captured before hiding and restored on exit; the restore also runs from
 * `onDispose`, so leaving the screen or the activity being recreated while
 * fullscreen can never strand the app with hidden system bars.
 */
@Composable
private fun FullscreenMediaHost(activity: Activity) {
    val window = activity.window
    DisposableEffect(window) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        val previousBehavior = controller.systemBarsBehavior
        // Swipe reveals the bars transiently instead of pinning them back on.
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            controller.show(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = previousBehavior
        }
    }
}
