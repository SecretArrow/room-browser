package com.roombrowser.browser

import android.Manifest
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.roombrowser.RoomBrowserApp
import com.roombrowser.agent.BrowserAgentController
import com.roombrowser.agent.ui.AgentSessionsActivity
import com.roombrowser.agent.ui.AgentSettingsActivity
import com.roombrowser.agent.ui.AiTasksActivity
import com.roombrowser.agent.ui.LocalAiActivity
import com.roombrowser.browser.engine.DnsMonitor
import com.roombrowser.browser.engine.DownloadEngine
import com.roombrowser.browser.engine.DownloadOpenTrampolineActivity
import com.roombrowser.browser.engine.NetworkIdentity
import com.roombrowser.browser.engine.ProfileEngine
import com.roombrowser.browser.macro.MacroRecordState
import com.roombrowser.browser.ui.DevicePickerActivity
import com.roombrowser.browser.ui.PasswordsActivity
import com.roombrowser.browser.ui.WalletActivity
import com.roombrowser.data.db.BookmarkEntity
import com.roombrowser.data.db.DownloadEntity
import com.roombrowser.data.db.HistoryEntity
import com.roombrowser.data.db.SitePermissionEntity
import com.roombrowser.data.db.SiteSettingEntity
import com.roombrowser.data.db.TabEntity
import com.roombrowser.data.repo.AppStateCirclePassphraseStore
import com.roombrowser.data.repo.BrowserRepository
import com.roombrowser.data.repo.CirclePassphraseStore
import com.roombrowser.data.repo.PendingNetDecision
import com.roombrowser.data.repo.PermissionKind
import com.roombrowser.domain.agent.AgentAppActions
import com.roombrowser.domain.credentials.CredentialDomainMatcher
import com.roombrowser.domain.credentials.SavedCredential
import com.roombrowser.domain.engine.FilterEngine
import com.roombrowser.domain.engine.PageFailure
import com.roombrowser.domain.engine.UrlIntelligence
import com.roombrowser.domain.model.BrowserGlobalSettings
import com.roombrowser.domain.model.Device
import com.roombrowser.domain.model.Devices
import com.roombrowser.domain.model.PermissionDecision
import com.roombrowser.domain.model.Profile
import com.roombrowser.domain.model.ProfileId
import com.roombrowser.domain.model.ProfileSettings
import com.roombrowser.domain.oct.OctUri
import com.roombrowser.domain.theme.BuiltInThemes
import com.roombrowser.domain.theme.RoomThemeSpec
import com.roombrowser.domain.theme.ThemeJson
import com.roombrowser.domain.wallet.chains.octra.OctCircleResolver
import com.roombrowser.domain.wallet.chains.octra.OctDocument
import com.roombrowser.domain.wallet.chains.octra.RpcCircleSource
import com.roombrowser.domain.wallet.model.ChainType
import com.roombrowser.engine.BlockedResourceSink
import com.roombrowser.engine.EngineCertificate
import com.roombrowser.engine.EngineSession
import com.roombrowser.engine.GoogleSignInRecovery
import com.roombrowser.engine.PageErrorKind
import com.roombrowser.engine.PermissionResponder
import com.roombrowser.engine.ResourceFilter
import com.roombrowser.theme.ui.ThemeStudioActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

/** Current page presentation state (drives the omnibox + error pages). */
data class PageState(
    val url: String = "about:home",
    val title: String = "",
    val progress: Int = 0,
    val loading: Boolean = false,
    val secure: Boolean = false,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val isHomepage: Boolean = true,
    val isPrivate: Boolean = false,
    val desktopMode: Boolean = false
)

sealed interface PageError {
    data class NoInternet(val url: String) : PageError
    data class Unreachable(val url: String) : PageError

    /**
     * [certificate] is what the connection presented, when the engine could
     * report it. Null is "the engine did not say", which the error page prints
     * as such — never as an empty certificate.
     */
    data class Ssl(
        val url: String,
        val message: String,
        val certificate: EngineCertificate? = null
    ) : PageError

    data class DnsFailure(val url: String) : PageError
    data class Generic(val url: String, val message: String?) : PageError
}

/** Navigation lifecycle events (consumed by the AI agent to await loads). */
sealed interface PageEvent {
    data class Started(val url: String, val at: Long) : PageEvent
    data class Finished(val url: String, val title: String, val at: Long) : PageEvent
}

/** Site-shield snapshot for the current page. */
data class ShieldsState(
    val host: String = "",
    val adsBlocked: Int = 0,
    val trackersBlocked: Int = 0,
    val httpsUpgrades: Int = 0,
    val shieldsDisabled: Boolean = false
)

/**
 * A macro run request handed across activities: which stored macro to run
 * and the launch variables the user bound in the library's dialog. Simple
 * enough to cross the process line as plain state on the live ViewModel
 * (BrowserSession), which is how the library (default process) reaches the
 * browser (':browser' process).
 */
data class MacroRunRequest(
    val macroId: String,
    val variables: Map<String, String> = emptyMap()
)

/**
 * BrowserViewModel — owns the tab model, the active engine session, filtering,
 * downloads, DNS state and network-identity warnings for exactly ONE
 * profile (the process-bound one).
 */
class BrowserViewModel(
    application: Application,
    val profileId: ProfileId
) : AndroidViewModel(application) {

    private val graph = (application as RoomBrowserApp).graph
    private val browserRepo: BrowserRepository = graph.browserRepo
    private val appState = graph.appState

    /** The `oct://` reads go over the wallet's JSON-RPC transport, so they need its node. */
    private val walletRepo = graph.walletRepo
    private val octCircles = graph.octCircles

    /**
     * The remembered sealed-circle passphrase, one per profile. Held in app_state as
     * ciphertext under a key that belongs to this profile alone, so it is unreadable from
     * a sibling profile and from a copy of the database.
     */
    private val circlePassphrases: CirclePassphraseStore = AppStateCirclePassphraseStore(appState)

    var profile by mutableStateOf(Profile(id = profileId, name = "", createdAt = 0))
        private set

    /** This profile's ACTIVE theme — the whole engine UI re-themes from it. */
    var themeSpec by mutableStateOf(BuiltInThemes.default())
        private set

    private val tabManager = TabManager()
    private val dnsMonitor = DnsMonitor()
    val networkIdentity = NetworkIdentity(appState, browserRepo, graph.ipConflictDetector)

    /**
     * Per-session dApp bridges (window.ethereum & friends). Weak keys: a
     * destroyed engine's bridge must not outlive it — GC reclaims both. Used
     * to push accountsChanged/chainChanged events to every live page after
     * the user switches networks or accounts in the wallet dashboard.
     */
    private val walletBridges =
        java.util.WeakHashMap<EngineSession, com.roombrowser.browser.wallet.dapp.WalletBridge>()

    /**
     * Per-session password-manager bridges. The bridge holds its session only
     * through a [java.lang.ref.WeakReference], so a weak key here is a real
     * release rather than a key the value keeps alive; the entry is dropped
     * explicitly by the session teardown all the same.
     */
    private val vaultBridges = java.util.WeakHashMap<EngineSession, RoomVaultBridge>()

    /** Last-seen wallet state, so event collectors only emit on CHANGE. */
    private var lastWalletChainIds: Map<com.roombrowser.domain.wallet.model.ChainType, com.roombrowser.domain.wallet.model.NetworkConfig> = emptyMap()
    private var lastWalletEvmAddresses: List<String> = emptyList()

    lateinit var downloadEngine: DownloadEngine
        private set

    private var httpClient: OkHttpClient = OkHttpClient()

    var pageState by mutableStateOf(PageState())
        private set

    /**
     * The loading bar's percentage, split out of [pageState] on purpose.
     *
     * WHY A SECOND STATE OBJECT: `onProgress` fires on every engine progress
     * tick, and `BrowserContent` reads `pageState` at its very top — so a
     * progress field inside the data class invalidated the WHOLE content
     * scope per tick (omnibox semantics string included) to move a 2.5dp
     * bar. The int state below is read only where the bar composes, so a
     * tick now invalidates that one leaf. [pageState.progress] is still
     * maintained at its step changes (load start / finish) for any reader
     * that wants the coarse value; only the per-tick updates bypass it.
     */
    var pageProgress by mutableIntStateOf(0)
        private set

    /**
     * The find bar's live answer: which match is highlighted and how many
     * exist, or null when no search is live. Kept as a pair in a single state
     * so the "3/17" label composes from one read (two separate ints would
     * recompose the label twice per update for no gain). Reset by every fresh
     * query — a stale "17" from the last search is worse than no number.
     */
    var findMatches by mutableStateOf<Pair<Int, Int>?>(null)
        private set

    var pageError by mutableStateOf<PageError?>(null)
        private set

    /**
     * The long-pressed link awaiting the user's context-menu choice, or null
     * when no menu is up. The engine supplies the pair (target URL + the
     * image's own src when the hit involved a picture) from its hit test; the
     * sheet is built from it and every choice re-enters through
     * loadUrl/download/clipboard, so the state is material rather than a
     * command.
     */
    var linkMenu by mutableStateOf<LinkMenu?>(null)

    /**
     * Menu material for a long-pressed link (see [linkMenu]). [image] is
     * blank for a plain text link and equal to [url] for a bare image — the
     * image rows show only when there is a distinct picture to act on.
     */
    data class LinkMenu(val url: String, val image: String)

    /**
     * Short identity for THIS ViewModel, carried on every RoomNav line.
     *
     * WHY (CI 36949239247/36944983033): one BrowserActivity lifecycle can
     * build two or three ViewModels back to back — a CLEAR_TASK relaunch, the
     * self-restart for a profile rebind, a launcher start racing the test's
     * own — and they all log under the same tag from the same pid. Reading
     * an interleaved trace, "selectTab" and "openNewTab" looked like one
     * instance contradicting itself, when they were two instances with
     * different tabs. The id makes the owner of every line explicit.
     */
    val navId: String = Integer.toHexString(System.identityHashCode(this)).takeLast(4)
    var shieldsState by mutableStateOf(ShieldsState())
        private set
    var tabs by mutableStateOf<List<TabEntity>>(emptyList())
        private set
    var activeTabId by mutableStateOf<String?>(null)
        private set
    var bookmarks by mutableStateOf<List<BookmarkEntity>>(emptyList())
        private set
    var recentHistory by mutableStateOf<List<HistoryEntity>>(emptyList())
        private set
    var downloads by mutableStateOf<List<DownloadEntity>>(emptyList())
        private set

    /**
     * Live transfer rates, id -> bytes per second. Not persisted and not part
     * of the download record: a speed is a measurement of a moment, and a stored
     * one would be replayed to the user as if it were current.
     */
    var downloadSpeeds by mutableStateOf<Map<Long, Long>>(emptyMap())
        private set
    var globalSettings by mutableStateOf(BrowserGlobalSettings())
        private set
    var dnsState by mutableStateOf<DnsMonitor.DnsState>(DnsMonitor.DnsState.System)
        private set
    var netState by mutableStateOf<NetworkIdentity.NetState>(NetworkIdentity.NetState.Idle)
        private set
    var privacyStats by mutableStateOf<Map<String, Int>>(emptyMap())
        private set
    var readerContent by mutableStateOf<ReaderContent?>(null)
        private set

    /** All profiles (for the quick switcher). */
    var allProfiles by mutableStateOf<List<Profile>>(emptyList())
        private set

    /** Transient UI messages consumed by the Compose layer. */
    val snackbar = MutableStateFlow<String?>(null)

    /**
     * A transient message that can DO something — the "Open" on a finished
     * download's snackbar, the "Undo" on a closed tab's. The Compose layer
     * shows message + actionLabel and runs [onAction] when the user taps the
     * action. Plain text messages keep using [snackbar]; the two flows exist
     * because every existing message is actionless and widening the one type
     * would have touched every emit site in the file.
     */
    val uiMessage = MutableStateFlow<UiMessage?>(null)

    /** The payload of [uiMessage]: text, an optional action, what it does. */
    class UiMessage(val message: String, val actionLabel: String, val onAction: () -> Unit)

    // ---------- Macro automation ----------

    /** Recorder state for the indicator + controls the chrome binds to. */
    var macroRecordState by mutableStateOf(
        com.roombrowser.browser.macro.MacroRecordState.IDLE
    )
        private set

    /** Step count while recording (badge) — bumped by the recorder's listener. */
    var macroRecordSteps by mutableIntStateOf(0)
        private set

    /** Runner progress for the playback HUD. */
    var macroRunProgress by mutableStateOf(com.roombrowser.browser.macro.MacroRunner.Progress())
        private set

    val macroRecorder = com.roombrowser.browser.macro.MacroRecorderController(
        viewModelScope, MacroHostBridge()
    )

    val macroRunner = com.roombrowser.browser.macro.MacroRunner(
        viewModelScope, MacroHostBridge()
    )

    init {
        macroRecorder.addListener { state, count ->
            macroRecordState = state
            macroRecordSteps = count
        }
        macroRunner.addListener { progress ->
            macroRunProgress = progress
        }
    }

    // ---------- Macro controls (chrome UI entry points) ----------

    /** Starts recording on the active tab; false on the homepage (no page). */
    fun macroStartRecording(): Boolean {
        val ok = macroRecorder.start(activeTabId)
        if (!ok) {
            emitMessage("Macros record on a web page — open one first")
        }
        return ok
    }

    fun macroPauseOrResumeRecording() {
        when (macroRecorder.state) {
            com.roombrowser.browser.macro.MacroRecordState.RECORDING -> macroRecorder.pause()
            com.roombrowser.browser.macro.MacroRecordState.PAUSED -> macroRecorder.resume()
            else -> Unit
        }
    }

    /** Stop: parks the recording for the editor handoff. */
    fun macroStopRecording() {
        macroRecorder.stop { def ->
            lastRecording = def
        }
    }

    fun macroCancelRecording() {
        macroRecorder.cancel()
        lastRecording = null
    }

    /** Runs a stored macro on the active tab (variables bound by the caller). */
    fun macroRun(def: com.roombrowser.domain.macro.MacroDefinition, variables: Map<String, String>): Boolean {
        if (macroRunner.isBusy()) {
            emitMessage("A macro is already running — stop it first")
            return false
        }
        return macroRunner.start(def, variables)
    }

    // ---------- Macro pick (tap-to-place coordinates for the editor) ----------

    /**
     * Active pick request, or null. "POINT" captures one tap; "DRAG_START"
     * and "DRAG_END" capture the two endpoints of a swipe. The chrome shows
     * the pick overlay while this is non-null.
     */
    var macroPickKind by mutableStateOf<String?>(null)
        private set

    private var macroPickToken: String? = null

    /** Set by the chrome to observe a resolved pick (it owns the toast). */
    var onMacroPickResolved: ((com.roombrowser.domain.macro.MacroPick) -> Unit)? = null

    /** The editor (default process) asked for a pick; carry the token through. */
    fun beginMacroPick(kind: String, token: String) {
        macroPickToken = token
        macroPickKind = kind
    }

    fun cancelMacroPick() {
        macroPickKind = null
        macroPickToken = null
    }

    /**
     * A tap inside the pick overlay. View pixels → CSS pixels (the scale
     * MacroStep carries and the runner converts back from), then the page
     * probe names what sits there. The answer goes back to the editor as a
     * one-shot file keyed by the request token — a fresh file per request
     * cannot go stale the way a cross-process SharedPreferences cache does.
     */
    fun resolveMacroPickAt(viewX: Float, viewY: Float) {
        val kind = macroPickKind ?: return
        val token = macroPickToken ?: return
        val bridge = MacroHostBridge()
        val view = bridge.macroEngineView() ?: run { cancelMacroPick(); return }
        bridge.macroEval(com.roombrowser.browser.macro.MacroPickProbe.viewportWidthJs()) { widthRaw ->
            val viewWidth = view.width.toFloat().coerceAtLeast(1f)
            // evaluateJs answers with the JSON-ENCODED form of the script's
            // value — a bare number arrives quoted ("393"). unescapeJson
            // strips that one layer; skipping it made every width read fall
            // back to the view width, i.e. a scale of 1 that wrote VIEW
            // pixels instead of CSS pixels on any density != 1 device.
            val vw = unescapeJson(widthRaw.orEmpty())
                ?.toFloatOrNull()?.takeIf { it > 0f } ?: viewWidth
            val cssX = (viewX * vw / viewWidth).toInt().coerceIn(0, vw.toInt().coerceAtLeast(1) - 1)
            val cssY = (viewY * vw / viewWidth).toInt()
            bridge.macroEval(com.roombrowser.browser.macro.MacroPickProbe.probeJs(cssX, cssY)) { raw ->
                var selector: String? = null
                var pickedKind = "NONE"
                var tag: String? = null
                var text: String? = null
                val decoded = unescapeJson(raw.orEmpty())
                if (!decoded.isNullOrBlank()) {
                    runCatching {
                        val obj = JSONObject(decoded)
                        if (obj.optBoolean("ok", false)) {
                            selector = obj.optString("selector", "").ifBlank { null }
                            pickedKind = obj.optString("selectorKind", "NONE")
                            tag = obj.optString("tag", "").ifBlank { null }
                            text = obj.optString("text", "").ifBlank { null }
                        }
                    }
                }
                val pick = com.roombrowser.domain.macro.MacroPick(
                    token = token,
                    kind = kind,
                    x = cssX.toFloat(),
                    y = cssY.toFloat(),
                    selector = selector,
                    selectorKind = if (selector == null) "NONE" else pickedKind,
                    tagName = tag,
                    text = text
                )
                runCatching {
                    java.io.File(
                        getApplication<Application>().filesDir,
                        "macro_pick_$token.json"
                    ).writeText(com.roombrowser.domain.macro.MacroPick.encode(pick))
                }
                macroPickKind = null
                macroPickToken = null
                onMacroPickResolved?.invoke(pick)
            }
        }
    }

    fun macroPauseOrResumeRun() {
        when (macroRunner.state) {
            com.roombrowser.browser.macro.MacroRunner.State.RUNNING -> macroRunner.pause()
            com.roombrowser.browser.macro.MacroRunner.State.PAUSED -> macroRunner.resume()
            else -> Unit
        }
    }

    fun macroStopRun() = macroRunner.stop()

    /** True when Back should stop a running macro instead of touching navigation. */
    fun macroBackHandled(): Boolean {
        if (macroRunner.state == com.roombrowser.browser.macro.MacroRunner.State.RUNNING ||
            macroRunner.state == com.roombrowser.browser.macro.MacroRunner.State.PAUSED
        ) {
            macroRunner.stop()
            emitMessage("Macro stopped")
            return true
        }
        return false
    }

    /**
     * A run request from the Macro library (a separate process): the id of
     * the macro to run plus the launch variables the user bound. The screen
     * consumes it in a LaunchedEffect — once — and clears it through
     * [takeMacroRunRequest].
     */
    var macroRunPending by mutableStateOf<MacroRunRequest?>(null)

    fun takeMacroRunRequest(): MacroRunRequest? {
        val request = macroRunPending
        macroRunPending = null
        return request
    }

    /** Resolves and runs a library request; reports through the snackbar. */
    fun macroRunFromLibrary(request: MacroRunRequest) {
        viewModelScope.launch {
            val def = browserRepo.macro(profileId, request.macroId)
            if (def == null) {
                emitMessage("That macro is gone — it may have been deleted")
                return@launch
            }
            if (!macroRun(def, request.variables)) {
                emitMessage("Could not start the macro")
            }
        }
    }

    // ---------- Reset settings to default ----------

    /**
     * Returns THIS profile's preferences to the app defaults.
     *
     * What survives on purpose — everything that IS the profile rather than
     * a preference about it: the fingerprint seed and device id (identity,
     * not settings — see ProfileManager.create, which mints them), the
     * theme snapshot, and every byte of browsing data (cookies, sessions,
     * logins, history, bookmarks, downloads, notes, macros, wallets,
     * passwords). Only the `settings_json` column of THIS profile's row is
     * rewritten; no other row is touched and no engine storage is cleared.
     */
    fun resetSettingsToDefault() {
        viewModelScope.launch {
            val current = profile.settings
            val defaults = com.roombrowser.domain.model.ProfileSettings(
                // Identity, not preference: resetting these would hand the
                // profile a new fingerprint and break the sessions it kept.
                fingerprintSeed = current.fingerprintSeed,
                deviceId = current.deviceId
            )
            runCatching { updateSettings(defaults) }
                .onSuccess { emitMessage("Settings reset to default — browsing data untouched") }
                .onFailure { emitMessage(it.message ?: "Could not reset settings") }
        }
    }

    /** Snapshot of the last finished recording, for the editor handoff. */
    var lastRecording by mutableStateOf<com.roombrowser.domain.macro.MacroDefinition?>(null)
        private set

    /**
     * The bridge both macro engines share. Every method answers for the
     * ACTIVE tab only — a macro (recording or running) is a thing of the
     * tab the user is looking at, and this is where the app keeps that
     * promise.
     */
    private inner class MacroHostBridge :
        com.roombrowser.browser.macro.MacroRecorderHost,
        com.roombrowser.browser.macro.MacroRunnerHost {

        override fun macroEval(script: String, onResult: (String?) -> Unit) {
            // evaluateJs is main-thread by contract; hop there explicitly so
            // a recorder pull from any thread cannot touch the engine off
            // its looper.
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main) {
                activeSession?.evaluateJs(script) { onResult(it) }
            }
        }

        override fun macroActiveTabId(): String? = activeTabId

        override fun macroTabExists(tabId: String): Boolean =
            tabs.any { it.id == tabId }

        override fun macroEngineView(): android.view.View? =
            activeSession?.view

        override fun macroLoadUrl(url: String) {
            val (_, resolved) = com.roombrowser.domain.engine.UrlIntelligence.classify(
                url, profileSettings().searchEngineId
            )
            if (resolved.isNotBlank()) loadUrl(resolved)
        }

        override fun macroGoBack() = goBack()
        override fun macroGoForward() = goForward()
        override fun macroReload() = reload()

        override fun macroSelectTabIndex(index: Int): Boolean {
            val open = tabs.filter { !it.isPrivate }
            val target = open.getOrNull(index) ?: return false
            if (target.id == activeTabId) return true
            selectTab(target.id)
            return true
        }

        override fun macroTabIndexFor(label: String): Int? {
            val open = tabs.filter { !it.isPrivate }
            return open.indexOfFirst {
                it.title.startsWith(label, ignoreCase = true) || label.startsWith(it.title, ignoreCase = true)
            }.takeIf { it >= 0 }
        }

        override fun macroNewTab(url: String) {
            loadUrl(url, newTab = true)
        }

        override fun macroCapturePixels(onResult: (android.graphics.Bitmap?) -> Unit) {
            activeSession?.capturePixels(onResult) ?: onResult(null)
        }

        override fun macroSaveCheckpoint(name: String, bitmap: android.graphics.Bitmap): String {
            // Checkpoints land in the app's pictures-adjacent macro dir,
            // per profile, so they never mix across profiles and never touch
            // browsing data. A failure answers a plain "(unsaved)" — a
            // checkpoint is a bonus, never a run-breaking asset.
            return try {
                val outDir = java.io.File(
                    getApplication<Application>().getExternalFilesDir(
                        android.os.Environment.DIRECTORY_PICTURES
                    ) ?: getApplication<Application>().filesDir,
                    "macro-checkpoints/${profileId.safeSuffix}"
                )
                outDir.mkdirs()
                val stamp = java.text.SimpleDateFormat(
                    "yyyyMMdd-HHmmss", java.util.Locale.US
                ).format(java.util.Date())
                val safe = name.replace(Regex("[^A-Za-z0-9-_ ]"), "").take(24).trim()
                    .ifBlank { "checkpoint" }
                val file = java.io.File(outDir, "$stamp-$safe.png")
                java.io.FileOutputStream(file).use { fos ->
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, fos)
                }
                file.name
            } catch (e: Exception) {
                Log.w("MacroRunner", "checkpoint save failed: ${e.message}")
                "(unsaved)"
            }
        }
    }

    /** Set once the persisted-tab restore finished — incoming navigation
     *  requests (EXTRA_INITIAL_URL, QR, share-intents) wait for it so they
     *  can never be overridden by the restore picking the first tab. */
    private val restored = MutableStateFlow(false)

    /**
     * True while a profile-network warning decision is PENDING: no URL may
     * load. Armed from a fresh [NetworkIdentity.checkOnOpen] conflict or
     * from the persisted pending decision (process death can never bypass
     * it); released only by an explicit user decision in
     * NetworkWarningActivity.
     */
    private val networkGate = MutableStateFlow(false)

    /** Gate as observable state (BrowserActivity re-launches the warning
     *  activity while it stands — system Back can never dismiss it). */
    val networkGateState: StateFlow<Boolean> = networkGate

    /** Persisted conflict payload behind the pending decision — feeds the
     *  NetworkWarningActivity intent extras. */
    var pendingNetWarning: PendingNetDecision? = null
        private set

    /** One-shot counter: >0 asks BrowserScreen to (re)open the profile
     *  quick switcher ("Switch Profile" decision on the network warning). */
    val quickSwitcherSignal = MutableStateFlow(0)

    /**
     * A screen the agent asked for, as a route key from
     * [com.roombrowser.domain.agent.AgentAppActions.IN_APP_ROUTES], or null.
     * The route itself lives in BrowserScreen's own state, so it has to be
     * handed over as a request the screen consumes (and then clears) rather
     * than set from here.
     */
    val screenRequest = MutableStateFlow<String?>(null)

    /** The live engine session of the ACTIVE tab — each tab owns its own
     *  engine (kept alive in its TabManager session while in the background).
     *  Compose state, so EngineViewHost swaps the attached engine the moment
     *  this changes (never into a stale parent, never a missed reattach). */
    var activeSession: EngineSession? by mutableStateOf<EngineSession?>(null)
        private set

    /**
     * The Developer Tools surface's state and its per-tab inspectors.
     *
     * Held here, not in a composable, because three of its four teardown paths
     * are tab- and engine-lifecycle events this class already owns.
     */
    val devtools = com.roombrowser.devtools.DeveloperToolsManager()

    /**
     * Tabs owned by agent work, with the owner that pinned each: "chat" is a
     * running chat turn's tab, "task" is a scheduled run's visible page. A MAP
     * and not a single slot because the two writers used to share one nullable
     * field — a task host's close() would null the slot while a chat turn was
     * mid-run, un-pinning the turn's tab against LRU eviction. Per-owner pins
     * cannot lift each other's tab, and [evictStaleWebViews] consults ALL of
     * them, so both kinds of work are safe under the live-engine budget at the
     * same time. See [pinTabForAgent].
     */
    private val agentPins = mutableMapOf<String, String>()

    /**
     * The tabs a scheduled run's visible page currently occupies. The panel's
     * tab-follow reads this: a task's tab is open so the run's page really
     * renders, and the panel must neither re-bind a chat onto it nor wipe the
     * chat the user was reading when the run takes the screen — see
     * [BrowserAgentController.onActiveTabChanged], which refuses these ids.
     */
    private val taskTabIds = mutableSetOf<String>()

    /** Latest page-load event (see [PageEvent]) — for the agent's nav waiting. */
    @Volatile
    var lastPageEvent: PageEvent? = null
        private set

    /** AI agent controller (chat + autonomous browsing) for this profile. */
    val agent: BrowserAgentController = BrowserAgentController(
        application, profileId, this, OkHttpClient()
    )

    /** "Ask this page" — the one-shot page-grounded assistant. */
    val pageAssistant: PageAssistantController by lazy {
        PageAssistantController(application, OkHttpClient())
    }

    /**
     * Captures the ACTIVE tab's visible text for the page assistant, through
     * the same main-thread evaluateJs hop the macro host uses. evaluateJs
     * answers with the JSON-ENCODED form of the script's value (see the
     * macro pick probe), so a JSON string literal is decoded back; anything
     * else passes through raw. [onReady] fires with title/url even when the
     * capture comes back empty — the controller then refuses the ask with an
     * honest message instead of letting the model invent a page.
     */
    fun assistantPageContext(onReady: (com.roombrowser.domain.assistant.PageContext) -> Unit) {
        val session = activeSession ?: return
        val url = pageState.url
        val title = pageState.title
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main) {
            session.evaluateJs("document.body ? (document.body.innerText || '') : ''") { raw ->
                onReady(
                    com.roombrowser.domain.assistant.PageContext(
                        title = title,
                        url = url,
                        text = decodeEvaluatedString(raw)
                    )
                )
            }
        }
    }

    /** evaluateJs returns the JSON-ENCODED answer: a JSON string literal
     *  decodes to the text itself, anything else passes through raw. */
    private fun decodeEvaluatedString(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null" || raw == "undefined") return ""
        return runCatching {
            (kotlinx.serialization.json.Json.parseToJsonElement(raw)
                as? kotlinx.serialization.json.JsonPrimitive)?.content
        }.getOrNull() ?: raw
    }

    /** Site-settings snapshot for the interception thread (thread-safe). */
    @Volatile
    private var siteSettingsSnapshot: Map<String, SiteSettingEntity> = emptyMap()

    /**
     * Trailing-window coalescer for the shields refresh (F-05). `onBlocked`
     * fires once per blocked SUB-RESOURCE — a tracker-heavy page produces
     * 30-80 calls in the first seconds of a load, and every one used to run
     * two suspend DB queries (`statCountsForHost` + `siteSetting`) and write
     * `shieldsState`. The counts are eventually-consistent UI, so one refresh
     * ~500ms after the LAST call of the burst shows exactly the same numbers.
     * Lazy so a session that never blocks anything never starts it.
     */
    private val shieldsRefresh by lazy {
        TrailingDebounce(viewModelScope, SHIELDS_REFRESH_DEBOUNCE_MS) { readShieldsForCurrentPage() }
    }

    /**
     * Coalescer for `persistTab`'s DB writes (F-10). A page load used to fire
     * a read-modify-write per page event (start for background tabs, finish,
     * and the finish's touch), and every write re-emitted `observeTabs`. Now
     * the writes merge per tab id and land as ONE upsert after the burst; the
     * merged values are exactly what the last write of the burst would have
     * persisted on its own. The synchronous `tabManager.setPageUrl` index
     * update stays per-event — it is the reverse index the interception
     * thread judges sub-resources by, and it never touches the DB.
     */
    private val tabWrites by lazy {
        TabWriteCoalescer(viewModelScope, TAB_WRITE_COALESCE_MS, ::performTabWrite)
    }

    /**
     * Batcher for blocked-resource recording (F-05). Every block used to cost
     * one coroutine launch plus one INSERT; a burst of trackers cost 30-80 of
     * them alongside the page's own load work. Blocks now queue in a channel
     * and land as one coroutine's sequential inserts per ~500ms window — every
     * single block still reaches the DB (a trailing drain flushes whatever is
     * queued when the ViewModel's scope is torn down). Runs on an IO child
     * scope of viewModelScope, so it is structured: cancelled with the
     * ViewModel, never leaked.
     */
    private val blockRecorder by lazy {
        BlockRecorder(
            scope = CoroutineScope(viewModelScope.coroutineContext + Dispatchers.IO),
            windowMs = BLOCK_FLUSH_MS,
            flush = ::persistBlockBatch
        )
    }

    /**
     * Whether the ACTIVE session is showing fullscreen media.
     *
     * A STATE, NOT A VIEW: the engine renders fullscreen content inside its
     * own view, so the app's only job is to drop its own chrome (and hide the
     * system bars) while this is true.
     */
    var isFullscreen by mutableStateOf(false)
        private set

    /** Pending permission requests from the web engine. */
    var pendingPermission by mutableStateOf<PendingPermission?>(null)
        private set

    /**
     * A camera/microphone request the page is waiting on.
     *
     * [requesterOrigin] is `request.origin` — the origin that ASKED, which is
     * a frame's origin when a cross-origin iframe asked, not the hosting
     * page's. The sheet names this one; naming [pageUrl] instead would pin a
     * third-party frame's camera request on the site the user is reading,
     * which is the same misattribution the wallet sheets refuse when they
     * name the engine-verified host rather than the page's claim.
     */
    data class PendingPermission(
        val responder: PermissionResponder,
        val kinds: Set<PermissionKind>,
        val pageUrl: String,
        val requesterOrigin: String
    )

    var pendingGeolocation by mutableStateOf<PendingGeolocation?>(null)
        private set

    data class PendingGeolocation(
        val origin: String?,
        val responder: PermissionResponder,
        val host: String
    )

    /**
     * An outstanding HTTP Basic/Digest challenge. Carries an identity guard
     * ([pageUrl]) for the same reason the permission prompts do: a second
     * page's challenge must never be answered by the dialog the user is
     * looking at.
     */
    var pendingHttpAuth by mutableStateOf<PendingHttpAuth?>(null)
        private set

    data class PendingHttpAuth(
        val host: String,
        val realm: String,
        val pageUrl: String,
        val proceed: (String, String) -> Unit,
        val cancel: () -> Unit
    )

    /**
     * A `<input type=file>` request from the page, waiting for the user to pick.
     * Held as state so the browser UI launches the picker and answers it; the
     * engine's own callback stays unanswered until [answerFileChooser] runs,
     * and an unanswered one is an input that never settles.
     */
    data class FileChooserRequest(val intent: Intent, val accept: (Array<Uri>?) -> Unit)

    var pendingFileChooser by mutableStateOf<FileChooserRequest?>(null)
        private set

    fun onFileChooserRequest(intent: Intent, accept: (Array<Uri>?) -> Unit) {
        // A page may ask twice; the older request is cancelled rather than
        // dropped, because a dropped one leaves its input waiting forever.
        pendingFileChooser?.accept?.invoke(null)
        pendingFileChooser = FileChooserRequest(intent, accept)
    }

    /** Answer the outstanding request, if any. `null` means the user cancelled. */
    fun answerFileChooser(uris: Array<Uri>?) {
        pendingFileChooser?.accept?.invoke(uris)
        pendingFileChooser = null
    }

    /**
     * A date/time field the page activated, waiting for the browser UI to
     * show its native picker.
     *
     * The engine cannot show the dialog itself: its WebViews are created
     * with the application context (they deliberately outlive activities),
     * which carries no window a dialog could attach to -- so the tap is
     * bridged out to here and the UI layer, which owns the activity, shows
     * the picker. Held as state like the file chooser for the same reasons:
     * an unanswered request is a field that never settles, and a second
     * activation cancels the first rather than dropping it.
     */
    data class DateTimePickRequest(
        val type: String,
        val value: String,
        val min: String,
        val max: String,
        val respond: (String?) -> Unit
    )

    var pendingDatePick by mutableStateOf<DateTimePickRequest?>(null)
        private set

    fun requestDatePick(type: String, value: String, min: String, max: String, respond: (String?) -> Unit) {
        pendingDatePick?.respond?.invoke(null)
        pendingDatePick = DateTimePickRequest(type, value, min, max, respond)
    }

    /** Answer the outstanding pick, if any. `null` means the user dismissed the dialog. */
    fun answerDatePick(value: String?) {
        pendingDatePick?.respond?.invoke(value)
        pendingDatePick = null
    }

    /**
     * One choosable option of a `<select>` the page opened, as the engine's
     * page-side script inventoried it. [selected] is what the field held at
     * activation — the dialog opens on it. Disabled options are dropped
     * before this state: they cannot be chosen, and the page-side deliver
     * keeps their selectedness exactly as the page left it.
     */
    data class SelectOption(
        val value: String,
        val label: String,
        val selected: Boolean
    )

    /**
     * A `<select>` dropdown the page opened, waiting for the browser UI to
     * show its list dialog. Same windowless-dialog story as
     * [DateTimePickRequest]: Chromium's select popup needs a window the
     * engine's WebViews hold none of. A `multiple` select's answer is the
     * chosen values joined on U+0000 — that field's value is its options'
     * selectedness, not a string. [nonce] breaks data-class equality for
     * two identical dropdowns in a row, exactly like [JsDialogRequest]'s.
     */
    data class SelectPickRequest(
        val multiple: Boolean,
        val options: List<SelectOption>,
        val nonce: Long,
        val respond: (String?) -> Unit
    )

    var pendingSelectPick by mutableStateOf<SelectPickRequest?>(null)
        private set

    /**
     * Publish a dropdown for the UI. A second dropdown supersedes the first
     * — the old select is answered with nothing, exactly like the date
     * pick's supersede rule — and so does a date pick, because both go
     * through the one dialog slot the UI layer shows at a time.
     */
    private fun requestSelectPick(
        multiple: Boolean,
        options: List<SelectOption>,
        respond: (String?) -> Unit
    ) {
        pendingSelectPick?.respond?.invoke(null)
        pendingDatePick?.let {
            pendingDatePick = null
            it.respond(null)
        }
        pendingSelectPick = SelectPickRequest(multiple, options, System.nanoTime(), respond)
    }

    /**
     * Answer the outstanding dropdown: the chosen value, the chosen values
     * joined on U+0000 for a `multiple` select, or null for a dismissal.
     */
    fun answerSelectPick(value: String?) {
        pendingSelectPick?.respond?.invoke(value)
        pendingSelectPick = null
    }

    /**
     * The page's dropdown inventory, as the engine's page-side script
     * serialized it — page-controlled, so anything malformed is skipped
     * rather than trusted, and a list that parses to nothing is answered
     * upstream with no dialog. Disabled options are dropped here: the
     * dialog offers only what can be chosen. Unit tests cannot follow into
     * org.json (the JVM stub returns defaults); the dropdown e2e exercises
     * the parse for real.
     */
    private fun parseSelectOptions(options: String): List<SelectOption> {
        val out = mutableListOf<SelectOption>()
        runCatching {
            val arr = JSONArray(options)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optBoolean("d")) continue
                val value = o.optString("v")
                if (value.isEmpty()) continue
                out += SelectOption(value, o.optString("l").ifEmpty { value }, o.optBoolean("s"))
            }
        }
        return out
    }

    /**
     * One live page dialog (`alert()` / `confirm()` / `prompt()`), waiting
     * for the UI's answer. Same shape as [DateTimePickRequest]: the engine's
     * WebViews hold no window a dialog could attach to, so the page's
     * script-blocked call waits HERE until the browser's own activity shows
     * a native one.
     *
     * [nonce] makes two IDENTICAL dialogs (same page, same message) distinct
     * requests: Compose keyed the effect on the data class, and two equal
     * requests in a row would look like one.
     */
    data class JsDialogRequest(
        val kind: Kind,
        val url: String,
        val message: String,
        val defaultValue: String,
        val nonce: Long,
        val respond: JsDialogRespond
    )

    /** The answer's shape per flavor: Boolean for alert/confirm, String? for prompt. */
    fun interface JsDialogRespond {
        fun answer(ok: Boolean, text: String?)
    }

    enum class Kind { ALERT, CONFIRM, PROMPT }

    var pendingJsDialog by mutableStateOf<JsDialogRequest?>(null)
        private set

    /**
     * Publish a page dialog for the UI. A second dialog supersedes the
     * first -- the old script's call must be unblocked, exactly like the
     * date pick's supersede rule.
     */
    private fun requestJsDialog(
        kind: Kind,
        url: String,
        message: String,
        defaultValue: String,
        respond: JsDialogRespond
    ) {
        pendingJsDialog?.let { it.respond.answer(false, null) }
        pendingJsDialog = JsDialogRequest(kind, url, message, defaultValue, System.nanoTime(), respond)
    }

    /** Answer the outstanding dialog: [text] only reaches a `prompt()`. */
    fun answerJsDialog(ok: Boolean, text: String? = null) {
        pendingJsDialog?.respond?.answer(ok, text)
        pendingJsDialog = null
    }

    /**
     * A page the user asked to keep, waiting for the browser UI to print it.
     *
     * The print sheet belongs to the Activity and the engine module only ever
     * holds an Application context, so the request travels to the UI as state
     * rather than being carried out here. [nonce] makes asking twice for the
     * same page a new request: two identical requests would compare equal and
     * the second print would never be raised.
     */
    data class PrintRequest(
        val tabId: String,
        val jobName: String,
        val nonce: Long = System.nanoTime()
    )

    var pendingPrint by mutableStateOf<PrintRequest?>(null)
        private set

    /** Clears the outstanding print request once the UI has raised the sheet. */
    fun answerPrint() {
        pendingPrint = null
    }

    /** Answers the outstanding challenge with credentials. */
    fun submitHttpAuth(user: String, password: String) {
        val pending = pendingHttpAuth ?: return
        pendingHttpAuth = null
        pending.proceed(user, password)
    }

    /**
     * Refuses the outstanding challenge. The engine MUST be answered — a
     * dropped handler leaves the navigation hanging forever — so dismissing
     * the dialog is a cancel, and the 401 that follows renders normally.
     */
    fun dismissHttpAuth() {
        val pending = pendingHttpAuth ?: return
        pendingHttpAuth = null
        pending.cancel()
    }

    /**
     * A sealed circle waiting for its passphrase, by circle id, or null.
     *
     * Unlike every other prompt in this class this one cannot be refused into a
     * default: the document genuinely cannot be fetched without an answer, so
     * the resolve is suspended on [circleAnswer] until the user replies or
     * dismisses, and dismissing is a refusal. It is raised by the resolution
     * rather than by the engine, which is why it is not an engine callback.
     */
    var pendingCirclePassphrase by mutableStateOf<String?>(null)
        private set

    private var circleAnswer: CompletableDeferred<CharArray?>? = null

    /** Answers the outstanding circle with a passphrase. */
    fun submitCirclePassphrase(passphrase: String) {
        val answer = circleAnswer ?: return
        circleAnswer = null
        pendingCirclePassphrase = null
        answer.complete(passphrase.toCharArray())
    }

    /** Refuses the outstanding circle, which leaves it on the error surface. */
    fun dismissCirclePassphrase() {
        val answer = circleAnswer ?: return
        circleAnswer = null
        pendingCirclePassphrase = null
        answer.complete(null)
    }

    /**
     * Drops the remembered sealed-circle passphrase. The next sealed circle opened in
     * this profile asks again; no circle content is cached anywhere for this to have to
     * invalidate, so that is the whole effect.
     */
    fun forgetCirclePassphrase() {
        viewModelScope.launch { circlePassphrases.forget(profileId) }
    }

    private suspend fun awaitCirclePassphrase(circleId: String): CharArray? {
        val answer = CompletableDeferred<CharArray?>()
        circleAnswer = answer
        pendingCirclePassphrase = circleId
        return try {
            answer.await()
        } finally {
            if (circleAnswer === answer) {
                circleAnswer = null
                pendingCirclePassphrase = null
            }
        }
    }

    /**
     * The wallet channel's payload is the engine's one-method envelope
     * (`{"method":"request","payload":<page request>}`); the bridge parses the
     * request the page built, so the inner string is what it is handed. The
     * facade deliberately fixes neither the vocabulary nor the envelope, so
     * this is the app's side of the transport.
     */
    private fun unwrapWalletEnvelope(payload: String): String = runCatching {
        val json = JSONObject(payload)
        if (json.optString("method") == "request") json.optString("payload") else payload
    }.getOrNull()?.takeIf { it.isNotEmpty() } ?: payload

    private val sessionCallbacks = object : RoomSessionListener.Callbacks {
        /**
         * The page host a sub-resource of [view] is judged against.
         *
         * shouldInterceptRequest fires for every engine, background tabs
         * included, so the answer has to come from the engine that fired.
         * The active engine is the one case where there is a fresher source
         * than the reverse index: `pageState.url` is updated the moment its
         * page commits, while the index is refreshed on the persistence
         * funnel. For any other engine the owner's indexed URL is the only
         * correct answer — the active tab's URL is a different page.
         *
         * The `?: pageState.url` is a deliberate fallback, not a preference:
         * an engine that owns no session (destroyed, or mid-teardown) has no
         * indexed URL, and every sub-resource it is still fetching must keep
         * being judged rather than silently unblocked.
         */
        override fun pageHostFor(session: EngineSession): String? {
            val url = if (session === activeSession) {
                pageState.url
            } else {
                tabManager.pageUrlFor(session) ?: pageState.url
            }
            return UrlIntelligence.hostOf(url)
        }
        override fun siteSettingFor(host: String): SiteSettingEntity? = siteSettingsSnapshot[host]
        override fun recordBlockEvent(host: String, category: String) {
            recordBlock(host, category)
        }
        override fun onBlocked(host: String, category: FilterEngine.FilterCategory) {
            // One call per blocked sub-resource: coalesced by the debounce
            // inside refreshShields (F-05) instead of costing its own pair of
            // DB queries — the burst's LAST call decides the final read.
            refreshShields()
        }
        override fun onHttpsUpgrade(host: String) {
            emitMessage("Upgraded to HTTPS: $host")
        }
        override fun onPopupBlocked(session: EngineSession) {
            recordBlock(UrlIntelligence.hostOf(pageState.url) ?: "", StatCategories.POPUP)
            emitMessage("Popup blocked")
        }
        override fun onSuspiciousSite(url: String, signals: List<String>) {
            emitMessage("Caution: ${signals.joinToString()}")
        }
        override fun onSignInRecovery(
            session: EngineSession,
            action: GoogleSignInRecovery.Action
        ) {
            // Only the tab the user is looking at gets to speak: a background
            // tab's sign-in retry must not flash a snackbar over its owner.
            if (session !== activeSession) return
            when (action) {
                GoogleSignInRecovery.Action.DESKTOP_RETRY ->
                    emitMessage("Google refused sign-in — retrying with a desktop identity")
                GoogleSignInRecovery.Action.COOKIE_RETRY ->
                    emitMessage("Still refused — clearing Google's cookies and retrying")
                GoogleSignInRecovery.Action.ADVICE -> emitMessage(
                    "Google keeps refusing sign-in here. Try another network " +
                        "(Wi-Fi ↔ mobile data), or run Google Sign-in Check from the page menu"
                )
                GoogleSignInRecovery.Action.NONE -> {}
            }
        }
        override fun onPageStarted(session: EngineSession, url: String) {
            // [session] is the engine that fired: everything below belongs to
            // the tab that OWNS it. pageState is the ACTIVE tab's view state
            // and is only ever written while the firing engine IS the active
            // one (a background tab's load must never repaint this tab).
            val owner = tabManager.idFor(session) ?: return
            Log.d(NAV_TAG, "vm=$navId onPageStarted url=$url active=${session === activeSession}")
            // Macro capture on the ACTIVE tab: a new document means the
            // probe's listeners died with the old one — reinstall them so
            // recording survives same-site navigations (the steps themselves
            // survive in the page's own sessionStorage; only the listeners
            // need rearming). NOT recorded as a step here: the page's own
            // probe pushes its NAVIGATE step on load, and link clicks are
            // already CLICK steps — a second one here would double-count.
            if (session === activeSession && macroRecorder.state == MacroRecordState.RECORDING) {
                session.evaluateJs(
                    com.roombrowser.browser.macro.MacroRecorderScripts.startJs()
                ) { }
            }
            if (session !== activeSession) {
                // A background tab navigating: the URL belongs to ITS row
                // (title stays as stored — the new document has none yet).
                persistTab(owner, UrlIntelligence.settledUrl(url, tabs.firstOrNull { it.id == owner }?.url))
                return
            }
            lastPageEvent = PageEvent.Started(url, SystemClock.elapsedRealtime())
            val started = UrlIntelligence.settledUrl(url, pageState.url)
            pageError = null
            pageState = pageState.copy(url = started, loading = true, progress = 5, isHomepage = false)
            pageProgress = 5
            // A navigation retires the vault offer: the login field it was
            // collected for belonged to the outgoing document. The save
            // prompt deliberately SURVIVES navigation — a form submit is
            // itself a navigation, and the user must still be able to save.
            invalidateVaultOfferOnNavigation()
            // Same reasoning for a pending camera/mic/location sheet, minus
            // the exception: nothing about the new document can justify the
            // old one's grant, so it is refused rather than carried over.
            invalidateWebPermissionRequests()
        }
        override fun onPageFinished(session: EngineSession, url: String, title: String, success: Boolean) {
            // ROUTING: the finish lands on the tab that OWNS the firing
            // engine. pageState / pageError / thumbnails / shields belong to
            // the ACTIVE tab only — a background tab's load must never write
            // into them nor into the active tab's row (the cross-tab
            // contamination: A finishing while B was active stamped A's
            // url/title onto B and flipped the omnibox back to A).
            val owner = tabManager.idFor(session) ?: return
            val active = session === activeSession
            // A freshly created WebView can fire a LATE finish for its
            // INITIAL about:blank commit at first attach — AFTER a real
            // navigation already started. (CI 75822ed: the artifact finish
            // flagged the tab as a homepage mid-load and the page content
            // swapped away; the real navigation never completed on screen.)
            // The artifact is ONLY meaningful while the tab still belongs
            // to the start page or to an EXPLICIT about:blank navigation.
            // The committed URL must be THIS tab's — pageState.url is the
            // ACTIVE tab's and says nothing about another tab's commit.
            // The check is deliberately TITLE-AGNOSTIC: WebClients passes
            // `view.title ?: url`, so the artifact can carry "about:blank"
            // as its title and a title-based test would never fire.
            // Otherwise it is a stale artifact: drop it and let the real
            // page's finish land.
            val committed = if (active) {
                pageState.url
            } else {
                tabs.firstOrNull { it.id == owner }?.url ?: ""
            }
            // A circle's commit IS about:blank, so the substitution has to happen before
            // the artifact test — otherwise the circle's own finish is the artifact, and
            // the tab keeps its spinner until something else navigates it.
            val settled = UrlIntelligence.settledUrl(url, committed)
            if (settled == "about:blank" &&
                committed != "about:home" && committed != "about:blank"
            ) {
                Log.d(NAV_TAG, "vm=$navId dropped stale about:blank finish (committed=$committed)")
                return
            }
            if (!active) {
                // A background tab finished: persist into ITS OWN row (the
                // row is the only store that outlives the engine) and record
                // the visit under ITS privacy flag — never the active tab's.
                Log.d(NAV_TAG, "vm=$navId onPageFinished (background) url=$url title=$title")
                persistTab(owner, settled, title)
                if (tabs.firstOrNull { it.id == owner }?.isPrivate != true) {
                    recordVisit(settled, title)
                }
                return
            }
            lastPageEvent = PageEvent.Finished(url, title, SystemClock.elapsedRealtime())
            Log.d(NAV_TAG, "vm=$navId onPageFinished url=$url title=$title")
            pageState = pageState.copy(
                url = settled,
                title = title,
                loading = false,
                progress = 100,
                secure = settled.startsWith("https://"),
                isHomepage = UrlIntelligence.isStartPage(settled, title)
            )
            pageProgress = 100
            // Routed by the engine's OWNER, never by "whatever is active": the
            // two coincide here, but the id comes from the view that fired.
            persistTab(owner, settled, title, touch = true)
            if (!pageState.isPrivate) recordVisit(settled, title)
            captureThumbnail()
            refreshShields()
            refreshStats()
        }
        override fun onHistoryChanged(session: EngineSession, canGoBack: Boolean, canGoForward: Boolean) {
            // The single source of truth for the Back / Forward buttons and
            // the system-Back web-history branch. Without this the nav bar
            // stayed grey forever (canGoBack was never reported).
            // Only the ACTIVE engine owns that UI state: a background tab's
            // history lives inside its own engine.
            if (session !== activeSession) return
            if (pageState.canGoBack != canGoBack || pageState.canGoForward != canGoForward) {
                pageState = pageState.copy(canGoBack = canGoBack, canGoForward = canGoForward)
            }
        }
        // NOTE: the WebView edition ALSO traced onReceivedHttpError and
        // onPageCommitVisible. The facade has no member for either (a
        // sub-resource HTTP status, and the first committable frame), so both
        // diagnostics are dropped rather than faked. Reported as a gap.

        override fun onReceivedError(
            session: EngineSession,
            url: String,
            kind: PageErrorKind,
            errorCode: Int,
            description: String?
        ) {
            // The error surface belongs to the ACTIVE tab — a background
            // failure must not paint an error page over the page on screen.
            if (session !== activeSession) return
            Log.d(NAV_TAG, "vm=$navId onReceivedError url=$url code=$errorCode kind=$kind")
            // The KIND is the engine-neutral answer this branches on. The
            // numeric code is each engine's own numbering and is deliberately
            // NOT compared, because the two editions do not share one.
            //
            // The kind says HOW the load failed, never whether the DEVICE is
            // at fault: TRANSPORT straight to "No Internet" told users their
            // network was down when only that one server was silent.
            // [PageFailure] makes that call from the connection's own state.
            pageError = when (kind) {
                PageErrorKind.DNS -> transportFailure(url, hostLookup = true)
                PageErrorKind.TRANSPORT -> transportFailure(url, hostLookup = false)
                else -> PageError.Generic(url, description)
            }
            pageState = pageState.copy(loading = false)
        }

        override fun onSslError(
            session: EngineSession,
            url: String,
            errorCode: Int,
            description: String?,
            certificate: EngineCertificate?
        ) {
            if (session !== activeSession) return
            pageError = PageError.Ssl(url, sslErrorText(errorCode), certificate)
            pageState = pageState.copy(loading = false)
        }

        override fun onHttpAuthRequest(
            session: EngineSession,
            host: String,
            realm: String,
            proceed: (String, String) -> Unit,
            cancel: () -> Unit
        ) {
            // A BACKGROUND engine must not raise a credential prompt over the
            // page the user is reading — and it cannot be left unanswered
            // either, so it is refused outright. The same rule the popup
            // transport follows.
            if (session !== activeSession) {
                cancel()
                return
            }
            // One challenge at a time. A second one arriving while a dialog is
            // up is refused rather than silently replacing the first, which
            // would strand the first handler.
            if (pendingHttpAuth != null) {
                cancel()
                return
            }
            pendingHttpAuth = PendingHttpAuth(
                host = host,
                realm = realm,
                pageUrl = session.url.orEmpty(),
                proceed = proceed,
                cancel = cancel
            )
        }
        override fun openInNewTab(url: String, isPrivate: Boolean) {
            viewModelScope.launch { openNewTab(url, isPrivate) }
        }

        override fun onProgress(session: EngineSession, progress: Int) {
            // Progress is pure ACTIVE-tab UI state — a background engine's
            // progress must not drive the bar the user is watching.
            if (session !== activeSession) return
            // The tick lands in the dedicated int state so ONLY the loading
            // bar's leaf recomposes (see [pageProgress]). pageState itself is
            // touched solely when `loading` actually flips — the two boundary
            // ticks that end or extend a load — which keeps the omnibox's
            // whole scope out of the per-tick invalidation.
            pageProgress = progress
            val loading = progress < 100
            if (pageState.loading != loading) {
                pageState = pageState.copy(loading = loading)
            }
        }

        override fun onFindResult(session: EngineSession, activeMatch: Int, matchCount: Int) {
            // Find state is ACTIVE-tab UI state for the same reason progress
            // is: the count belongs to the page the find bar is searching,
            // and that bar reads the active session only. Stale counts from
            // a session the user already left must not survive a switch.
            if (session !== activeSession) return
            findMatches = activeMatch to matchCount
        }

        override fun onTitleChanged(session: EngineSession, title: String) {
            // Only the ACTIVE engine's title paints the omnibox. A background
            // tab's title is NOT lost: its onPageFinished persists url+title
            // in ONE write to its own row — writing it here as well would be
            // a second, racing read-modify-write on that same row (it could
            // land after the finish and stamp the PRE-navigation URL back).
            if (session !== activeSession) return
            pageState = pageState.copy(title = title)
        }

        override fun onFullScreen(session: EngineSession, fullScreen: Boolean) {
            // A STATE, not a view: the engine owns the fullscreen surface and
            // renders it inside its own view, so the app only mirrors the
            // transition to get its own chrome out of the way. A background
            // tab's transition is not this tab's state.
            if (session !== activeSession) return
            isFullscreen = fullScreen
        }

        override fun onPermissionRequest(
            session: EngineSession,
            responder: PermissionResponder,
            kinds: Set<PermissionKind>,
            originUrl: String
        ) {
            // A background engine must not raise a grant sheet over the tab the
            // user is looking at. Answered with an explicit DENY rather than
            // left alone: an unanswered request leaves the page's promise
            // pending for the life of the document.
            if (session !== activeSession) {
                responder.deny()
                return
            }
            // The origin passed down IS the one that asked (a frame's origin
            // when a cross-origin iframe asked); the sheet names it. The page
            // half of the attribution is the session's own URL.
            viewModelScope.launch {
                answerOrRaise(responder, kinds, session.url ?: originUrl, originUrl, session)
            }
        }

        override fun onGeolocationRequest(
            session: EngineSession,
            origin: String?,
            responder: PermissionResponder
        ) {
            // Same rule as permissions: deny for a background engine instead of
            // leaving the request unanswered.
            if (session !== activeSession || origin == null) {
                responder.deny()
                return
            }
            val host = UrlIntelligence.hostOf(origin) ?: ""
            viewModelScope.launch {
                if (session !== activeSession) {
                    responder.deny()
                    return@launch
                }
                when (storedDecisionFor(host, setOf(PermissionKind.LOCATION))) {
                    PermissionDecision.BLOCK -> responder.deny()
                    PermissionDecision.ALLOW -> responder.grant()
                    // No stored answer: ask. Nothing is retained in the
                    // engine's own per-origin store (see respondGeolocation) —
                    // a decision the user can neither see nor revoke does not
                    // belong there.
                    else -> {
                        retirePendingGeolocation()
                        pendingGeolocation = PendingGeolocation(origin, responder, host)
                    }
                }
            }
        }

        override fun onFileChooserRequest(intent: Intent, accept: (Array<Uri>?) -> Unit) =
            this@BrowserViewModel.onFileChooserRequest(intent, accept)

        override fun onDateTimePickRequest(
            session: EngineSession,
            type: String,
            value: String,
            min: String,
            max: String,
            respond: (String?) -> Unit
        ) {
            // A background tab cannot have received the tap that activated
            // the field, and a picker over the wrong tab's page would write
            // the answer to an input the user cannot see. Answer nothing.
            if (session !== activeSession) {
                respond(null)
                return
            }
            requestDatePick(type, value, min, max, respond)
        }

        override fun onSelectPickRequest(
            session: EngineSession,
            multiple: Boolean,
            value: String,
            options: String,
            respond: (String?) -> Unit
        ) {
            // Same rule as the date pick: a dropdown the user cannot tie to
            // the page they are reading is not this surface's to show.
            if (session !== activeSession) {
                respond(null)
                return
            }
            val choosable = parseSelectOptions(options)
            if (choosable.isEmpty()) {
                // Nothing choosable — an empty or all-disabled list, or
                // JSON the page never should have sent. A dialog with
                // nothing to pick is worse than no dialog, and the field
                // keeps the value it already holds.
                respond(null)
                return
            }
            requestSelectPick(multiple, choosable, respond)
        }

        override fun onJsAlert(
            session: EngineSession,
            url: String,
            message: String,
            respond: (Boolean) -> Unit
        ) {
            // Same rule as the pickers: a dialog the user cannot tie to the
            // page they are reading is a phish waiting to happen. A
            // background tab's script still unblocks -- with Cancel.
            if (session !== activeSession) {
                respond(false)
                return
            }
            requestJsDialog(BrowserViewModel.Kind.ALERT, url, message, "") { ok, _ -> respond(ok) }
        }

        override fun onJsConfirm(
            session: EngineSession,
            url: String,
            message: String,
            respond: (Boolean) -> Unit
        ) {
            if (session !== activeSession) {
                respond(false)
                return
            }
            requestJsDialog(BrowserViewModel.Kind.CONFIRM, url, message, "") { ok, _ -> respond(ok) }
        }

        override fun onJsPrompt(
            session: EngineSession,
            url: String,
            message: String,
            defaultValue: String,
            respond: (String?) -> Unit
        ) {
            if (session !== activeSession) {
                respond(null)
                return
            }
            requestJsDialog(BrowserViewModel.Kind.PROMPT, url, message, defaultValue) { ok, text ->
                respond(if (ok) text else null)
            }
        }

        override fun onDownloadRequest(
            session: EngineSession,
            url: String,
            userAgent: String?,
            contentDisposition: String?,
            mimeType: String?,
            contentLength: Long,
            referer: String?
        ) {
            // The engine may not know a MIME type; the helper takes a String
            // and only uses it to pick a file extension when neither the
            // Content-Disposition nor the URL names one, so an empty string
            // lands on the same "download" fallback an absent type always did.
            val name = DownloadEngine.guessFileName(url, contentDisposition, mimeType ?: "")
            if (DownloadEngine.isPageLocal(url)) {
                // A blob:/data: URL names bytes that live inside this page, so
                // an HTTP client has nothing to fetch. The engine reads them
                // out of the document and hands back a stream instead.
                savePageLocalDownload(session, url, name, mimeType ?: "")
                return
            }
            // The engine's own request UA, not a fresh one: the download must
            // present the same device identity as the page that linked to it.
            // contentLength and referer travel with the row so a resume/retry
            // after a process death behaves like the original attempt.
            download(url, name, mimeType ?: "", userAgent, contentLength, referer)
        }

        /**
         * A long-pressed link only matters from the tab the user is looking
         * at: a background engine's sheet would land over whatever page is
         * actually on screen. The menu's material is the engine-supplied hit
         * (url + anchor text); the sheet never executes anything itself --
         * every choice re-enters through loadUrl/download/copy, so the menu
         * adds no new trust path.
         */
        override fun onLinkLongPressed(session: EngineSession, url: String, image: String) {
            if (session !== activeSession) return
            linkMenu = LinkMenu(url, image)
        }

        override fun openNewWindow(session: EngineSession, url: String) {
            // The second of two checks: the navigation listener already
            // refuses a popup from a background engine, but the active tab can
            // change while the popup's URL is being resolved, so ownership is
            // re-checked here against the tab that actually asked.
            if (session !== activeSession) return
            // THE POPUP INHERITS THE ASKER'S PRIVACY. A `window.open` from a
            // private tab used to be hardwired to a regular tab: the popup's
            // cookies went into the profile's on-disk jar (which the private
            // session's teardown never touches), its visit went into history,
            // and it survived the private tab it came from. The owner's row is
            // the authority; the active tab's own flag is the fallback for a
            // session the index has already lost (see [TabManager.ownerIsPrivate]).
            val ownerPrivate = tabManager.ownerIsPrivate(session, pageState.isPrivate)
            viewModelScope.launch { openNewTab(url, isPrivate = ownerPrivate) }
        }

        override fun openExternal(session: EngineSession, url: String) {
            // The same rule the popup gate and every prompt follow: a
            // background engine must not launch anything over the page the
            // user is reading. The navigation is already blocked engine-side,
            // so dropping here is silent and safe. (The popup transport can
            // fire this after the active tab changed while the target was
            // being resolved -- the same window openNewWindow re-checks.)
            if (session !== activeSession) return
            openExternalUrl(session, url)
        }

        /** A circle click. The tab's model URL is set here because the engine reports only
         *  the blank document it is handed — without it the omnibox keeps the old address. */
        override fun onCircleNavigation(session: EngineSession, url: String) {
            if (session === activeSession) {
                pageState = pageState.copy(
                    url = url,
                    title = "",
                    loading = true,
                    progress = 5,
                    isHomepage = false
                )
                pageProgress = 5
                pageError = null
            }
            viewModelScope.launch { beginLoad(session, url) }
        }

        /**
         * One upward message from a page-world bridge. The channel vocabulary
         * is the app's (the facade fixes none), and the payload is
         * page-controlled: it is handled exactly as hostilely as the
         * `@JavascriptInterface` string argument it replaces.
         */
        override fun onPageMessage(session: EngineSession, channel: String, payload: String) {
            when (channel) {
                PageBridgeChannels.VAULT -> vaultBridges[session]?.onMessage(payload)
                PageBridgeChannels.WALLET ->
                    walletBridges[session]?.onMessage(unwrapWalletEnvelope(payload))
            }
        }

        override fun currentUrl(): String? = pageState.url

        override fun isActiveEngine(session: EngineSession): Boolean = session === activeSession
    }

    /**
     * Attaches the ACTIVE session's engine view to [host], detaching whatever
     * was there before.
     *
     * WHY THE APP DOES NOT CALL addView ITSELF: attaching and detaching is the
     * ENGINE's business — the facade's KDoc says so, because GeckoView requires
     * its session to be released before another is attached, which a bare
     * `addView`/`removeView` cannot express. Called by EngineViewHost's update
     * block, which runs on every engine swap (activeSession is Compose state).
     */
    fun attachActiveSessionTo(host: android.view.ViewGroup) {
        val session = activeSession
        if (attachedSession !== session) {
            runCatching { attachedSession?.detach() }
            host.removeAllViews()
            attachedSession = session
            session?.attachTo(host)
        }
        // A navigation/restore queued while this engine had no parent (see
        // runWhenAttached) starts NOW — every load begins on an attached,
        // laid-out view. No-op when nothing is pending.
        session?.let { consumePendingActionFor(it) }
    }

    /** Releases whatever [attachActiveSessionTo] last attached. */
    fun detachAttachedSession() {
        runCatching { attachedSession?.detach() }
        attachedSession = null
    }

    /** The session currently attached to the Compose host, if any. */
    private var attachedSession: EngineSession? = null

    // ------------------------------------------------------------------
    // Answers to the engine's permission requests.
    //
    // The engine's callbacks (onPermissionRequest / onGeolocationPermissions)
    // are the entry point; the sheet is the only caller of the methods below,
    // and it runs on the UI thread — which is the thread the WebView requires:
    // a PermissionRequest settled off it is ignored and the page waits for the
    // life of the document.
    //
    // The ONE thing that can answer without the sheet is a decision already
    // stored for the site. Nothing in the app writes one — the sheet
    // deliberately does not persist, so it can honestly say "allowed for this
    // visit only" — but a restored profile backup carries the table with it
    // (ProfileRepositoryImpl.importBackup), and re-asking would silently throw
    // away an answer the user carried across. A stored decision is therefore
    // read and honoured, and "Clear site data" revokes it for the host.
    // ------------------------------------------------------------------

    /**
     * Answers [request] from the store when the site has a decision for every
     * one of [kinds], and otherwise raises the sheet.
     *
     * The store read is a suspend hop, so the answer is applied after one: the
     * engine may have been replaced while it ran, and a request from a page
     * that is gone must not be granted.
     */
    private suspend fun answerOrRaise(
        responder: PermissionResponder,
        kinds: Set<PermissionKind>,
        pageUrl: String,
        requesterOrigin: String,
        session: EngineSession
    ) {
        if (session !== activeSession) {
            responder.deny()
            return
        }
        val host = UrlIntelligence.hostOf(requesterOrigin) ?: ""
        when (storedDecisionFor(host, kinds)) {
            PermissionDecision.BLOCK -> responder.deny()
            PermissionDecision.ALLOW -> responder.grant()
            else -> {
                // The sheet shows one request at a time. A request still on
                // screen when a second arrives is refused rather than
                // overwritten: overwriting would leave the first page's promise
                // pending for the life of its document.
                retirePendingPermission()
                pendingPermission = PendingPermission(
                    responder = responder,
                    kinds = kinds,
                    pageUrl = pageUrl,
                    requesterOrigin = requesterOrigin
                )
            }
        }
    }

    /**
     * The decision stored for [host] covering EVERY one of [kinds], or null
     * when the site has not answered for all of them.
     *
     * A single BLOCK answers for the whole request: the WebView's grant is
     * wholesale, so a request for camera+microphone cannot be half-granted.
     *
     * Deliberately fail-open. An unreadable store means "no stored answer",
     * and the sheet then decides — the one outcome that cannot be wrong, and
     * the one that keeps a database failure from leaving a page hanging.
     */
    private suspend fun storedDecisionFor(
        host: String,
        kinds: Set<PermissionKind>
    ): PermissionDecision? {
        if (host.isBlank() || kinds.isEmpty()) return null
        val decisions = try {
            kinds.map { browserRepo.permissionFor(profileId, host, it) }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (unreadable: Exception) {
            return null
        }
        return when {
            decisions.any { it == PermissionDecision.BLOCK } -> PermissionDecision.BLOCK
            decisions.all { it == PermissionDecision.ALLOW } -> PermissionDecision.ALLOW
            else -> null
        }
    }

    /** Refuses a request still on screen so a replacement cannot orphan it. */
    private fun retirePendingPermission() {
        val previous = pendingPermission ?: return
        pendingPermission = null
        previous.responder.deny()
    }

    private fun retirePendingGeolocation() {
        val previous = pendingGeolocation ?: return
        pendingGeolocation = null
        previous.responder.deny()
    }

    /**
     * Retires both pending requests with a refusal when the active page
     * navigates. They were asked for by the document being left: answering
     * them afterwards would hand a capability to a page that is gone, and
     * the outgoing document's promise is already moot. Refused rather than
     * dropped, for the reason above.
     */
    private fun invalidateWebPermissionRequests() {
        denyPendingPermission()
        respondGeolocation(false)
    }

    /** A one-line message for the UI's snackbar (public entry point). */
    fun showMessage(message: String) = emitMessage(message)

    init {
        // Dispatchers.Main, not the scope's own Main.immediate: the immediate
        // dispatcher runs this body IN PLACE while the constructor is still
        // initializing fields, so initialize() read the properties declared
        // below this point (vaultCallbacks) as null and crashed on startup.
        // Main always queues, so construction finishes before this starts.
        viewModelScope.launch(Dispatchers.Main) { initialize() }
        observeFlows()
    }

    private suspend fun initialize() {
        try {
            // A pending network decision survives process death: arm the gate
            // BEFORE anything — the tab restore included — can load a URL.
            val pendingDecision = appState.pendingNetDecision()
            if (pendingDecision != null) {
                if (pendingDecision.profileId == profileId.value) {
                    pendingNetWarning = pendingDecision
                    networkGate.value = true
                } else {
                    // Stale flag from another profile's context (a switch
                    // raced the decision) — this profile is not gated by it.
                    appState.clearPendingNetDecision()
                }
            }
            profile = graph.profileRepo.getProfile(profileId) ?: profile
            themeSpec = BuiltInThemes.resolveOrDefault(profile.themeJson)
            globalSettings = appState.globalSettingsSnapshot()
            httpClient = dnsMonitor.apply(globalSettings, profile)
            agent.updateClient(httpClient)
            agent.start()
            downloadEngine = DownloadEngine(
                getApplication(),
                browserRepo,
                httpClient,
                profileId,
                cookieProvider = ::cookieStringFor
            )
            downloadEngine.ensureChannels()
            // Re-queue anything the previous engine left mid-flight and restart
            // the queue — without this a download interrupted by a profile
            // switch stayed at RUNNING forever and blocked every later one.
            downloadEngine.recover()
            viewModelScope.launch {
                downloadEngine.speeds.collect { downloadSpeeds = it }
            }
            // HERE, not in observeFlows(): downloadEngine is lateinit and
            // observeFlows() runs in the constructor, before initialize()
            // assigns it — reading .completed there threw
            // UninitializedPropertyAccessException on every startup and took
            // the whole ':browser' process down with it (E2E's warmup could
            // not even launch the app). The speeds collector above is the
            // established pattern: same object, same after-assignment spot.
            // A finished download surfaces IN the browser as well as in the
            // shade: the snackbar carries an Open action (see [uiMessage]),
            // the same confirmation Chrome's bottom bar gives.
            viewModelScope.launch {
                downloadEngine.completed.collect { (id, name) ->
                    uiMessage.value = UiMessage(
                        message = "Download complete · $name",
                        actionLabel = "Open",
                        onAction = { openDownload(id) }
                    )
                }
            }
            appState.setActiveProfile(profileId.value)
            graph.profileRepo.touch(profileId, System.currentTimeMillis())
            loadSiteSettingsSnapshot()

            // Wallet engine binding — DEFERRED off the startup path. The
            // first wallet access class-loads the whole crypto stack
            // (web3j/bouncycastle/jackson ≈ 10 MB of dex); doing that inside
            // initialize() stalled the ':browser' process's first frames on
            // low-end devices (the CI emulator never composed the browser
            // chrome within 40 s). Binding 2.5 s after restore, on a
            // background dispatcher, keeps engine boot at pre-wallet speed;
            // the classes load while the user reads the start page. A dApp
            // request in that window is HELD by the engine and answered
            // properly once this bind lands — it is not failed: a toolkit
            // treats a 4900 as "provider disconnected" and does not retry, so
            // failing it there means a wallet that never connects at all.
            // NOT unbound in onCleared: the ':browser' process is
            // one-profile-per-process and dies with this ViewModel's
            // activity — an unbind here could yank the session out from
            // under WalletActivity, which shares the same engine instance.
            viewModelScope.launch(Dispatchers.Default) {
                delay(2_500)
                // Heavy class load (web3j/BC/jackson) happens HERE, on a
                // worker thread; bind()'s own state mutations and the event
                // collectors stay on Main (the engine is main-thread
                // confined by contract). observeWalletEvents is started
                // HERE — reading the engine's flows at startup would trigger
                // the same lazy class load the delay exists to avoid.
                val engine = graph.walletEngine
                withContext(Dispatchers.Main) {
                    engine.bind(profileId)
                    observeWalletEvents()
                }
            }

            // Restore persisted tabs: the first tab's engine is built RIGHT HERE
            // via selectTab (lazily, with a reload) — previously the restored
            // tab showed its URL in the omnibox but never got a live engine,
            // leaving a blank surface until the next navigation.
            //
            // A tab the engine last reported on a blank document has no page to come back
            // to, and the row is the only store that outlives the process: restoring it
            // as-is puts about:blank in the address bar where the start page belongs. No
            // engine exists yet here, so this normalizes the model and nothing else.
            val open = browserRepo.openTabs(profileId).map { tab ->
                if (UrlIntelligence.isStartPage(tab.url, tab.title)) {
                    tab.copy(url = "about:home", title = "")
                } else {
                    tab
                }
            }
            tabManager.restore(open)
            tabs = open
            // The ACTIVE tab is persisted per profile via last_viewed_at
            // (touched on every selectTab): restore the most-recently-viewed
            // open tab, falling back to the first one in display order.
            val resumeTab = open.maxByOrNull { it.lastViewedAt } ?: open.firstOrNull()
            activeTabId = resumeTab?.id
            if (resumeTab != null) {
                selectTab(resumeTab.id)
            }
            if (open.isEmpty()) {
                openNewTab("about:home", isPrivate = false)
            }

            val profiles = graph.profileRepo.profiles()
            allProfiles = profiles
            networkIdentity.checkOnOpen(httpClient, profile, globalSettings, profiles)
            refreshStats()
            refreshBookmarks()
        } finally {
            // Release the navigation gate even on failure — a broken restore
            // must not leave incoming URLs waiting forever.
            restored.value = true
        }
    }

    suspend fun refreshAllProfiles() {
        allProfiles = graph.profileRepo.profiles()
    }

    private fun observeFlows() {
        viewModelScope.launch {
            // Room's invalidation tracker re-emits this flow on ANY tabs-table
            // write — including writes whose only change is last_viewed_at.
            // Compose would skip a structurally equal list, but a touch-only
            // write is NOT equal, so it recomposed the tab strip for a
            // recency stamp nothing renders. [sameOpenTabs] compares only the
            // fields the strip (and every other in-memory reader) consumes;
            // last_viewed_at is read exclusively from fresh DB queries
            // (restore, closeTab), so letting the in-memory copy lag behind
            // it costs nothing.
            browserRepo.observeTabs(profileId).collect { list ->
                if (!sameOpenTabs(tabs, list)) tabs = list
            }
        }
        viewModelScope.launch {
            // Live per-profile theming: the Theme Studio (default process)
            // writes profiles.theme_json; multi-instance invalidation delivers
            // the change here and the whole browser recomposes.
            graph.profileRepo.observeProfile(profileId).collect { p ->
                if (p != null) {
                    val settingsChanged = p.settings != profile.settings
                    profile = p
                    themeSpec = BuiltInThemes.resolveOrDefault(p.themeJson)
                    if (settingsChanged) {
                        reconfigureAllWebViews()
                    }
                }
            }
        }
        viewModelScope.launch {
            browserRepo.observeBookmarks(profileId).collect { bookmarks = it }
        }
        viewModelScope.launch {
            browserRepo.observeRecentHistory(profileId).collect { recentHistory = it }
        }
        viewModelScope.launch {
            browserRepo.observeDownloads(profileId).collect { downloads = it }
        }
        viewModelScope.launch {
            appState.globalSettings.collect { globalSettings = it }
        }
        viewModelScope.launch {
            networkIdentity.netState.collect { state ->
                netState = state
                if (state is NetworkIdentity.NetState.Conflict) {
                    armNetworkWarning(state)
                }
            }
        }
        viewModelScope.launch {
            dnsMonitor.state.collect { dnsState = it }
        }
    }

    /**
     * Whether two open-tab emissions differ in anything the UI or the
     * in-memory readers actually consume (F-10). [TabEntity.lastViewedAt] is
     * deliberately excluded: it is a recency stamp for the DB's restore-time
     * queries, never rendered and never read from the in-memory list —
     * emissions that differ only by it are the tab strip recomposing for
     * nothing. Everything a reader can see (identity, ordering, pin state,
     * url/title/privacy) still participates, so a real change always lands.
     */
    private fun sameOpenTabs(a: List<TabEntity>, b: List<TabEntity>): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) {
            val x = a[i]
            val y = b[i]
            if (x.id != y.id || x.position != y.position || x.title != y.title ||
                x.url != y.url || x.isPrivate != y.isPrivate || x.isPinned != y.isPinned ||
                x.groupName != y.groupName
            ) return false
        }
        return true
    }

    // ---------- Navigation ----------

    fun onOmniBoxInput(input: String) {
        val settings = profileSettings()
        val (_, url) = UrlIntelligence.classify(input, settings.searchEngineId)
        if (url.isNotBlank()) loadUrl(url)
    }

    /**
     * Omnibox suggestions: up to [MAX] rows the user already visited or
     * bookmarked, answering the query being typed. Local over the loaded
     * Room lists, never a DB round-trip per keystroke — both lists are
     * already materialized in this ViewModel, and history is capped by the
     * repo's own query, so the filter is bounded on both sides.
     *
     * Bookmarks first (they are the deliberate saves), history after, a URL
     * appearing in both deduped to its bookmark row. Titles match too — "the
     * cooking site" must find the bookmark named that, not only its host.
     */
    fun omniboxSuggestions(query: String): List<OmniboxSuggestion> {
        val needle = query.trim()
        if (needle.isEmpty()) return emptyList()
        val out = mutableListOf<OmniboxSuggestion>()
        val seen = HashSet<String>()
        val matches = { title: String, url: String ->
            title.contains(needle, ignoreCase = true) ||
                url.contains(needle, ignoreCase = true)
        }
        for (b in bookmarks) {
            if (matches(b.title, b.url)) {
                if (seen.add(b.url)) {
                    out.add(OmniboxSuggestion(b.title.ifBlank { b.url }, b.url, isBookmark = true))
                }
            }
        }
        for (h in recentHistory) {
            if (matches(h.title, h.url)) {
                if (seen.add(h.url)) {
                    out.add(OmniboxSuggestion(h.title.ifBlank { h.url }, h.url, isBookmark = false))
                }
            }
        }
        return out.take(MAX_OMNIBOX_SUGGESTIONS)
    }

    /** One row of the omnibox's suggestion list. */
    data class OmniboxSuggestion(val title: String, val url: String, val isBookmark: Boolean)

    fun loadUrl(url: String, newTab: Boolean = false, isPrivate: Boolean = false) {
        // Macro capture: an omnibox/bookmark navigation is a chrome action
        // the page probe cannot see — record it here, before the launch
        // coroutine parks on the gates (the record is the user's intent,
        // which exists the moment the call is made).
        if (newTab) {
            macroRecorder.recordNewTab(url)
        } else {
            macroRecorder.recordNavigate(url)
        }
        if (url == "about:home" && !newTab) {
            // SAME-tab return to the start page. newTab=true must NEVER take
            // this branch: it used to reset the CURRENT tab's page state
            // instead of opening a tab — the "New Tab overwrote my tab" bug.
            //
            // This IS goHome(), and it used to be a copy of it that reset the
            // page state and nothing else. The tab ROW is then the only store
            // left naming the page the app just left, and it outlives the
            // process: the next launch cold-starts the tab on that page, which
            // is an error surface once its server is gone. Delegating also
            // keeps the engine from outliving the start page it was left for.
            goHome()
            return
        }
        viewModelScope.launch {
            // Serialize against the persisted-tab restore (an incoming
            // initial/QR/share URL must land AFTER the restore chose the
            // active tab, never before) and against a pending network
            // decision: while the warning stands, the suspended coroutine
            // IS the queue — it resumes and loads the moment the user
            // decides (see resolveNetworkWarning).
            restored.first { it }
            networkGate.first { !it }
            val targetId = activeTabId
            if (newTab || targetId == null) {
                openNewTab(url, isPrivate)
            } else {
                val targetPrivate = tabs.firstOrNull { it.id == targetId }?.isPrivate == true
                val session = activeSession ?: createSession(targetId, targetPrivate).also { engine ->
                    activeSession = engine
                    // The engine belongs to THIS tab: its session must exist
                    // before attaching, or the engine goes untracked (leak +
                    // state loss on reselect).
                    tabs.firstOrNull { it.id == targetId }?.let { tabManager.ensureSession(it) }
                    tabManager.attachEngine(targetId, engine)
                    // A stored per-site desktop answer for the new destination
                    // must ride the engine before the first request — the
                    // omnibox navigation is the one path that can land on an
                    // already-visited host with a fresh engine.
                    tabs.firstOrNull { it.id == targetId }
                        ?.let { applySiteSettingsAtEngineBirth(engine, it) }
                }
                // CI 36833914913 (Tabs + Wallet, both omnibox loads on a
                // start-page tab): the navigation used to start on an engine
                // that was NOT yet attached to the window — pageState stayed
                // on the homepage until onPageStarted arrived (~400 ms
                // later, AFTER the navigation had already begun on the
                // parentless view), so EngineViewHost was not composed at all.
                // On the WebView 83 stack such a navigation wedges
                // permanently when the view attaches mid-flight: renderer
                // spawned, onPageStarted fired, then total silence — no
                // commit, no finish, no error, the page never rendered. The
                // openNewTab path never hits this because it flips pageState
                // BEFORE the engine exists (CI-green via
                // BrowserNavigationE2eTest). Mirror that proven ordering
                // here, and start the load through [runWhenAttached] so the
                // navigation ALWAYS begins on an attached, laid-out view.
                pageState = pageState.copy(
                    url = url,
                    title = "",
                    loading = true,
                    progress = 5,
                    isHomepage = false
                )
                pageProgress = 5
                pageError = null
                Log.d(NAV_TAG, "vm=$navId loadUrl same-tab url=$url attached=${session.view.parent != null}")
                beginLoad(session, url)
            }
        }
    }

    /**
     * Hands a non-document URI to the operating system: `tel:`, `sms:`,
     * `mailto:`, `geo:`, `market://` and friends name actions, not documents,
     * and the engine has already abandoned the navigation, so nothing is on
     * screen to replace.
     *
     * intent:// is the one scheme with a documented second life. It is parsed
     * with the platform's own [Intent.parseUri] and hardened with Chromium's
     * recipe for page-supplied intents: BROWSABLE only (so only components a
     * browser may reach resolve it), no explicit component, no selector, no
     * package -- a page cannot aim it at a private component of some app, and
     * nothing here overrides the manifest. When nothing resolves, the
     * standard behaviour is the intent's own `S.browser_fallback_url`, which
     * this loads in the tab that asked (http/https only; the fallback is
     * still a web document, and only those are ours to render).
     *
     * NO HANDLER AT ALL IS A NOTICE, NOT AN ERROR PAGE. The navigation never
     * reached the engine, so the user never saw ERR_UNKNOWN_URL_SCHEME; the
     * snackbar only has to say why nothing opened. startActivity runs from
     * the application context, which is why NEW_TASK is set (same as
     * [openScreen]).
     */
    private fun openExternalUrl(session: EngineSession, url: String) {
        val context = getApplication<Application>()
        val noHandler = { emitMessage("No app on this device can open that link") }
        if (url.startsWith("intent:", ignoreCase = true)) {
            val intent = runCatching { Intent.parseUri(url, Intent.URI_INTENT_SCHEME) }
                .getOrNull()
            if (intent == null) {
                noHandler()
                return
            }
            // Chromium's hardening for page-supplied intents (see above).
            intent.addCategory(Intent.CATEGORY_BROWSABLE)
            intent.component = null
            intent.selector = null
            intent.setPackage(null)
            // CLEAR_TASK would let a page tear down another app's task stack
            // as a side effect of opening it; nothing here needs it.
            intent.flags = intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK.inv() or
                Intent.FLAG_ACTIVITY_NEW_TASK
            val fallback = intent.getStringExtra(BROWSER_FALLBACK_URL_EXTRA)
                ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            try {
                context.startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                if (fallback != null) {
                    // The fallback navigates the tab that asked -- through the
                    // ordinary load funnel, so it lands in that tab's history.
                    viewModelScope.launch { beginLoad(session, fallback) }
                } else {
                    noHandler()
                }
            } catch (e: SecurityException) {
                noHandler()
            }
            return
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            noHandler()
        } catch (e: SecurityException) {
            noHandler()
        }
    }

    // ---------- oct:// circles ----------

    /**
     * Starts [url] on [session], resolving a circle first.
     *
     * A circle is fetched, not served: the entry document and everything it references are
     * read from the node and handed to the engine as one self-contained document, so the
     * resolution is a network read and has to finish before the load begins. That is why
     * the engine is never given the address itself.
     */
    private suspend fun beginLoad(session: EngineSession, url: String) {
        val circle = OctUri.parse(url)
        if (circle == null) {
            runWhenAttached(session) { session.loadUri(url) }
            return
        }
        loadCircle(session, circle)
    }

    private suspend fun loadCircle(session: EngineSession, uri: OctUri) {
        val network = withContext(Dispatchers.IO) {
            walletRepo.activeNetwork(profileId, ChainType.OCTRA)
        }
        if (network == null) {
            failCircle(uri, "No Octra network is enabled for this profile.")
            return
        }

        val source = RpcCircleSource(octCircles, network)
        val remembered = circlePassphrases.recall(profileId)
        var offered: CharArray? = null

        suspend fun attempt(known: CharArray?): OctDocument {
            val resolver = OctCircleResolver(source) { circleId, _ ->
                (known ?: awaitCirclePassphrase(circleId))?.also { offered = it }
            }
            return withContext(Dispatchers.IO) { resolver.resolve(uri) }
        }

        var document = attempt(remembered)
        if (document is OctDocument.NeedsPassphrase && remembered != null) {
            // A circle can be re-sealed under a new passphrase, and a stale remembered
            // one is indistinguishable from a wrong one. So a refusal that came from the
            // store drops it and asks, instead of reporting a lockout it could not fix.
            circlePassphrases.forget(profileId)
            offered = null
            document = attempt(null)
        }

        when (document) {
            is OctDocument.Rendered -> {
                val html = document.html
                // Only once the circle actually opened: a passphrase it refused is not
                // one to keep, and the reader would then never be asked again.
                offered?.let { circlePassphrases.remember(profileId, it) }
                runWhenAttached(session) { session.loadHtml(html) }
            }
            is OctDocument.NeedsPassphrase ->
                failCircle(uri, "The passphrase did not open this circle.")
            OctDocument.Unavailable ->
                failCircle(uri, "This node does not have that circle.")
        }
    }

    /**
     * A circle that could not be read leaves the tab on the app's error surface rather
     * than on the blank document it was about to be handed.
     */
    private fun failCircle(uri: OctUri, message: String) {
        pageState = pageState.copy(url = uri.raw, loading = false, progress = 0, isHomepage = false)
        pageProgress = 0
        pageError = PageError.Generic(uri.raw, message)
    }

    fun goBack() {
        macroRecorder.recordBack()
        activeSession?.goBack()
    }

    fun goForward() {
        macroRecorder.recordForward()
        activeSession?.goForward()
    }

    /**
     * Retry the page whose error surface is on screen.
     *
     * The error page REPLACES the engine surface, so EngineViewHost is out of
     * the composition while one is up. Clearing the error first brings it back,
     * and queueing the reload through the deferred path lets it start on an
     * attached session instead of racing the attach.
     */
    fun reload() {
        val session = activeSession ?: return
        macroRecorder.recordReload()
        if (pageError != null) {
            pageError = null
            pageState = pageState.copy(isHomepage = false)
        }
        runWhenAttached(session) { session.reload() }
    }
    fun stopLoading() { activeSession?.stop() }

    /**
     * Returns the active tab to the start page (about:home) — the "Back to
     * start page" action of the exit-confirmation dialog. The tab's WebView
     * is destroyed (not reused) so the NEXT navigation starts with a clean
     * history instead of secretly back-stepping into the abandoned page.
     */
    fun goHome() {
        Log.d(NAV_TAG, "vm=$navId goHome")
        destroyActiveWebView()
        pageState = PageState(isPrivate = pageState.isPrivate)
        pageProgress = 0
        pageError = null
        val id = activeTabId
        if (id != null) {
            // Through the same coalescer as the page events, for ordering: a
            // pending write from the page being left (its finish can be less
            // than a window old) must not land AFTER this one and stamp the
            // abandoned page's url back onto the row. The merge makes
            // about:home the last word — exactly the row the direct write
            // used to leave — and one write lands instead of two.
            tabWrites.persist(id, "about:home", "", touch = true)
        }
    }

    /**
     * Leaves fullscreen media mode. Called by the system Back handler so the
     * first Back press exits fullscreen video instead of killing the engine
     * activity.
     *
     * The ENGINE is asked as well as the app. Clearing the local flag alone
     * restores the app's chrome but leaves the engine's fullscreen view
     * mounted over the web area with the page still believing it is
     * fullscreen: the chrome comes back and the user cannot see it, and
     * nothing is left that can undo it.
     */
    fun exitFullscreen() {
        isFullscreen = false
        activeSession?.exitFullScreen()
    }

    /**
     * Drop session cookies and form data for every live private session.
     *
     * This is what the private-tab surface promises the user -- "session
     * cookies are cleared when private tabs close" -- and it is the narrow
     * operation, not the profile wipe: [ProfileEngine.clearEngineStorage]
     * erases every site for every tab, so reaching for it here would sign the
     * user out of everything they are logged into, to close one tab.
     *
     * It runs while the sessions are still alive, because the erase is
     * session-scoped and a destroyed engine can no longer be asked. A caller
     * that has already torn its engines down finds nothing to clear, which is
     * why the two places that destroy private tabs call this first.
     */
    fun clearPrivateSessionArtifacts() {
        tabManager.privateTabs()
            .mapNotNull { it.engine }
            .forEach { runCatching { it.clearSessionData() } }
    }

    // ---------- Tabs ----------

    suspend fun openNewTab(
        url: String = "about:home",
        isPrivate: Boolean = false,
        /**
         * False opens the tab WITHOUT taking the screen: the row lands in the
         * tab strip, but [activeTabId]/[activeSession]/[pageState] stay with
         * the tab the user is reading, and the URL loads when the tab is
         * first selected (the same lazy path a restored background tab takes
         * — a load started on a detached view wedges, so a background tab is
         * never loaded here, and it has no engine until then).
         * Kept for callers that want a tab prepared without a hijack; the
         * visible-mode task host does NOT use it — its run's navigation tools
         * wait for the bound tab to be ACTIVE before moving the page, so a
         * background task tab would wedge every navigate. See the tagging
         * route documented on [markTaskTab].
         */
        activate: Boolean = true,
        /**
         * Called with the new tab's id BEFORE [activeTabId] moves to it, in
         * the same call frame. This is the seam a caller that must TAG the
         * tab uses (a task's page: the panel's tab-follow has to refuse the
         * id from the first moment it is active, and a tag set after this
         * function returns would lose the race against the snapshotFlow that
         * watches [activeTabId]).
         */
        onCreated: (String) -> Unit = {}
    ) {
        val entity = browserRepo.newTab(profileId, url = url, title = "", isPrivate = isPrivate)
        tabs = browserRepo.openTabs(profileId)
        if (!activate) {
            // A background tab carries no live surface: nothing to point
            // [pageState]/[activeSession] at, and nothing to load yet. Its
            // engine is created lazily by [engineFor] on first selection.
            onCreated(entity.id)
            evictStaleWebViews(activeTabId ?: entity.id)
            return
        }
        onCreated(entity.id)
        activeTabId = entity.id
        pageState = pageState.copy(
            isPrivate = isPrivate,
            url = url,
            title = "",
            isHomepage = url == "about:home",
            loading = url != "about:home",
            // A brand-new tab starts with a clean history — the previous
            // tab's back/forward state must NOT leak into it.
            canGoBack = false,
            canGoForward = false
        )
        // The previous tab's failure dies with the previous tab. A page error
        // renders ABOVE the page surface (BrowserContent's `when` tests it
        // first), so one left standing here covers the tab that follows: the
        // restore loads a persisted tab whose server is gone, that load fails,
        // and the tab the user actually asked for finishes fine BEHIND an
        // error it never caused. Observed on CI 36949239247 — /media loaded
        // (onPageFinished, title=localhost:57991/media) while the screen still
        // showed /geo's "No Internet". Clearing it here is what makes the
        // error belong to the tab that produced it.
        pageError = null
        if (url != "about:home") {
            // PER-TAB WebView: every tab gets its OWN engine instance so
            // web history stays tab-scoped (no cross-tab back-stepping) and
            // switching tabs never reloads a still-live page. The session is
            // created BEFORE the attach — an untracked engine was why young
            // tabs reloaded (and leaked) instead of switching cleanly.
            val session = createSession(entity.id, entity.isPrivate)
            // A host this profile already answered desktop-mode for (the
            // sheet toggle persists per host, and a "open in new tab" from a
            // desktop page lands on the same host): the identity must be on
            // the engine before the first request, exactly as engineFor
            // does on the reselect path.
            applySiteSettingsAtEngineBirth(session, entity)
            activeSession = session
            tabManager.ensureSession(entity)
            tabManager.attachEngine(entity.id, session)
            // Nothing may load while a network decision is pending; the
            // load fires the moment the user decides.
            networkGate.first { !it }
            Log.d(NAV_TAG, "vm=$navId openNewTab url=$url attached=${session.view.parent != null}")
            beginLoad(session, url)
        } else {
            // The previous tab keeps its engine alive in its OWN session;
            // the new homepage tab simply has no engine of its own.
            activeSession = null
        }
        evictStaleWebViews(entity.id)
    }

    // ------------------------------------------------------ agent tab binding

    // The route a task's tab takes is TAGGING, not a background open, and the
    // reason is the run's own tools: a visible-mode scheduled run drives its
    // page through [AgentToolExecutor], whose navigation tools wait for the
    // bound tab to be ACTIVE before moving it (a load on a detached view
    // wedges) — an unattended run on a background tab would wedge on its first
    // navigate and never recover. So the task tab takes the screen exactly as
    // it always did, and what changed is the PANEL's side: the tab is TAGGED
    // (see [markTaskTab]) for as long as the run holds it, and the panel's
    // tab-follow refuses tagged ids — per-session chat states make the tab
    // switch harmless now, so the only thing to prevent is the pointless
    // rebind onto a tab whose conversation is a run's, not the user's.

    /** Whether [id] is a tab a scheduled run's visible page currently holds. */
    fun isTaskTab(id: String): Boolean = id in taskTabIds

    /**
     * Marks [id] as a task's tab, from just before the run opens it until its
     * [com.roombrowser.agent.AiTaskPage.close] — the task page's whole
     * lifetime, so the tag can never outlive the page that asked for it (the
     * close path clears it, as does [closeTab] for a tab closed under a run).
     */
    fun markTaskTab(id: String) {
        taskTabIds.add(id)
    }

    /** Ends [id]'s task tagging. A no-op when the id was not tagged. */
    fun clearTaskTab(id: String) {
        taskTabIds.remove(id)
    }

    /**
     * The live engine of [id]'s tab, or null when that tab holds none — the
     * start page, an LRU-evicted background tab, or a tab since closed.
     *
     * The agent resolves its engine HERE and not through [activeSession]. A
     * turn is started on one tab, and every tool of that turn belongs to that
     * tab; reading "whatever is on screen" is how the rest of a turn silently
     * retargets the moment the user switches away from it.
     */
    fun tabSession(id: String): EngineSession? = tabManager.get(id)?.engine

    /** Whether [id] is the tab the user is currently looking at. */
    fun isActiveTab(id: String): Boolean = id == activeTabId

    /** Whether [id] is still an open tab of this profile. */
    fun tabExists(id: String): Boolean = tabs.any { it.id == id }

    /**
     * Pins [tabId] against LRU eviction FOR [owner] — one owner, one tab,
     * replaceable by that same owner alone. Owners are "chat" (a running
     * turn's tab, [PIN_OWNER_CHAT]) and "task" (a scheduled run's page,
     * [PIN_OWNER_TASK]); see [agentPins] for why these are slots and not one
     * shared field.
     *
     * [MAX_LIVE_WEBVIEWS] is a memory budget and a background tab is its
     * first casualty — which is exactly what an agent's tab is while the
     * agent works in the background and the user browses elsewhere. Evicting
     * it mid-turn destroys the page the turn is reasoning about, so the
     * budget yields instead: one tab per owner is held above it until the
     * owner lifts its pin. The budget is a bound, not a promise, and a turn
     * is worth one engine.
     */
    fun pinTabForAgent(owner: String, tabId: String) {
        agentPins[owner] = tabId
    }

    /** Lifts [owner]'s pin. A no-op when the owner holds none. */
    fun unpinTab(owner: String) {
        agentPins.remove(owner)
    }

    /**
     * Every tab any agent owner currently holds, for [evictStaleWebViews] —
     * ALL pins protect their tabs, whoever raised them.
     */
    fun pinnedAgentTabs(): Set<String> = agentPins.values.toSet()

    /**
     * The executor's own re-bind ([com.roombrowser.agent.AgentToolExecutor.bindTo]):
     * the AGENT moved its work to a tab of its own choosing, and the pin must
     * follow. One-arg because the executor is built per run and cannot know
     * which owner it serves; every pin naming a different tab follows the
     * work, and each owner's own end-of-work unpin ([unpinTab]) then lifts
     * exactly the slot it raised — nothing leaks. With a chat turn and a
     * scheduled run both pinned at once, the worst case is one owner's
     * ORIGINAL tab losing its protection until that owner's cleanup, which
     * the eviction path absorbs (state is saved before any destroy); in the
     * one-running-work-at-a-time reality this is exactly "the turn's pin
     * follows the turn", the semantic the old single slot gave by accident.
     */
    fun pinTabForAgent(tabId: String) {
        for ((owner, pinned) in agentPins) {
            if (pinned != tabId) agentPins[owner] = tabId
        }
    }

    fun selectTab(id: String) {
        if (id == activeTabId && activeSession != null) return
        Log.d(NAV_TAG, "vm=$navId selectTab id=$id same=${id == activeTabId}")
        // Macro capture: a tab switch is a chrome action. The label the
        // macro stores is the tab's TITLE (what a user identifies a tab by),
        // not the row id (a UUID that means nothing next run).
        tabs.firstOrNull { it.id == id }?.let { tab ->
            macroRecorder.recordTabSwitch(tab.title.ifBlank { tab.url })
        }
        macroRecorder.onActiveTabChanged(id)
        activeTabId = id
        val tab = tabs.firstOrNull { it.id == id } ?: return
        pageState = pageState.copy(
            url = tab.url,
            title = tab.title,
            isPrivate = tab.isPrivate,
            isHomepage = tab.url == "about:home",
            loading = false,
            // The STORED per-site answer, read synchronously from the
            // snapshot: the sheet's "Desktop site: ON/OFF" label reads this
            // field, and a hardcoded false had it lie for every desktop tab
            // until the async apply landed (and lie forever when the stored
            // answer was null). The profile default is the honest fallback
            // for a host with no row.
            desktopMode = UrlIntelligence.hostOf(tab.url)
                ?.let { siteSettingsSnapshot[it]?.desktopMode }
                ?: profile.settings.desktopModeDefault
        )
        // Same reason as openNewTab: the error surface belongs to the tab that
        // produced it. A tab whose own engine then fails re-reports through
        // onReceivedError, so nothing is hidden by clearing it here.
        pageError = null
        // Every selected tab has a session — the engine's lifetime owner.
        tabManager.ensureSession(tab)
        if (tab.url == "about:home") {
            // Homepage tabs keep no live engine: pageState above already
            // shows the start page; drop any stale engine the session may
            // still hold so switching back never resurrects a dead page.
            tabManager.get(id)?.engine?.let { destroyEngineQuiet(it) }
            activeSession = null
            pageState = pageState.copy(canGoBack = false, canGoForward = false)
        } else {
            // Reuse the tab's OWN WebView when it is still alive (instant,
            // state-preserving switch); lazily create one only for tabs that
            // never had — or were LRU-evicted from — a live engine, restoring
            // the saved back/forward bundle when present (entity-URL reload
            // as the fallback). While a network decision is pending, no
            // engine is created at all: nothing may load.
            val session = engineFor(tab)
            if (session != null) {
                activeSession = session
                // History state belongs to the selected tab's engine, which
                // publishes it (the facade has no synchronous history query).
                pageState = pageState.copy(canGoBack = session.canGoBack, canGoForward = session.canGoForward)
            } else {
                activeSession = null
                pageState = pageState.copy(canGoBack = false, canGoForward = false)
            }
        }
        // Persist the ACTIVE tab per profile: initialize() restores the
        // open tab with the max last_viewed_at (fallback: first).
        viewModelScope.launch { browserRepo.touchTab(id, System.currentTimeMillis()) }
        applyCurrentSiteSettings()
        evictStaleWebViews(id)
    }

    /**
     * The tab's own live engine when it has one; otherwise a FRESH engine
     * created now — restored from the session's saved back/forward bundle
     * when present (LRU eviction / close), falling back to a reload of the
     * entity URL. Returns null while a network decision is pending.
     */
    private fun engineFor(tab: TabEntity): EngineSession? {
        val live = tabManager.get(tab.id)?.engine
        if (live != null) return live
        if (networkGate.value) return null
        val session = createSession(tab.id, tab.isPrivate)
        // The stored per-site identity rides the session from birth, BEFORE
        // the restore/fallback navigation below -- a desktop-mode tab's
        // engine must never send its first request as a phone.
        applySiteSettingsAtEngineBirth(session, tab)
        tabManager.ensureSession(tab)
        tabManager.attachEngine(tab.id, session)
        val saved = tabManager.engineState(tab.id)
        Log.d(NAV_TAG, "vm=$navId engineFor tab=${tab.id} url=${tab.url} hasSaved=${saved != null}")
        // The restore/fallback navigation must also start on an attached
        // view (see runWhenAttached — same detached-load wedge as the
        // omnibox path).
        runWhenAttached(session) {
            var restored = false
            if (saved != null) {
                // The ENGINE answers this, synchronously, from the restore
                // itself. Asking the session's canGoBack instead read a flag
                // written by the engine's back/forward callbacks, which have
                // not run on the line after a restore -- so it answered false
                // even for a restore that worked, the fallback below fired,
                // and the history and scroll position the restore had just put
                // back were thrown away on every tab reopen and every LRU
                // eviction.
                restored = runCatching { session.restoreState(saved) }.getOrDefault(false)
            }
            if (!restored) session.loadUri(tab.url)
        }
        return session
    }

    /**
     * The per-site answers a NEWLY CREATED engine must be born with, read
     * synchronously from the already-loaded snapshot: a stored desktop-mode
     * ON for the tab's host has to be on the session BEFORE the restore or
     * fallback navigation below runs, or the first request of a reopened
     * desktop tab sails out with the mobile identity.
     *
     * Null-safe both ways: no snapshot entry yet, or a host with no stored
     * answer (the desktopMode column is nullable and null means "profile
     * default") leaves the session exactly as [ProfileEngine.createSession]
     * configured it. Called only on the engine-CREATION path -- a LIVE
     * engine already carries its identity, and re-answering here would fight
     * [applyCurrentSiteSettings].
     */
    private fun applySiteSettingsAtEngineBirth(session: EngineSession, tab: TabEntity) {
        val stored = UrlIntelligence.hostOf(tab.url)
            ?.let { siteSettingsSnapshot[it]?.desktopMode }
            ?: return
        if (stored == profile.settings.desktopModeDefault) return
        ProfileEngine.applyDesktopMode(session, profile, stored)
    }

    /**
     * Opens Developer Tools on the active tab, or closes it if it is already
     * open. The one entry point, shared by the Page Actions row and by the
     * F12 / Ctrl+Shift+I chord.
     *
     * A private tab is a silent no-op: Developer Tools is not offered there,
     * and the keyboard must not be a way around that.
     */
    fun toggleDeveloperTools() {
        if (devtools.isOpen) {
            devtools.close()
            return
        }
        if (pageState.isPrivate) return
        devtools.open(activeTabId ?: return)
    }

    fun closeTab(id: String) {
        viewModelScope.launch {
            // The inspector goes before the engine does: it holds a handle to
            // the session this call is about to destroy.
            devtools.onTabClosed(id)
            // A macro recording on the closing tab keeps what it recorded,
            // but stops being able to add to it until the user returns to a
            // page (the controller freezes rather than follows the close).
            macroRecorder.onTabClosed(id)
            // The private-session clear MUST run before the destroy below.
            // destroyEngineQuiet detaches the engine from the tab manager, and
            // a detached engine is unreachable from privateTabs() — so
            // clearing afterwards, which is where this call used to sit, found
            // nothing whenever the LAST private tab was the one closing. That
            // is exactly the moment the promise is made ("session cookies go
            // when the private tabs do"), so the decision is taken here, while
            // every engine it touches is still alive.
            val closingPrivate = tabManager.get(id)?.entity?.isPrivate == true
            val privateTabsLeft = browserRepo.openTabs(profileId)
                .count { it.isPrivate && it.id != id }
            if (closingPrivate && privateTabsLeft == 0) {
                clearPrivateSessionArtifacts()
            }

            // Destroy THIS tab's engine before dropping the session — its
            // back/forward state is captured first so reopening the tab
            // restores the page (and its history) instead of a bare reload.
            tabManager.get(id)?.engine?.let { engine ->
                saveEngineStateBeforeDestroy(id, engine)
                destroyEngineQuiet(engine)
            }
            tabManager.remove(id)
            browserRepo.closeTab(id)
            // Chrome's closed-tab snackbar: the tab's title and a way back.
            // reopenClosedTab restores exactly the last row the repo parked
            // (history included), which is the one this close just made.
            uiMessage.value = UiMessage(
                message = "Tab closed",
                actionLabel = "Undo",
                onAction = { reopenClosedTab() }
            )
            // A pin or tag naming a closed tab is memory for a ghost: the pin
            // would exempt nothing (the tab is gone) but the TAG would make
            // the panel refuse the id forever, and a run's tab closed by the
            // user mid-run must not leave either behind.
            agentPins.entries.removeAll { it.value == id }
            taskTabIds.remove(id)
            val remaining = browserRepo.openTabs(profileId)
            tabs = remaining
            if (activeTabId == id) {
                activeSession = null
                // Activate the most-recently-viewed remaining tab of THIS
                // profile (last_viewed_at), not just the last in position.
                val next = remaining.maxByOrNull { it.lastViewedAt }
                activeTabId = next?.id
                if (next != null) selectTab(next.id) else {
                    pageState = PageState()
                    pageProgress = 0
                }
            }
        }
    }

    fun reopenClosedTab() {
        viewModelScope.launch {
            val closed = browserRepo.recentlyClosed(profileId).firstOrNull() ?: return@launch
            browserRepo.reopenTab(closed.id)
            tabs = browserRepo.openTabs(profileId)
            selectTab(closed.id)
        }
    }

    fun duplicateTab() {
        val tab = tabs.firstOrNull { it.id == activeTabId } ?: return
        viewModelScope.launch { openNewTab(tab.url, tab.isPrivate) }
    }

    /** onlyLeft: null = all others, true = left, false = right */
    fun closeOtherTabs(onlyLeft: Boolean? = null) {
        val id = activeTabId ?: return
        viewModelScope.launch {
            val open = browserRepo.openTabs(profileId)
            val activePos = open.firstOrNull { it.id == id }?.position ?: 0
            val closing = open.filter { tab ->
                when (onlyLeft) {
                    null -> tab.id != id
                    true -> tab.position < activePos
                    else -> tab.position > activePos
                }
            }
            // Same ordering rule as closeTab: if this sweep takes the last
            // private tab away, the session clear has to run before the loop
            // below detaches the engines it needs to reach. This path used to
            // skip the cleanup entirely, so "close all other tabs" left a
            // private session's cookies behind even though no private tab
            // survived it.
            val closingIds = closing.map { it.id }.toSet()
            val privateSurvivors = open.count { it.isPrivate && it.id !in closingIds }
            if (privateSurvivors == 0 && closing.any { it.isPrivate }) {
                clearPrivateSessionArtifacts()
            }
            closing.forEach { tab ->
                // Per-tab engines: release each closed tab's engine + session,
                // not just its database row — with the history bundle saved
                // first (a reopened tab gets its page back).
                tabManager.get(tab.id)?.engine?.let { engine ->
                    saveEngineStateBeforeDestroy(tab.id, engine)
                    destroyEngineQuiet(engine)
                }
                tabManager.remove(tab.id)
                browserRepo.closeTab(tab.id)
                // Ghost pins/tags outlive nothing: same rule closeTab applies
                // to a single tab, applied per swept tab (a tag left behind
                // would make the panel refuse a future tab's id forever — ids
                // are unique per row, but the set is in-memory and a REOPENED
                // tab carries its old row id).
                agentPins.entries.removeAll { it.value == tab.id }
                taskTabIds.remove(tab.id)
            }
            tabs = browserRepo.openTabs(profileId)
        }
    }

    fun moveTab(id: String, position: Int) {
        viewModelScope.launch {
            browserRepo.moveTab(id, position)
            tabs = browserRepo.openTabs(profileId)
        }
    }

    fun groupTab(id: String, group: String?) {
        viewModelScope.launch {
            browserRepo.groupTab(id, group)
            tabs = browserRepo.openTabs(profileId)
        }
    }

    fun pinTab(id: String) {
        val tab = tabs.firstOrNull { it.id == id } ?: return
        viewModelScope.launch {
            browserRepo.pinTab(id, !tab.isPinned)
            tabs = browserRepo.openTabs(profileId)
        }
    }

    fun startPrivateTab() {
        viewModelScope.launch { openNewTab("about:home", isPrivate = true) }
    }

    /**
     * Build an engine for a tab, telling it up front whether that tab is
     * private.
     *
     * [isPrivate] has no default on purpose. Privacy is a property of the tab,
     * not of the engine, so a caller that omits it is not choosing a safe
     * default -- it is building a session whose storage context nobody
     * decided. Every caller here has the tab in hand and passes what it holds.
     */
    private fun createSession(tabId: String, isPrivate: Boolean): EngineSession {
        val session = ProfileEngine.createSession(getApplication(), profile, tabId, isPrivate)
        // ONE LISTENER PER ENGINE, bound to the session it serves. The facade
        // allows exactly one, and it is the only handle on the tab that asked:
        // a permission or auth request arrives naming its session, and the
        // sheet is raised only for the ACTIVE one. This is also where a newly
        // created engine picks up the CURRENT profile — rebuilding a shared
        // listener on a settings change could never reach engines that already
        // exist, so each engine is given one here.
        session.setListener(RoomSessionListener(profile, graph.filterEngine, sessionCallbacks))
        // Password-manager page bridge: the page's vault-channel messages
        // arrive through [sessionCallbacks] and are host-validated against
        // THIS session's URL inside RoomVaultBridge before they reach
        // [vaultCallbacks].
        vaultBridges[session] = RoomVaultBridge(session, vaultCallbacks)
        // Wallet dApp bridge: the page's wallet-channel messages are
        // host-validated against THIS session's URL inside WalletBridge before
        // anything reaches the wallet engine, and the engine settles each
        // request through the confirmation UI.
        walletBridges[session] = com.roombrowser.browser.wallet.dapp.WalletBridge(
            engineProvider = { graph.walletEngine },
            activeNetworkProvider = { chain ->
                graph.walletEngine.activeNetworks.value[chain]
            },
            session = session
        )
        return session
    }

    // ---------- Per-tab WebView lifecycle ----------

    /** Destroys the ACTIVE tab's engine (fresh history on next navigation). */
    private fun destroyActiveWebView() {
        val session = activeSession ?: return
        activeSession = null
        destroyEngineQuiet(session)
    }

    // ---------- Deferred engine actions (attach-ordered navigation) --------

    /**
     * Actions (navigation starts, session restores) queued for engines not
     * yet attached to the window, keyed by the engine itself. Consumed by
     * [consumePendingActionFor] the moment EngineViewHost attaches the engine;
     * dropped by [destroyEngineQuiet] when the engine dies.
     */
    private val pendingEngineActions = mutableMapOf<EngineSession, () -> Unit>()

    /**
     * Runs [action] on [session] now when its view is already attached to
     * the window hierarchy, and DEFERS it until the first attach otherwise.
     *
     * WHY THIS EXISTS (CI 36833914913, Tabs + Wallet e2e): a navigation
     * started on a WebView that has no parent — the omnibox path for a
     * start-page tab created the engine and called loadUrl while
     * pageState.isHomepage was still true, so EngineViewHost was not composed
     * and the engine stayed parentless — wedges permanently on the WebView
     * 83 stack once the view attaches mid-flight: the renderer spawns,
     * onPageStarted fires, and then the navigation never commits — no
     * finish, no error, an empty surface forever. Every engine-creating
     * path therefore queues its navigation here, and EngineViewHost's update
     * block consumes it right after frame.addView: the navigation always
     * begins on an attached, laid-out view. The consume runs through
     * session.view.post, so the attach traversal (measure/layout/
     * onAttachedToWindow) completes before the load starts.
     */
    private fun runWhenAttached(session: EngineSession, action: () -> Unit) {
        if (session.view.parent != null) {
            action()
        } else {
            pendingEngineActions[session] = action
        }
    }

    /**
     * Called by EngineViewHost right after it attached [session]: fires the
     * navigation/restore queued for this engine, if any.
     */
    fun consumePendingActionFor(session: EngineSession) {
        pendingEngineActions.remove(session)?.let { action ->
            // No size here. This runs from the AndroidView `update` callback,
            // i.e. BEFORE the first layout pass, so it reports 0x0 for every
            // engine — including the ones whose pages render perfectly. That
            // measurement is taken at onPageCommitVisible instead, which is
            // after layout and therefore means something.
            Log.d(NAV_TAG, "vm=$navId deferred engine action fired (attached)")
            session.view.post(action)
        }
    }

    /** Releases [session] from its bridges, the tab index and the engine —
     *  never throws, safe for an already-closed session. */
    private fun destroyEngineQuiet(session: EngineSession) {
        // A load deferred for this engine can never fire anymore — drop it
        // so a released session is never asked to navigate.
        pendingEngineActions.remove(session)
        // Only the ACTIVE engine is ever allowed to raise a credential
        // challenge, so a pending one belongs to this engine when this engine
        // is the active one. Cancelling it settles the handler while the
        // engine is still alive and takes the dialog down with it; leaving it
        // would strand a prompt over a tab that no longer exists.
        if (session === activeSession && pendingHttpAuth != null) dismissHttpAuth()
        // Same rule for a sealed circle's prompt: the resolve that raised it is suspended
        // on the answer, so tearing the engine down has to settle it or the coroutine
        // waits on a tab nobody can see any more.
        if (session === activeSession && pendingCirclePassphrase != null) dismissCirclePassphrase()
        if (attachedSession === session) attachedSession = null
        // The dApp bridge must go FIRST, while the engine is still intact.
        // A WeakHashMap entry is not enough to release it: an in-flight relay
        // coroutine is a strong reference to the bridge, so without this the
        // bridge of every closed or LRU-evicted tab outlived its engine —
        // still holding a Handler and its pending-call bookkeeping, and still
        // trying to respond into a closed session.
        runCatching { walletBridges.remove(session)?.dispose() }
        vaultBridges.remove(session)
        devtools.detachEngine(session)
        tabManager.detachEngine(session)
        // close() is the facade's teardown and is idempotent: the adapter
        // stops the load, takes its view out of the hierarchy and destroys it,
        // in that order — which is what this method used to spell out.
        runCatching { session.close() }
    }

    /**
     * Live-engine budget: at most [MAX_LIVE_WEBVIEWS] engines stay alive at
     * once (each holds renderer memory). Oldest BACKGROUND tabs are evicted
     * first; their back/forward state is captured into the session BEFORE
     * the destroy, so re-selecting the tab restores its page and history
     * (entity-URL reload only when no bundle exists) — graceful
     * degradation, never a leak, never a lost page.
     */
    private fun evictStaleWebViews(keepId: String) {
        val live = tabManager.liveEngineSessions()
        if (live.size <= MAX_LIVE_WEBVIEWS) return
        val excess = live.size - MAX_LIVE_WEBVIEWS
        tabManager.lruVictims(keepId)
            // Every agent owner's tab is never a candidate: a chat turn or a
            // scheduled run may own the page in it, and destroying that engine
            // mid-run is the work losing the page it was reading. See
            // [pinTabForAgent] and [pinnedAgentTabs].
            .filter { it.id !in pinnedAgentTabs() }
            .take(excess)
            .forEach { victim ->
                victim.engine?.let { engine ->
                    saveEngineStateBeforeDestroy(victim.id, engine)
                    destroyEngineQuiet(engine)
                }
            }
    }

    /**
     * Captures the engine's back/forward state (history stack, scroll and
     * form data as far as the engine allows) under the OWNING tab's id — a
     * session token can never be restored into a different tab.
     *
     * A session that cannot produce a token answers null, and the tab is then
     * restored without its history rather than failing to restore at all.
     */
    private fun saveEngineStateBeforeDestroy(id: String, session: EngineSession) {
        val state = runCatching { session.saveState() }.getOrNull() ?: return
        tabManager.saveEngineState(id, state)
    }

    /** Destroys EVERY live engine (profile switch / final teardown). */
    fun destroyAllWebViews() {
        tabManager.liveEngineSessions().forEach { session ->
            session.engine?.let { destroyEngineQuiet(it) }
        }
        activeSession = null
        // The pins and tags name tabs of the profile being torn down; a
        // leftover pin would hold a dead id and silently exempt a LIVE tab of
        // the next profile from eviction, and a leftover tag would make the
        // panel refuse a perfectly ordinary tab of it.
        agentPins.clear()
        taskTabIds.clear()
    }

    /** Re-applies profile settings (JS, UA, zoom, cookies…) to EVERY live
     *  engine — per-tab engines in the background must not keep stale
     *  settings until they happen to be re-selected. */
    private fun reconfigureAllWebViews() {
        tabManager.liveEngineSessions().forEach { session ->
            session.engine?.let { ProfileEngine.configure(it, profile) }
        }
        // The block switches are profile settings too, and they are read by a
        // blocker that is NOT a session — so re-configuring the sessions would
        // leave it running the previous profile's switches.
        pushResourceFilter()
    }

    // ---------- Engine lifecycle helpers ----------

    fun captureThumbnail() {
        val session = activeSession ?: return
        val id = activeTabId ?: return
        // The ENGINE owns the capture now: it answers asynchronously, on the
        // main thread, with the frame already cropped to the session's own
        // view — or with null when there is nothing to capture (unattached,
        // zero sized). That replaces the PixelCopy dance this used to do
        // against the ACTIVITY window, which existed only because a
        // synchronous `view.draw(Canvas)` deadlocked on the WebView-83 stack.
        session.capturePixels { bitmap ->
            tabManager.captureThumbnail(id, bitmap)
        }
    }

    /**
     * Persists [url] — and [title] when the caller knows it — onto the tab
     * with this id: the tab that OWNS the engine that fired, which is NOT
     * necessarily the active one. A null [title] keeps the stored one (a
     * navigation that just started has no new document title yet).
     * [touch] stamps "last viewed" — a USER action (the active tab), while a
     * background tab merely loading is not one and must not reorder recency.
     */
    private fun persistTab(id: String, url: String, title: String? = null, touch: Boolean = false) {
        // Refresh the reverse index BEFORE the DB write: shouldInterceptRequest
        // reads the owning engine's URL from it to judge sub-resources, and a
        // background tab whose index entry still held the previous page would
        // have its cross-site decisions made against the wrong host. Called
        // here, on the callback's own (main) thread — the coalescer's flush
        // coroutine may suspend and resume on another.
        tabManager.setPageUrl(id, url)
        // The DB write is coalesced per tab (F-10, see [tabWrites]): within a
        // navigation burst only the MERGED final write lands, and it carries
        // exactly the values the last event's own write would have.
        tabWrites.persist(id, url, title, touch)
    }

    /**
     * The single read-modify-write a coalesced burst resolves to — the same
     * RMW persistTab used to run per event, with the same null-title and
     * touch semantics, applied once to the row's FRESH state at flush time
     * (reading late is also why a tab closed mid-burst cannot be resurrected
     * by a stale entity write-back).
     */
    private suspend fun performTabWrite(id: String, url: String, title: String?, touch: Boolean) {
        val tab = browserRepo.tab(id) ?: return
        browserRepo.updateTab(
            if (touch) {
                tab.copy(url = url, title = title ?: tab.title, lastViewedAt = System.currentTimeMillis())
            } else {
                tab.copy(url = url, title = title ?: tab.title)
            }
        )
    }

    /**
     * Synchronous tab persistence used by the profile-switch executor.
     *
     * Routed through [tabWrites] rather than written straight to the row: a
     * pending coalesced write for this tab (or any other) must never land
     * AFTER this awaited snapshot and stamp the pre-switch url/title back
     * over it. Merging the snapshot in and flushing everything NOW makes the
     * switch's save the last word — the same row the direct write produced —
     * and lands every other tab's pending write too, which the process
     * restart that follows would otherwise race.
     */
    suspend fun persistActiveTabNow() {
        val id = activeTabId ?: return
        tabWrites.persistNow(id, pageState.url, pageState.title, touch = true)
    }

    /** Detach (do not destroy twice) the active engine — used on switch. */
    fun detachActiveSession() {
        activeSession = null
    }

    /** Release in-memory caches — used by the profile-switch executor. */
    fun clearInMemoryState() {
        tabManager.clear()
        readerContent = null
        pageError = null
        pendingPermission = null
        pendingGeolocation = null
        isFullscreen = false
        siteSettingsSnapshot = emptyMap()
    }

    // ---------- Bookmarks / history ----------

    fun toggleBookmark() {
        val url = pageState.url.takeIf { it != "about:home" } ?: return
        viewModelScope.launch {
            if (browserRepo.isBookmarked(profileId, url)) {
                browserRepo.bookmarks(profileId).firstOrNull { it.url == url }?.let {
                    browserRepo.deleteBookmark(it.id)
                }
            } else {
                browserRepo.addBookmark(profileId, url, pageState.title.ifBlank { url })
            }
            refreshBookmarks()
        }
    }

    fun deleteBookmark(id: Long) {
        viewModelScope.launch { browserRepo.deleteBookmark(id); refreshBookmarks() }
    }

    fun deleteHistoryItem(id: Long) {
        viewModelScope.launch { browserRepo.deleteHistoryItem(id) }
    }

    fun clearHistory(since: Long) {
        viewModelScope.launch { browserRepo.clearHistory(profileId, since) }
    }

    /**
     * Adds a bookmark for an explicit URL — the agent's `app_data bookmarks
     * add`, which may name any page rather than the open one. Returns the new
     * id, or null when the URL was already saved (the repo's own add is
     * idempotent and reports -1 in that case).
     */
    suspend fun addBookmarkFor(url: String, title: String): Long? =
        browserRepo.addBookmark(profileId, url, title.ifBlank { url })
            .takeIf { it > 0 }
            ?.also { refreshBookmarks() }

    /**
     * Adds or removes the bookmark for the OPEN page. Returns whether the page
     * is bookmarked afterwards, or null when it cannot be bookmarked at all
     * (the start page).
     *
     * Deliberately not the app's own toggle: an agent that asked to add and got
     * the bookmark deleted because it was already there would be a data loss
     * nobody asked for.
     */
    suspend fun setBookmarkForCurrentPage(bookmarked: Boolean): Boolean? {
        val url = pageState.url.takeIf { it.isNotBlank() && it != "about:home" } ?: return null
        if (browserRepo.isBookmarked(profileId, url) == bookmarked) return bookmarked
        if (bookmarked) {
            browserRepo.addBookmark(profileId, url, pageState.title.ifBlank { url })
        } else {
            browserRepo.bookmarks(profileId).firstOrNull { it.url == url }?.let {
                browserRepo.deleteBookmark(it.id)
            }
        }
        refreshBookmarks()
        return bookmarked
    }

    // ---------- Downloads ----------

    /**
     * How many downloads have asked for the legacy (API 28) storage
     * permission.
     *
     * A COUNTER, not a flag: the browser UI launches the system dialog when
     * the number grows (same shape as the agent-open signal), so a second
     * download enqueued without the permission re-fires the ask — and a
     * recomposition never relaunches one that is already up.
     */
    var storagePermissionRequests by mutableIntStateOf(0)
        private set

    /**
     * Answers the just-in-time WRITE_EXTERNAL_STORAGE request raised from
     * the UI. A denial is not fatal: the download was enqueued anyway and
     * will fail with the engine's honest message naming the permission.
     */
    fun respondStoragePermission(granted: Boolean) {
        if (!granted) {
            showMessage("Storage permission is needed to save downloads on this Android version")
        }
    }

    /**
     * Raises the just-in-time WRITE_EXTERNAL_STORAGE prompt on API 28, where
     * downloads are written to the shared Downloads directory directly and
     * minSdk means the permission is always a runtime ask. Deliberately NOT
     * a gate — the download is enqueued either way, and blocking the queue
     * on a dialog that may never be answered is how downloads got lost.
     */
    private fun maybeAskLegacyStoragePermission() {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) return
        val granted = ContextCompat.checkSelfPermission(
            getApplication(), Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) storagePermissionRequests++
    }

    /**
     * Cookies for a download URL, answered by a LIVE engine session of this
     * process.
     *
     * SAME-PROFILE BY CONSTRUCTION: a ':browser' process is bound to exactly
     * one profile (BrowserActivity.bindProcessToProfile — one-shot,
     * process-wide WebView data suffix), so every session in [tabManager]
     * belongs to the profile this engine downloads for; there is no
     * cross-profile session to filter out. That is also why ANY live session
     * is the right asker, not the active tab's: the WebView edition answers
     * through the process-global CookieManager, which is exactly what the
     * bound profile rebinds per process. The call must run on the main
     * thread ([TabManager.sessions] is main-thread state and the engine asks
     * for cookies from its IO dispatcher), hence the bounded runBlocking hop.
     */
    private fun cookieStringFor(url: String): String? = runBlocking(Dispatchers.Main.immediate) {
        tabManager.liveEngineSessions()
            .firstNotNullOfOrNull { runCatching { it.engine?.cookiesFor(url) }.getOrNull() }
    }

    /**
     * The link context menu's "Open in background tab": the tab lands in the
     * strip WITHOUT taking the screen — the reading tab keeps both the
     * surface and [activeTabId] (see [openNewTab]'s activate flag). A row
     * that called [loadUrl] with newTab=true instead hijacked the screen
     * exactly like "Open in new tab", which is what shipped first.
     */
    fun openLinkInBackgroundTab(url: String) {
        viewModelScope.launch { openNewTab(url, activate = false) }
    }

    /**
     * Queues a download; false when this profile has no engine yet, so a
     * caller does not report a file that was never queued.
     *
     * [contentLength] and [referer] only apply to the HTTP branch: a
     * page-local save has no request to authenticate, so they are ignored
     * there rather than stored against a row that can never use them.
     */
    fun download(
        url: String,
        suggestedName: String,
        mime: String,
        userAgent: String? = null,
        contentLength: Long = -1,
        referer: String? = null
    ): Boolean {
        if (!::downloadEngine.isInitialized) return false
        if (DownloadEngine.isPageLocal(url)) {
            // Callers that reach here with a blob:/data: URL (the automation
            // surface is the one that can) have no page of their own to read
            // from, so the active tab is the only document that could still
            // hold those bytes. Wrong guess fails honestly -- the read refuses
            // and the user is told -- rather than producing a row that dies on
            // the URL scheme.
            val session = activeSession ?: return false
            savePageLocalDownload(session, url, suggestedName, mime)
            return true
        }
        // Out of band, non-blocking: the enqueue below happens regardless of
        // what the user answers (see maybeAskLegacyStoragePermission).
        maybeAskLegacyStoragePermission()
        downloadEngine.enqueue(url, suggestedName, mime, userAgent, contentLength, referer)
        return true
    }

    /**
     * Save a download whose bytes only the page can produce.
     *
     * WHY THIS IS NOT `enqueue`. The download engine issues an HTTP request for
     * whatever it is given, which is right for every ordinary link and
     * impossible for a `blob:` URL: that names an object in the renderer's
     * memory, and the origin that made it is the only context in which it
     * resolves. So the engine reads it out of the page and hands over a stream,
     * which then travels the same save path a rendered PDF does
     * ([DownloadEngine.saveStream]) — same Downloads storage, same row in the
     * browser's own list, same cap.
     *
     * THE PAGE'S NAME WINS when it gave one: a `download` attribute is the only
     * place a blob ever carries a filename, and the app's own guess from the
     * URL can only be a UUID.
     */
    private fun savePageLocalDownload(
        session: EngineSession,
        url: String,
        fallbackName: String,
        mime: String
    ) {
        val engine = if (::downloadEngine.isInitialized) downloadEngine else null
        if (engine == null) {
            emitMessage("No profile is open, so the file could not be saved.")
            return
        }
        session.openDownloadStream(url) { body ->
            if (body == null) {
                emitMessage(
                    "This page's file could not be read, so nothing was saved. " +
                        "Try the page's download button again."
                )
                return@openDownloadStream
            }
            val name = body.suggestedName.ifBlank { fallbackName }
            // The page-local cap, not the inline one: the page may hand over
            // far more than a rendered PDF, and "download it from the site
            // again" is not an answer for bytes it generated itself.
            engine.saveStream(name, mime, body.stream, DownloadEngine.MAX_PAGE_LOCAL_BYTES) { ok ->
                if (!ok) emitMessage("The file could not be saved to Downloads.")
            }
        }
    }

    fun pauseDownload(id: Long) { if (::downloadEngine.isInitialized) downloadEngine.pause(id) }
    fun resumeDownload(id: Long) { if (::downloadEngine.isInitialized) downloadEngine.resume(id) }
    fun cancelDownload(id: Long) { if (::downloadEngine.isInitialized) downloadEngine.cancel(id) }
    fun retryDownload(id: Long) { if (::downloadEngine.isInitialized) downloadEngine.retry(id) }
    fun deleteDownload(id: Long) { if (::downloadEngine.isInitialized) downloadEngine.delete(id) }

    /**
     * Open/share a finished download THROUGH THE TRAMPOLINE, not the engine.
     *
     * The file's handler must land on the BROWSER's own task, so backing out
     * of the viewer returns the user to the profile they were in. An
     * app-context `FLAG_ACTIVITY_NEW_TASK` start -- what the engine did
     * alone -- puts the handler in its own task, and backing out of THAT
     * lands on the launcher: the user is kicked out of the app after
     * finishing a download ("keluar profile"). The trampoline runs in the
     * browser's task, opens the handler WITHOUT the new-task flag from an
     * activity context, and finishes once the handler is stacked, so the
     * viewer sits directly on top of the browser the user came from.
     */
    fun openDownload(id: Long) = launchFileAction(id, DownloadOpenTrampolineActivity.ACTION_OPEN)
    fun shareDownload(id: Long) = launchFileAction(id, DownloadOpenTrampolineActivity.ACTION_SHARE)

    private fun launchFileAction(id: Long, action: String) {
        val intent = Intent(getApplication(), DownloadOpenTrampolineActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(DownloadOpenTrampolineActivity.EXTRA_ID, id)
            .putExtra(DownloadOpenTrampolineActivity.EXTRA_ACTION, action)
        runCatching { getApplication<Application>().startActivity(intent) }
    }

    // ---------- Shields & site settings ----------

    fun refreshShields() {
        // Debounced, trailing (F-05): see [shieldsRefresh]. Callers are the
        // engine callbacks (a burst of onBlocked, onPageFinished, the shields
        // toggles) — the LAST call of a burst is the one whose numbers matter,
        // and it is the one that lands once the window closes. The user-facing
        // shields sheet reads live state, so the (already async) refresh
        // simply arrives ~500ms later than it used to; the counts themselves
        // are identical.
        shieldsRefresh.call()
    }

    /**
     * The actual shields read — the exact body refreshShields used to launch
     * per call. Reads the page's CURRENT url at fire time, which after a
     * burst is the page the last event belonged to.
     */
    private suspend fun readShieldsForCurrentPage() {
        val host = UrlIntelligence.hostOf(pageState.url) ?: return
        val counts = browserRepo.statCountsForHost(profileId, host, System.currentTimeMillis() - DAY_MS)
        val setting = browserRepo.siteSetting(profileId, host)
        val map = counts.associate { it.category to it.count }
        shieldsState = ShieldsState(
            host = host,
            adsBlocked = map[StatCategories.AD] ?: 0,
            trackersBlocked = (map[StatCategories.TRACKER] ?: 0) + (map[StatCategories.CROSS_SITE_TRACKER] ?: 0),
            httpsUpgrades = map[StatCategories.HTTPS_UPGRADE] ?: 0,
            shieldsDisabled = setting?.shieldsDisabled == true
        )
    }

    fun toggleShieldsForSite(disabled: Boolean) {
        val host = shieldsState.host.ifBlank { UrlIntelligence.hostOf(pageState.url) ?: "" }
        if (host.isBlank()) return
        viewModelScope.launch {
            val existing = browserRepo.siteSetting(profileId, host)
            browserRepo.upsertSiteSetting(
                (existing ?: SiteSettingEntity(profileId = profileId.value, host = host)).copy(
                    shieldsDisabled = disabled
                )
            )
            loadSiteSettingsSnapshot()
            refreshShields()
            emitMessage(if (disabled) "Shields off for $host" else "Shields on for $host")
        }
    }

    fun setSiteSetting(transform: (SiteSettingEntity) -> SiteSettingEntity) {
        val host = UrlIntelligence.hostOf(pageState.url) ?: return
        viewModelScope.launch {
            val existing = browserRepo.siteSetting(profileId, host)
                ?: SiteSettingEntity(profileId = profileId.value, host = host)
            browserRepo.upsertSiteSetting(transform(existing))
            // INSIDE the coroutine and AWAITED: this used to be a fire-and-
            // forget launch, so applyCurrentSiteSettings() below ran against
            // the snapshot's PREVIOUS value and wrote the just-flipped
            // desktop-mode state straight back off the session -- a toggle
            // that answered "ON" and served the mobile page anyway.
            reloadSiteSettingsSnapshot()
            applyCurrentSiteSettings()
            refreshShields()
        }
    }

    fun clearSiteDataForCurrentSite() {
        val url = pageState.url
        val host = UrlIntelligence.hostOf(url) ?: return
        viewModelScope.launch {
            if (activeSession == null) {
                emitMessage("No active page to clear data for")
                return@launch
            }
            // TRULY PER-SITE NOW. This used to end in ProfileEngine
            // .clearEngineStorage() — a whole-PROFILE wipe wearing a per-site
            // label — because the engine had no per-origin erase. It does now
            // (EngineSession.clearSiteData): this host's cookies, expired
            // through CookieManager overwrite requests, plus this origin's
            // web storage. Every other site in the profile keeps its
            // sign-ins, which is what a button inside the per-site privacy
            // sheet must mean.
            val cleared = withContext(Dispatchers.IO) {
                activeSession?.clearSiteData(url) == true
            }
            emitMessage(
                if (cleared) {
                    "Cleared $host's cookies and site data — other sites are untouched"
                } else {
                    "Could not clear site data for $host"
                }
            )
        }
    }

    fun applyCurrentSiteSettings() {
        val host = UrlIntelligence.hostOf(pageState.url) ?: return
        val setting = siteSettingsSnapshot[host] ?: return
        val session = activeSession ?: return
        setting.desktopMode?.let { stored ->
            // NO-OP GUARD. selectTab() resets pageState.desktopMode to false
            // and then routes through here to restore the stored answer, so
            // this member runs with (stored=true, pageState=false) on every
            // switch back to a desktop tab -- and the previous unconditional
            // apply + missing reload meant the session's USER AGENT was
            // reset while the page was never re-fetched: the sheet said ON,
            // the wire still served mobile. Apply only when the two disagree
            // in the ENGINE'S view, and reload so the new identity is what
            // actually fetches the page.
            if (stored == pageState.desktopMode) return
            ProfileEngine.applyDesktopMode(session, profile, stored)
            pageState = pageState.copy(desktopMode = stored)
            // The identity changed on a session that already holds a page:
            // without a reload the stored answer takes effect on whatever
            // navigation happens to come next, which is exactly the "toggle
            // does nothing" the per-site desktop mode shipped as.
            session.reload()
        }
        // KNOWN GAP, REPORTED RATHER THAN FAKED. Two per-site overrides were
        // applied here and have no facade counterpart: `jsEnabled` (a
        // session's JavaScript switch) and `cookiesBlocked` (a third-party
        // cookie decision for one session). Both are PROFILE settings below
        // the facade, applied wholesale by EngineHost.configure; a per-site
        // override cannot be expressed through it, so a stored per-site
        // answer is ignored rather than silently applied to the whole profile.
    }

    private fun loadSiteSettingsSnapshot() {
        viewModelScope.launch { reloadSiteSettingsSnapshot() }
    }

    /**
     * The snapshot reload as a [kotlinx.coroutines.suspend] member so a
     * caller that just WROTE a setting can await the fresh read before it
     * acts on it -- the fire-and-forget launch used to race the writer's
     * own apply against a stale snapshot (see [setSiteSetting]).
     */
    private suspend fun reloadSiteSettingsSnapshot() {
        siteSettingsSnapshot = browserRepo.allSiteSettings(profileId).associateBy { it.host }
        // The snapshot IS the engine-side filter's exemption list, so the
        // two are refreshed together and cannot disagree: a site the user
        // just turned shields off for is exempt on the next request, not
        // on the next launch.
        pushResourceFilter()
    }

    /**
     * Hand the engine the rules for blocking SUB-RESOURCES, plus the sink that
     * counts them.
     *
     * WHY THIS EXISTS AT ALL. The two editions block sub-resources in
     * different places, and only one of them can see a Kotlin object. WebView
     * calls the app back for every request (`shouldInterceptRequest`), so the
     * app decides and reports. GeckoView has no such callback: a request can
     * only be cancelled from a WebExtension's blocking `webRequest` listener,
     * which is JavaScript in another process and must answer synchronously.
     * So the RULES travel to the decision -- this is that hand-over.
     *
     * WHAT IS SENT, AND WHAT IS NOT. The rule data is read from the one
     * bundled list, through the same [FilterEngine] the navigation policy uses,
     * so a host cannot be blocked as a navigation and allowed as a
     * sub-resource. The matching algorithm is the one thing that is written
     * twice, in Kotlin and in the extension's `blocker.js`, because no
     * synchronous call can cross between them.
     *
     * The sink is the app's ordinary report path -- the same two calls
     * `RoomSessionListener.onResourceRequest` makes for a block it decided
     * itself -- so the privacy dashboard counts a block the same way in both
     * editions, whichever side cancelled the request.
     */
    private fun pushResourceFilter() {
        val settings = profile.settings
        val engine = graph.filterEngine
        ProfileEngine.setResourceFilter(
            ResourceFilter(
                adHosts = engine.adRuleHosts,
                trackerHosts = engine.trackerRuleHosts,
                maliciousHosts = engine.maliciousRuleHosts,
                keywordRules = engine.keywordRules,
                blockAds = settings.blockAds,
                blockTrackers = settings.blockTrackers,
                blockCrossSite = settings.blockCrossSiteTrackers,
                blockMalicious = settings.blockMalicious,
                // `shieldsDisabled` is nullable on the row: null means "no
                // override stored", i.e. shields ON, so `== true` is the
                // question being asked -- the same spelling the other two
                // readers of this field use (WebClients.kt:273 and
                // refreshShields below). A bare `it.shieldsDisabled` is a
                // `Boolean?` predicate and does not compile.
                shieldsDisabledHosts = siteSettingsSnapshot
                    .filterValues { it.shieldsDisabled == true }
                    .keys
            ),
            BlockedResourceSink { host, category ->
                sessionCallbacks.onBlocked(host, category)
                sessionCallbacks.recordBlockEvent(host, StatCategories.from(category))
            }
        )
    }

    // ---------- Privacy dashboard ----------

    fun refreshStats() {
        viewModelScope.launch {
            val counts = browserRepo.statCounts(profileId, System.currentTimeMillis() - 30 * DAY_MS)
            privacyStats = counts.associate { it.category to it.count }
        }
    }

    private fun recordBlock(host: String, category: String) {
        // Batched (F-05): the insert lands with the next flush of
        // [blockRecorder] instead of costing its own coroutine. Every block
        // still reaches the DB — the recorder's trailing drain guarantees it.
        blockRecorder.record(host, category)
    }

    /**
     * One batch of queued blocks, written in arrival order by a single
     * coroutine on the recorder's IO scope. The INSERTs stay one-by-one (the
     * repository exposes no bulk insert), but the coroutine-per-block launch
     * and its dispatch overhead are gone.
     *
     * The trailing refreshShields is what makes the shields numbers settle
     * CORRECTLY rather than merely often: it is issued only after this
     * batch's inserts have returned, so the debounced read can never race
     * ahead of the rows it is supposed to count. Blocks that arrive without
     * an `onBlocked` (HTTPS upgrades, popups) get the same refresh here —
     * their counts used to wait for the next page event.
     */
    private suspend fun persistBlockBatch(events: List<Pair<String, String>>) {
        for ((host, category) in events) {
            browserRepo.recordBlock(profileId, host, category)
        }
        refreshShields()
    }

    private fun recordVisit(url: String, title: String) {
        viewModelScope.launch(Dispatchers.IO) {
            browserRepo.recordVisit(profileId, url, title)
        }
    }

    // ---------- Permissions (web engine) ----------

    /**
     * Grants the pending camera/microphone request.
     *
     * The engine's grant is WHOLESALE — [PermissionResponder] answers the
     * request as a whole — and that is the right shape here: a page that asked
     * for camera+microphone and is granted only the microphone gets a
     * getUserMedia({audio,video}) promise that rejects, which it cannot tell
     * apart from a broken device. The sheet says what will be shared and the
     * user answers all of it.
     */
    fun grantPendingPermission() {
        val pending = pendingPermission ?: return
        pendingPermission = null
        pending.responder.grant()
    }

    /**
     * Refuses the pending camera/microphone request. Dismissal routes here
     * too: a dropped request is not a refusal, it is silence, and silence
     * leaves the page's promise pending forever.
     */
    fun denyPendingPermission() {
        val pending = pendingPermission ?: return
        pendingPermission = null
        pending.responder.deny()
    }

    /**
     * The hook a settings screen would write through. NOT called by the
     * permission sheet: that sheet answers one visit and says so, and a
     * durable decision belongs on a screen that can also show and revoke it.
     */
    fun setPermission(kind: PermissionKind, decision: PermissionDecision) {
        val host = UrlIntelligence.hostOf(pageState.url) ?: return
        viewModelScope.launch {
            browserRepo.setPermission(profileId, host, kind, decision)
            emitMessage("${kind.name.lowercase().replaceFirstChar { it.uppercase() }}: $decision for $host")
        }
    }

    /**
     * The permission decisions saved for the host of the open page.
     *
     * The agent's `app_site_permission` reads this: an absent key means "never
     * decided", which is a different answer from "blocked" and cannot be told
     * apart from the write path alone.
     */
    suspend fun sitePermissionsForCurrentHost(): List<SitePermissionEntity> {
        val host = UrlIntelligence.hostOf(pageState.url) ?: return emptyList()
        return browserRepo.permissions(profileId).filter { it.host == host }
    }

    /**
     * Settles the pending location request. Nothing is RETAINED, deliberately:
     * a retained decision would live in the engine's own per-origin store,
     * where nothing in Settings could show or revoke it. Every visit asks
     * again, and this answer is the only place a location grant exists.
     */
    fun respondGeolocation(allow: Boolean) {
        val pending = pendingGeolocation ?: return
        pendingGeolocation = null
        if (allow) pending.responder.grant() else pending.responder.deny()
    }

    // ---------- Save as PDF ----------

    /**
     * Keep the page the user is looking at as a PDF.
     *
     * An engine that renders PDFs itself is asked directly and the file lands
     * in Downloads/RoomBrowser; one that does not is routed to the platform
     * print sheet, whose destinations include Save as PDF. The print sheet
     * belongs to the Activity and the engine module only holds an Application
     * context, so that route travels to the UI as state — see [PrintRequest].
     */
    fun savePageAsPdf() {
        val session = activeSession
        val id = activeTabId
        if (session == null || id == null) {
            showMessage("No page to save")
            return
        }
        if (session.pdfUnsupportedReason() == null) {
            saveTabAsPdf(id, null) { ok ->
                showMessage(
                    if (ok) "Saved to Downloads/RoomBrowser"
                    else "Could not save this page as PDF"
                )
            }
            return
        }
        pendingPrint = PrintRequest(id, session.title?.takeIf { it.isNotBlank() } ?: "page")
    }

    /**
     * Render [tabId]'s page to PDF and publish it through the download engine,
     * answering the name it will be saved as — or null when this engine has no
     * PDF renderer, or no download engine is up yet, so a caller never reports
     * a file that was not queued.
     *
     * The rendering and the write happen in the background, so returning is
     * not the file arriving; [onResult] reports whether it did.
     */
    fun saveTabAsPdf(tabId: String?, name: String?, onResult: (Boolean) -> Unit = {}): String? {
        val session = tabId?.let { tabSession(it) } ?: activeSession ?: return null
        if (session.pdfUnsupportedReason() != null) return null
        if (!::downloadEngine.isInitialized) return null
        val suggested = pdfFileName(name ?: session.title)
        session.saveAsPdf { stream ->
            if (stream == null) {
                onResult(false)
                return@saveAsPdf
            }
            downloadEngine.saveStream(
                suggestedName = suggested,
                mime = "application/pdf",
                source = stream,
                limitBytes = DownloadEngine.MAX_INLINE_BYTES,
                onResult = onResult
            )
        }
        return suggested
    }

    /**
     * A file name from a page title or a model's suggestion, either of which is
     * arbitrary text: a `/` in it would otherwise become a directory in the
     * Downloads path rather than a character in a name.
     */
    private fun pdfFileName(raw: String?): String {
        val cleaned = raw.orEmpty()
            .replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), " ")
            .trim()
            .take(80)
            .trim()
        val base = cleaned.takeIf { it.isNotBlank() } ?: "page-${System.currentTimeMillis()}"
        return if (base.endsWith(".pdf", ignoreCase = true)) base else "$base.pdf"
    }

    // ---------- Clear data ----------

    fun clearBrowsingData(
        clearHistory: Boolean,
        clearCookies: Boolean,
        clearCache: Boolean,
        clearSiteData: Boolean,
        clearDownloads: Boolean,
        clearPermissions: Boolean,
        since: Long
    ) {
        viewModelScope.launch {
            if (clearHistory) browserRepo.clearHistory(profileId, since)
            if (clearDownloads) downloads.map { it.id }.forEach { downloadEngine.delete(it) }
            if (clearPermissions) {
                browserRepo.allSiteSettings(profileId).forEach {
                    browserRepo.resetPermissions(profileId, it.host)
                }
            }
            withContext(Dispatchers.Main) {
                if (clearCache) ProfileEngine.clearEngineCache(getApplication(), profileId)
                if (clearCookies || clearSiteData) {
                    ProfileEngine.clearEngineStorage(getApplication(), profileId)
                }
            }
            emitMessage("Browsing data cleared")
            refreshStats()
        }
    }

    // ---------- Find in page ----------

    fun findInPage(query: String) {
        // A fresh query drops the last search's count before the engine
        // answers: the label must never show the PREVIOUS query's "3/17"
        // over the new one's matches while findAllAsync is still working.
        findMatches = null
        activeSession?.findInPage(query)
    }

    fun findInPageNavigate(forward: Boolean, query: String) {
        val escaped = query.replace("\\", "\\\\").replace("'", "\\'")
        activeSession?.evaluateJs(
            "window.find('$escaped', false, ${!forward}, true)"
        ) { }
    }

    fun clearFindInPage() {
        activeSession?.clearFindMatches()
        // Closing the bar ends the search — leaving the count alive would let
        // a reopened bar answer with a number that no longer has highlights.
        findMatches = null
    }

    // ---------- Read aloud ----------

    /**
     * Lazy: the TTS engine boots asynchronously and stays resident for the
     * process, so users who never open "Read aloud" must never pay for it.
     * Constructed on the main thread — the engine's callbacks land there too,
     * which is what makes the Compose-state writes in [narration] legal.
     */
    private val narrator: PageNarrator by lazy {
        PageNarrator(getApplication()) { state -> narration = state }
    }

    /** Non-null while narration is live — the ReadAloudBar's whole world. */
    var narration by mutableStateOf<PageNarrator.State?>(null)
        private set

    /**
     * Grab the ACTIVE page's text and read it. The snapshot, not a live feed:
     * TTS cannot follow the page scrolling in, and a fixed text is what makes
     * the chunk progress stable while the user browses elsewhere in the app.
     */
    fun startReadAloud() {
        val session = activeSession ?: return
        session.evaluateJs("document.body ? (document.body.innerText || '') : ''") { raw ->
            val text = decodeEvaluatedString(raw).replace(Regex("\\s+"), " ").trim()
            // A blank answer (error page, PDF shell, an engine that lost the
            // document) must not start a bar that reads nothing.
            if (text.length < 40) {
                emitMessage("Read aloud: this page has no readable text")
                return@evaluateJs
            }
            narrator.start(text)
        }
    }

    fun pauseReadAloud() = narrator.pause()

    fun resumeReadAloud() = narrator.resume()

    fun stopReadAloud() = narrator.stop()

    // ---------- Reader mode ----------

    data class ReaderContent(
        val title: String,
        val byline: String,
        val html: String,
        val url: String
    )

    fun enterReaderMode() {
        val session = activeSession ?: return
        val url = pageState.url
        session.evaluateJs(READER_SCRIPT) { result ->
            val json = result?.let { unescapeJson(it) }
            if (json.isNullOrBlank() || json == "null") {
                emitMessage("Reader mode: page could not be simplified")
                return@evaluateJs
            }
            runCatching {
                val obj = JSONObject(json)
                readerContent = ReaderContent(
                    title = obj.optString("title"),
                    byline = obj.optString("byline"),
                    html = obj.optString("html"),
                    url = url
                )
            }.onFailure { emitMessage("Reader mode: page could not be simplified") }
        }
    }

    fun exitReaderMode() { readerContent = null }

    private fun unescapeJson(raw: String): String? = runCatching {
        if (raw == "null") return null
        // evaluateJs returns a JSON-encoded string
        val arr = JSONArray("[$raw]")
        arr.optString(0)
    }.getOrNull()

    // ---------- Desktop mode ----------

    fun toggleDesktopMode() {
        val session = activeSession ?: return
        val newValue = !pageState.desktopMode
        ProfileEngine.applyDesktopMode(session, profile, newValue)
        pageState = pageState.copy(desktopMode = newValue)
        // setSiteSetting -> applyCurrentSiteSettings now sees pageState
        // already at newValue, so its no-op guard skips the redundant
        // apply+reload -- the explicit reload below is the only one.
        setSiteSetting { it.copy(desktopMode = newValue) }
        session.reload()
    }

    // ---------- Settings ----------

    suspend fun updateSettings(newSettings: ProfileSettings) {
        graph.profileManager.updateSettings(profileId, newSettings)
        profile = profile.copy(settings = newSettings)
        reconfigureAllWebViews()
        httpClient = dnsMonitor.apply(globalSettings, profile)
        agent.updateClient(httpClient)
        val profiles = graph.profileRepo.profiles()
        networkIdentity.checkOnOpen(httpClient, profile, globalSettings, profiles)
    }

    suspend fun updateGlobalSettings(newGlobal: BrowserGlobalSettings) {
        appState.saveGlobalSettings(newGlobal)
        globalSettings = newGlobal
        httpClient = dnsMonitor.apply(newGlobal, profile)
        agent.updateClient(httpClient)
    }

    /** Apply a new theme to THIS profile (Theme Studio "Apply"). */
    fun updateTheme(spec: RoomThemeSpec) {
        themeSpec = spec.sanitized()
        viewModelScope.launch {
            graph.profileRepo.updateTheme(profileId, ThemeJson.encode(themeSpec))
        }
    }

    fun profileSettings(): ProfileSettings = profile.settings

    // ---------- Device identity ----------

    /**
     * Point this profile at a device, or null to take its device away.
     *
     * Goes through the profile manager rather than [updateSettings] because
     * assigning a device also clears any UA preset (one identity, one
     * control), and the open pages then have to be reconfigured with the new
     * UA.
     */
    suspend fun setDevice(deviceId: String?) {
        graph.profileManager.setDevice(profileId, deviceId)
        // Re-read rather than patch the local copy: assigning a device also
        // clears the UA fields, and the manager is what decides that.
        profile = graph.profileRepo.getProfile(profileId) ?: profile
        reconfigureAllWebViews()
    }

    /** A device no other profile is presenting as. */
    suspend fun pickFreeDevice(): Device? =
        graph.profileManager.pickFreeDeviceId(profileId)?.let { Devices.find(it) }

    /** Device ids other profiles are already presenting as. */
    suspend fun devicesInUse(): Set<String> = graph.profileManager.devicesInUse(except = profileId)

    // ---------- QR ----------

    fun onQrResult(text: String) {
        val (_, url) = UrlIntelligence.classify(text, profileSettings().searchEngineId)
        if (url.isNotBlank()) loadUrl(url)
    }

    // ---------- Network identity / warning gate ----------

    /**
     * Arms the network-decision gate: the conflict payload is PERSISTED so
     * process death or activity recreation can never bypass the decision —
     * BrowserActivity re-launches NetworkWarningActivity while it stands.
     */
    private suspend fun armNetworkWarning(conflict: NetworkIdentity.NetState.Conflict) {
        if (networkGate.value) return
        val payload = PendingNetDecision(
            profileId = profileId.value,
            ip = conflict.currentIp,
            previousProfileName = conflict.previousProfileName,
            lastSeenAt = conflict.lastSeenAt
        )
        appState.setPendingNetDecision(payload)
        pendingNetWarning = payload
        networkGate.value = true
    }

    /**
     * Applies the user's decision from NetworkWarningActivity: clears the
     * persisted pending state and the gate, then rebuilds the active tab's
     * engine (restoring its saved state). Loads that queued while the gate
     * stood resume on their own — they were suspended on [networkGate].
     */
    fun resolveNetworkWarning(decision: NetworkWarningDecision) {
        viewModelScope.launch {
            when (decision) {
                // Persisted suppression, scoped to THIS profile: this IP
                // never warns again here (IpConflictDetector honors the
                // profile's suppressed IPs) — other profiles keep warning.
                NetworkWarningDecision.SUPPRESS -> networkIdentity.suppressCurrentIp(profileId.value)
                // Session-level acknowledgement (same semantics the old
                // dialog's Continue had).
                else -> networkIdentity.dismissWarning()
            }
            appState.clearPendingNetDecision()
            pendingNetWarning = null
            networkGate.value = false
            // Engines withheld while the gate stood are created now. A
            // queued navigation may already have created one (it resumed
            // the instant the gate flipped) — selectTab then early-returns.
            activeTabId?.let { selectTab(it) }
            if (decision == NetworkWarningDecision.SWITCH) {
                quickSwitcherSignal.value += 1
            }
        }
    }

    /**
     * Fallback for a pending flag whose payload can no longer be decoded:
     * the decision cannot be presented, and holding the gate would brick
     * the profile — clear the stale state instead (the normal path always
     * has a payload; this is the documented corruption valve).
     */
    fun discardUnreadableNetworkWarning() {
        viewModelScope.launch {
            appState.clearPendingNetDecision()
            pendingNetWarning = null
            networkGate.value = false
            emitMessage("Network warning state was unreadable and has been reset")
        }
    }

    /** UI message from outside the ViewModel's own flows (sheets, dialogs). */
    fun postMessage(message: String) {
        viewModelScope.launch { snackbar.emit(message) }
    }

    /** Re-check after a network change / from settings (spec 74.6). A fresh
     *  conflict re-arms the gate and re-launches the warning activity. */
    fun recheckNetwork() {
        viewModelScope.launch {
            val profiles = graph.profileRepo.profiles()
            networkIdentity.recheck(httpClient, profile, globalSettings, profiles)
        }
    }

    // ---------- Quick switcher: create profile ----------

    /** Accent colors cycled through by the quick-create dialog. */
    private val quickCreateColors = longArrayOf(
        0xFF6750A4L, 0xFF2196F3L, 0xFF00897BL, 0xFF43A047L,
        0xFFF4511EL, 0xFFD81B60L, 0xFF5C6BC0L
    )

    /** Default suggestion for the quick-create dialog: first free "Profile N". */
    fun suggestedProfileName(): String {
        val taken = allProfiles.map { it.name.lowercase() }.toSet()
        var n = allProfiles.size + 1
        while ("profile $n" in taken) n++
        return "Profile $n"
    }

    /**
     * Creates a profile from the quick switcher. AppGraph works in the
     * ':browser' process (Room multi-instance invalidation), so the row is
     * visible everywhere immediately. Throws on invalid/duplicate names —
     * the caller owns the failure UX (snackbar + stay).
     */
    suspend fun createProfileFromSwitcher(name: String): Profile {
        val color = quickCreateColors[allProfiles.size % quickCreateColors.size]
        val created = graph.profileManager.create(
            name = name,
            icon = "\uD83D\uDC64",
            colorArgb = color
        )
        allProfiles = graph.profileRepo.profiles()
        return created
    }

    /**
     * Opens one of the app's own screens for the agent's `app_open` tool.
     * Returns null when the screen was opened, otherwise the reason it was not.
     *
     * Two kinds of screen, two ways in. The browser activity's own screens are
     * Compose routes whose state lives in BrowserScreen, so they are handed
     * over as a REQUEST the screen consumes; every other screen is an activity
     * of its own and is started with the profile extras its launcher uses.
     */
    fun openScreen(name: String): String? {
        if (name in AgentAppActions.IN_APP_ROUTES) {
            screenRequest.value = name
            return null
        }
        val context = getApplication<Application>()
        val id = profileId.value
        val label = profile.name.ifBlank { id }
        val intent = when (name) {
            "theme" -> Intent(context, ThemeStudioActivity::class.java)
            "agent_settings" -> Intent(context, AgentSettingsActivity::class.java)
                .putExtra(AgentSettingsActivity.EXTRA_PROFILE_ID, id)
            "agent_chats" -> Intent(context, AgentSessionsActivity::class.java)
                .putExtra(AgentSessionsActivity.EXTRA_PROFILE_ID, id)
            "ai_tasks" -> Intent(context, AiTasksActivity::class.java)
            "local_ai" -> Intent(context, LocalAiActivity::class.java)
                .putExtra(LocalAiActivity.EXTRA_PROFILE_ID, id)
            "devices" -> Intent(context, DevicePickerActivity::class.java)
                .putExtra(DevicePickerActivity.EXTRA_PROFILE_ID, id)
            "passwords" -> Intent(context, PasswordsActivity::class.java)
                .putExtra(PasswordsActivity.EXTRA_PROFILE_ID, id)
                .putExtra(PasswordsActivity.EXTRA_PROFILE_NAME, label)
            "wallet" -> Intent(context, WalletActivity::class.java)
                .putExtra(WalletActivity.EXTRA_PROFILE_ID, id)
                .putExtra(WalletActivity.EXTRA_PROFILE_NAME, label)
            else -> return "there is no '$name' screen"
        }
        // From an application context, never an activity one.
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.exceptionOrNull()?.let {
            "'$name' could not be opened: ${it.message ?: it::class.java.simpleName}"
        }
    }

    // ---------- Password vault: login autofill + save prompt ----------

    /**
     * Offer-sheet payload: the logins matching the login form the user just
     * focused. Holds decrypted [SavedCredential]s (the sheet itself only ever
     * RENDERS username/title/domain — passwords are passed straight to the
     * page fill and nowhere else).
     *
     * [locked] marks the variant shown when a login field is focused while
     * the vault is locked for this process: [credentials] is then ALWAYS
     * empty — the sheet must not reveal whether anything is stored, let alone
     * what — and the only way forward is the user's own unlock tap
     * ([unlockVaultForOffer]).
     */
    data class VaultOffer(
        val host: String,
        val credentials: List<SavedCredential>,
        val locked: Boolean = false
    )

    /**
     * Save-prompt payload. The reported password exists ONLY in this state
     * (plus the sheet argument) until the user taps Save — never in a log, a
     * cache or any other field — and disappears with the prompt.
     */
    data class VaultSavePrompt(
        val host: String,
        val username: String,
        val password: String
    )

    /** Offer sheet state (rendered by BrowserScreen → VaultOfferSheet). */
    var vaultOffer by mutableStateOf<VaultOffer?>(null)
        private set

    /** Save-prompt sheet state (rendered by BrowserScreen → VaultSaveSheet). */
    var vaultSavePrompt by mutableStateOf<VaultSavePrompt?>(null)
        private set

    /**
     * The process-wide wallet engine (bound to this profile in [initialize],
     * DEFERRED — see there). Exposed for BrowserScreen to render the dApp
     * confirmation sheets. IMPORTANT: composition reads [walletRequests],
     * NOT the engine's own flow — touching `graph.walletEngine` at first
     * composition would lazy-load the whole crypto stack (web3j/BC/jackson)
     * on the UI thread and stall the first frames; this accessor is only
     * safe to call once a pending request exists (post-bind).
     */
    val walletEngine: com.roombrowser.browser.wallet.WalletEngineApi
        get() = graph.walletEngine

    /**
     * Mirror of the engine's pending dApp request queue, populated only
     * after the deferred bind. Starts empty and stays empty for profiles
     * with no wallet activity — reading it in composition never triggers
     * the crypto-stack class load.
     */
    val walletRequests = kotlinx.coroutines.flow.MutableStateFlow<List<com.roombrowser.browser.wallet.DappRequest>>(emptyList())

    /**
     * Push wallet state changes to every live page: chainChanged (EVM hex
     * chainId) when the active network per chain changes, accountsChanged
     * when the EVM account set changes. Collectors are cancel-and-replace
     * (one generation alive — the observeTabCounts lesson) and only emit on
     * an actual CHANGE, so re-binds never spam pages with synthetic events.
     */
    private var walletEventsJob: kotlinx.coroutines.Job? = null

    private fun observeWalletEvents() {
        walletEventsJob?.cancel()
        lastWalletChainIds = emptyMap()
        lastWalletEvmAddresses = emptyList()
        walletEventsJob = viewModelScope.launch {
            // Mirror the pending-request queue for composition (see
            // [walletRequests] — the UI must not touch the engine directly
            // before the bind).
            launch {
                walletEngine.pendingRequests.collect { walletRequests.value = it }
            }
            launch {
                walletEngine.activeNetworks.collect { active ->
                    if (active != lastWalletChainIds) {
                        val previous = lastWalletChainIds
                        lastWalletChainIds = active
                        // The FIRST population stays silent — pages ask for
                        // the current chain themselves via eth_chainId. Any
                        // LATER change emits chainChanged (EVM: hex chainId).
                        if (previous.isNotEmpty()) {
                            active.forEach { (chain, network) ->
                                if (previous[chain]?.chainId != network.chainId &&
                                    chain == com.roombrowser.domain.wallet.model.ChainType.EVM
                                ) {
                                    // The parentheses are the fix, not style:
                                    // `+` binds tighter than `?:`, so
                                    // `"0x" + x?.y ?: z` makes the elvis's left
                                    // operand the whole concatenation — never
                                    // null, so the fallback was unreachable and
                                    // a non-decimal chainId emitted the literal
                                    // string "0xnull" to every connected dApp.
                                    val hex = "0x" + (
                                        network.chainId.toLongOrNull(10)
                                            ?.toString(16)?.lowercase()
                                            ?: network.chainId.removePrefix("0x")
                                        )
                                    emitWalletEvent("chainChanged", "\"$hex\"")
                                }
                            }
                        }
                    }
                }
            }
            launch {
                walletEngine.accounts.collect { accounts ->
                    val evm = accounts
                        .filter { it.chainType == com.roombrowser.domain.wallet.model.ChainType.EVM }
                        .map { it.address }
                    if (evm != lastWalletEvmAddresses) {
                        val previous = lastWalletEvmAddresses
                        lastWalletEvmAddresses = evm
                        // The INITIAL population stays silent — pages ask for
                        // accounts themselves via eth_accounts. Any LATER
                        // change (add/remove account) emits to every page.
                        if (previous.isNotEmpty()) {
                            val jsonArray = evm.joinToString(
                                prefix = "[", separator = ",", postfix = "]"
                            ) { address -> "\"$address\"" }
                            emitWalletEvent("accountsChanged", jsonArray)
                        }
                    }
                }
            }
        }
    }

    /** Relay one EIP-1193 event to every live session's wallet bridge. */
    private fun emitWalletEvent(event: String, payloadJson: String) {
        val bridges = walletBridges.values.toList()
        bridges.forEach { it.emitEvent(event, payloadJson) }
    }

    /**
     * Hosts whose offer the user dismissed for the CURRENT page — a
     * re-focused login field must not re-summon a sheet the user just closed.
     * Cleared on every navigation (a fresh page is a fresh question).
     */
    private val dismissedOfferHosts = mutableSetOf<String>()

    /** Wired into every engine in [createSession] (via RoomVaultBridge). */
    private val vaultCallbacks = object : RoomVaultBridge.Callbacks {
        override fun onCredentialsRequested(session: EngineSession, host: String, href: String) {
            handleVaultRequest(session, host)
        }

        override fun onCredentialReported(
            session: EngineSession,
            host: String,
            username: String,
            password: String
        ) {
            handleVaultReport(session, host, username, password)
        }
    }

    /**
     * The user focused a password field on [session]. Only the ACTIVE tab's
     * engine may surface UI (a background tab's page cannot).
     *
     * LOCKED VAULT: the vault starts locked in every ':browser' process, so
     * treating "locked" as "say nothing" made the whole flow (open site ->
     * tap the password field -> fill) silently do NOTHING after every process
     * death. The locked answer is now the offer sheet's locked variant: it
     * carries NO credentials and no counts — a locked vault still reveals
     * nothing about what is stored — and its single action is the user's own
     * unlock tap. The biometric gate is never started from here: focusing a
     * login field must never raise a prompt by itself, only the tap may.
     */
    private fun handleVaultRequest(session: EngineSession, host: String) {
        if (session !== activeSession) return
        if (vaultOffer != null) return
        if (host in dismissedOfferHosts) return
        if (!graph.credentialRepo.isUnlocked.value) {
            vaultOffer = VaultOffer(host, emptyList(), locked = true)
            return
        }
        viewModelScope.launch {
            val matches = runCatching {
                graph.credentialRepo.findForDomain(profileId, host)
            }.getOrNull() ?: return@launch
            // The active tab may have changed while the lookup ran.
            if (session !== activeSession || matches.isEmpty()) return@launch
            vaultOffer = VaultOffer(host, matches)
        }
    }

    /**
     * "Unlock" on the LOCKED offer sheet. Runs the UI-owned biometric /
     * device-credential gate (same contract as [savePromptedLogin]: the gate
     * must genuinely have passed before the repo is told), then unlocks this
     * process's vault and re-runs the offer so the now-available logins
     * replace the locked prompt in place.
     *
     * SECURITY: this is strictly user-initiated — nothing else in this class
     * calls it, and a cancelled or failed gate is a no-op ([onFailure] is
     * deliberately empty: the sheet stays locked and the vault stays locked).
     */
    fun unlockVaultForOffer(
        gateProvider: (onSuccess: () -> Unit, onFailure: () -> Unit) -> Unit
    ) {
        val offer = vaultOffer ?: return
        if (!offer.locked) return
        // Positional call: a function-type value cannot take named arguments
        // (K2 prohibits them for function types).
        if (graph.credentialRepo.isUnlocked.value) {
            // Another surface unlocked while this sheet was up — no gate needed.
            rerunVaultOffer(offer.host)
        } else {
            gateProvider(
                {
                    if (!graph.credentialRepo.isUnlocked.value) {
                        graph.credentialRepo.unlock()
                    }
                    rerunVaultOffer(offer.host)
                },
                { /* Stay locked; the sheet keeps its locked state. */ }
            )
        }
    }

    /**
     * Re-runs the offer lookup for [host] after an unlock, settling the
     * EXISTING sheet rather than asking the user to focus the field again.
     * Nothing is shown when the host has no saved logins (an unlocked lookup
     * that finds nothing is a silent, empty answer — same as the original
     * path), and a sheet whose host no longer matches (navigation, dismissal,
     * tab switch) is left alone.
     */
    private fun rerunVaultOffer(host: String) {
        val session = activeSession ?: return
        viewModelScope.launch {
            val matches = runCatching {
                graph.credentialRepo.findForDomain(profileId, host)
            }.getOrNull() ?: return@launch
            if (session !== activeSession) return@launch
            if (vaultOffer?.host != host) return@launch
            vaultOffer = if (matches.isEmpty()) null else VaultOffer(host, matches)
        }
    }

    /**
     * A login form submitted on the active page. POLICY: the save prompt is
     * allowed to appear while the vault is LOCKED (first-run users have
     * nothing saved yet — the prompt is the discovery path) and the
     * biometric gate runs only when the user actually taps Save. Private
     * tabs persist nothing, so they never prompt. Duplicate suppression
     * (same profile+domain+username AND same password) needs decrypted rows
     * and therefore only runs while unlocked; locked reports skip the
     * comparison and prompt (the check is re-run at Save time).
     */
    private fun handleVaultReport(
        session: EngineSession,
        host: String,
        username: String,
        password: String
    ) {
        if (session !== activeSession) return
        if (password.isEmpty()) return
        if (pageState.isPrivate) return
        viewModelScope.launch {
            if (graph.credentialRepo.isUnlocked.value) {
                val duplicate = runCatching {
                    graph.credentialRepo.findForDomain(profileId, host)
                }.getOrNull()?.any { it.username == username && it.password == password } == true
                if (duplicate) return@launch
            }
            if (session !== activeSession) return@launch
            vaultSavePrompt = VaultSavePrompt(host, username, password)
        }
    }

    /** Offer sheet dismissed (outside tap / Back): same page stays quiet. */
    fun dismissVaultOffer() {
        vaultOffer?.let { dismissedOfferHosts.add(it.host) }
        vaultOffer = null
    }

    /**
     * "Not now" on the save prompt: forget the reported login entirely — and
     * tell the page world to forget it too. The injected vault script
     * suppresses a re-report of the same (host, username, password) for 30
     * seconds, which is right while several detection paths fire for ONE
     * submit and wrong the moment the user declines an EARLY report (the
     * eye-toggle click on a formless layout, say) and the REAL submit follows
     * seconds later — same values, so without this reset the genuine login
     * would never prompt. `__roomVaultReset` is a fire-and-forget call on the
     * active session: a page that navigated away between the prompt and this
     * tap has a fresh script anyway, and a closed session has nothing to
     * re-arm.
     */
    fun dismissVaultSavePrompt() {
        vaultSavePrompt = null
        activeSession?.evaluateJs(
            "window.__roomVaultReset && window.__roomVaultReset()",
            null
        )
    }

    /** Navigation hook (onPageStarted): retires the offer + its suppressions. */
    private fun invalidateVaultOfferOnNavigation() {
        vaultOffer = null
        dismissedOfferHosts.clear()
    }

    /**
     * Fills the picked login into the page that requested it. SECURITY: the
     * active engine's CURRENT url is re-validated against the offer's host
     * right before the values are handed to JS — credentials only ever enter
     * the page that asked for them (the bridge validated the same host family
     * when the request arrived; this closes the focus→pick window against a
     * navigation or tab switch in between). The payload is JSON-quoted —
     * values are never naively interpolated into a JS string.
     */
    fun fillVaultCredential(credential: SavedCredential) {
        val offer = vaultOffer ?: return
        // The locked variant carries no credentials, so there is nothing to
        // fill; refuse it explicitly rather than trusting the sheet to have
        // hidden its rows.
        if (offer.locked) return
        val session = activeSession
        val currentHost = session?.url?.let { UrlIntelligence.hostOf(it) }
        vaultOffer = null
        if (session == null || currentHost == null) return
        if (!CredentialDomainMatcher.matches(offer.host, currentHost)) return
        val payload = JSONObject()
            .put("u", credential.username)
            .put("p", credential.password)
            .toString()
        session.evaluateJs(
            "window.__roomVaultFill && window.__roomVaultFill(${jsStringLiteral(payload)})",
            null
        )
    }

    /** [value] as a double-quoted JS string literal (JSON quoting rules). */
    private fun jsStringLiteral(value: String): String =
        JSONObject.quote(value)
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")

    /**
     * "Save" on the save-prompt sheet.
     *
     * [gateProvider] runs the biometric / device-credential gate and must
     * invoke exactly one callback — the gate is UI-owned because the
     * ViewModel has no Activity (BrowserScreen lends it its own). On gate
     * success this process's vault is unlocked for the session (repo
     * contract: the gate must have genuinely passed before unlock()) and the
     * login is stored; on failure the user sees "Vault locked — not saved"
     * and nothing is written. The duplicate check is re-run here because the
     * prompt-time check was skipped while locked.
     */
    fun savePromptedLogin(
        gateProvider: (onSuccess: () -> Unit, onFailure: () -> Unit) -> Unit
    ) {
        val prompt = vaultSavePrompt ?: return
        // The sheet is gone the moment Save is tapped — a cancelled biometric
        // prompt must not resurrect it.
        vaultSavePrompt = null
        val commit: () -> Unit = {
            if (!graph.credentialRepo.isUnlocked.value) {
                graph.credentialRepo.unlock()
            }
            viewModelScope.launch {
                val duplicate = runCatching {
                    graph.credentialRepo.findForDomain(profileId, prompt.host)
                }.getOrNull()?.any {
                    it.username == prompt.username && it.password == prompt.password
                } == true
                if (duplicate) {
                    emitMessage("Login already saved")
                    return@launch
                }
                runCatching {
                    graph.credentialRepo.save(
                        profileId = profileId,
                        domain = prompt.host,
                        username = prompt.username,
                        password = prompt.password,
                        title = null
                    )
                }.onSuccess {
                    emitMessage("Login saved for ${prompt.host}")
                }.onFailure {
                    emitMessage("Vault locked — not saved")
                }
            }
        }
        if (graph.credentialRepo.isUnlocked.value) {
            commit()
        } else {
            // Positional call: a function-type value cannot take named
            // arguments (K2 prohibits them for function types).
            gateProvider(
                commit,
                { emitMessage("Vault locked — not saved") }
            )
        }
    }

    // ---------- Search suggestions ----------

    suspend fun fetchSuggestions(query: String): List<String> {
        if (!profileSettings().searchSuggestions || query.isBlank()) return emptyList()
        val engine = com.roombrowser.domain.model.SearchEngines.byId(profileSettings().searchEngineId)
        val template = engine.suggestionUrlTemplate ?: return emptyList()
        val url = template.replace("{query}", java.net.URLEncoder.encode(query, "UTF-8"))
        return withContext(Dispatchers.IO) {
            runCatching {
                httpClient.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { response ->
                    if (!response.isSuccessful) return@use emptyList()
                    val body = response.body?.string() ?: return@use emptyList()
                    parseSuggestions(body)
                }
            }.getOrDefault(emptyList())
        }
    }

    private fun parseSuggestions(body: String): List<String> = runCatching {
        when {
            body.trimStart().startsWith("[") -> {
                val arr = JSONArray(body)
                (0 until arr.length()).mapNotNull { i ->
                    (arr.opt(i) as? String) ?: (arr.opt(i) as? JSONArray)?.optString(0)
                }.filter { it.isNotBlank() }
            }
            else -> emptyList()
        }
    }.getOrDefault(emptyList())

    private fun refreshBookmarks() {
        viewModelScope.launch { bookmarks = browserRepo.bookmarks(profileId) }
    }

    private fun emitMessage(message: String) {
        viewModelScope.launch { snackbar.emit(message) }
    }

    /**
     * The user-facing text for a certificate failure.
     *
     * BRANCHES ON THE CODE SPACE THE FACADE FIXES for
     * [PageErrorKind.CERTIFICATE]: the platform's `SslError.SSL_*` values,
     * 0..5. The numbers are spelled out as constants rather than referenced
     * through `android.net.http.SslError`, because a shared file naming an
     * engine type is exactly the coupling the facade exists to remove -- and
     * the code space is part of the contract, not a detail of one engine.
     *
     * THE ENGINE'S OWN DESCRIPTION IS DELIBERATELY NOT USED, even when it
     * supplies one. It is a free-form string from the engine, and the GeckoView
     * adapter fills it with an internal diagnostic (`"category=security"`)
     * which would otherwise be rendered to the user verbatim. Naming the
     * specific fault is worth doing, so it is derived from the code instead.
     */
    private fun sslErrorText(errorCode: Int): String = when (errorCode) {
        SSL_EXPIRED, SSL_DATE_INVALID -> "The site's certificate has expired."
        // NOT "the site's certificate". A network that intercepts TLS presents
        // its own certificate for the host that was asked for, and this is the
        // code the platform reports for that — so the certificate is named as
        // the thing that does not match, never the site as the thing at fault.
        SSL_IDMISMATCH -> "The certificate does not match the site's hostname."
        SSL_NOTYETVALID -> "The site's certificate is not valid yet."
        SSL_UNTRUSTED -> "The site's certificate is not trusted."
        SSL_INVALID -> "The site's certificate is invalid."
        else -> "The site's certificate could not be verified."
    }

    /** The page a failed main-frame load gets, given what the engine reported
     *  and whether this device is actually online. */
    private fun transportFailure(url: String, hostLookup: Boolean): PageError =
        when (PageFailure.of(hostLookup, deviceOnline())) {
            PageFailure.OFFLINE -> PageError.NoInternet(url)
            PageFailure.DNS -> PageError.DnsFailure(url)
            PageFailure.UNREACHABLE -> PageError.Unreachable(url)
        }

    /**
     * Whether this device holds a connection that claims to reach the
     * internet — the fact the engine's error kind cannot supply, and the one
     * that separates "your network is down" from "that server did not answer".
     *
     * NET_CAPABILITY_INTERNET, not ..._VALIDATED: a device whose connectivity
     * probe is itself blocked (a corporate firewall, a VPN that drops the
     * probe host) never reports VALIDATED while browsing fine, and reading
     * that as "offline" would recreate the same lie in the other direction.
     */
    private fun deviceOnline(): Boolean = runCatching {
        val manager = getApplication<Application>()
            .getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = manager.activeNetwork ?: return false
        manager.getNetworkCapabilities(network)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(false)

    override fun onCleared() {
        Log.d(NAV_TAG, "vm=$navId onCleared")
        runCatching { agent.shutdown() }
        runCatching { devtools.close() }
        // Per-tab engines must not outlive the ViewModel's scope.
        runCatching { destroyAllWebViews() }
        if (::downloadEngine.isInitialized) downloadEngine.shutdown()
        // The TTS engine is process-resident; releasing it here keeps a dead
        // screen from owning the audio device.
        if (narration != null) runCatching { narrator.shutdown() }
        super.onCleared()
    }

    companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000

        /**
         * Rows in the omnibox suggestion list. Enough to cover a real
         * decision, few enough that the dropdown never becomes the page —
         * the keyboard already owns half the screen.
         */
        private const val MAX_OMNIBOX_SUGGESTIONS = 6

        /**
         * The string extra Chromium writes into an `intent://` URI as
         * `S.browser_fallback_url` (Intent.parseUri maps the `S.` prefix to
         * string extras). When nothing on the device resolves the intent,
         * this URL -- http/https only -- is what the tab loads instead.
         */
        private const val BROWSER_FALLBACK_URL_EXTRA = "browser_fallback_url"

        // The `SslError.SSL_*` code space the facade fixes for
        // PageErrorKind.CERTIFICATE, spelled out as numbers so that no file
        // above the facade has to name an engine type. See sslErrorText.
        const val SSL_NOTYETVALID = 0
        const val SSL_EXPIRED = 1
        const val SSL_IDMISMATCH = 2
        const val SSL_UNTRUSTED = 3
        const val SSL_DATE_INVALID = 4
        const val SSL_INVALID = 5

        /** Navigation state-machine log tag — the CI per-test logcat greps
         *  these to reconstruct the exact callback order (see the Tabs/Wallet
         *  e2e forensics). */
        private const val NAV_TAG = "RoomNav"

        /** Live per-tab engine budget — beyond this, oldest background
         *  tabs lose their engine (rebuilt lazily on re-selection). */
        const val MAX_LIVE_WEBVIEWS = 4

        /**
         * The owners a [pinTabForAgent] pin can belong to. One tab per owner:
         * a chat turn and a scheduled run may hold two different tabs at the
         * same time, and neither may lift the other's pin (the old single
         * slot let a task's close() un-pin a running turn's tab).
         */
        const val PIN_OWNER_CHAT = "chat"
        const val PIN_OWNER_TASK = "task"

        /**
         * Trailing debounce for the shields refresh (F-05). The window is
         * long enough to swallow a whole burst of blocked sub-resources (they
         * land within the first seconds of a page load) and short enough that
         * the shields numbers settle visibly before a human could open the
         * sheet and read them.
         */
        private const val SHIELDS_REFRESH_DEBOUNCE_MS = 500L

        /**
         * Flush window for batched block-event inserts (F-05). Same order as
         * the shields window on purpose: a batch that flushes while the
         * debounce is still running would refresh against rows that are about
         * to change again.
         */
        private const val BLOCK_FLUSH_MS = 500L

        /**
         * Coalescing window for per-tab persistence writes (F-10). A page
         * load's start/finish/touch events all land within it, so a burst
         * resolves to one upsert; any burst that outlasts the window simply
         * produces one upsert per window, never a lost write.
         */
        private const val TAB_WRITE_COALESCE_MS = 500L

        const val READER_SCRIPT = """
            (function(){
              var candidates = document.querySelectorAll('article, main, [role=main], .post, #content, .content');
              var best = null; var bestScore = -1;
              candidates.forEach(function(el){
                var text = el.innerText || '';
                var score = text.length + (el.querySelector('p') ? text.length : 0);
                if (score > bestScore && text.length > 250) { best = el; bestScore = score; }
              });
              if (!best) best = document.body;
              var clone = best.cloneNode(true);
              clone.querySelectorAll('script,style,nav,footer,header,aside,iframe,form,button').forEach(function(n){n.remove();});
              return JSON.stringify({
                title: document.title,
                byline: (document.querySelector('[rel=author],.author,.byline')||{}).innerText || '',
                html: clone.innerHTML
              });
            })()
        """
    }
}

// =========================================================================
// EVENT-COALESCING HELPERS (F-05 / F-10)
//
// Three small, engine-free classes that own the app's per-event write
// coalescing. They live in this file — not beside the repository or the DAOs
// — because the coalescing WINDOW is a UI-event concern (bursts of engine
// callbacks), while the flush bodies stay ViewModel methods that talk to the
// repository through its existing seams. Being top-level and Android-free
// is what makes their burst semantics unit-testable (EventCoalescingTest).
// =========================================================================

/**
 * A trailing-edge debouncer: repeated [call]s within [windowMs] collapse,
 * and [fire] runs once, [windowMs] after the LAST of them.
 *
 * WHY THE OUTER LAUNCH: callers include WebView's request-interception
 * threads, so [call] may arrive on any thread. The cancel-and-restart pair
 * must be atomic to be a debounce at all, so it is serialized onto the
 * scope's own (main) dispatcher — two calls racing from two engines can
 * only interleave as whole pairs, which is exactly the trailing edge.
 *
 * Structured: [fire] runs in the scope, so it is cancelled with it — no
 * leak, no fire after teardown.
 */
internal class TrailingDebounce(
    private val scope: CoroutineScope,
    private val windowMs: Long,
    private val fire: suspend () -> Unit
) {
    private var job: Job? = null

    fun call() {
        scope.launch {
            job?.cancel()
            job = scope.launch {
                delay(windowMs)
                fire()
            }
        }
    }
}

/**
 * Coalesces per-tab persistence into one debounced write per tab id.
 *
 * MERGE RULES (they reproduce, in one write, exactly the row the LAST
 * write of the burst would have produced):
 *  - `url`: the latest caller's url wins — a navigation's finish overwrites
 *    its own start.
 *  - `title`: null means "keep whatever is stored", so it only ever moves
 *    forward to a known title and never resurrects a stale one.
 *  - `touch`: sticky — a burst that touched the tab at any point is a burst
 *    the user looked at, and the merged write stamps it as such.
 *
 * WHY THE SUPERSEDE CHECK IN THE CATCH: restarting the window cancels the
 * in-flight delay, and that cancellation must NOT flush (the newer window
 * owns the merged state now) — while cancelling the WHOLE SCOPE must flush,
 * because the ViewModel is going away and the last merged write would
 * otherwise never land. `scope.isActive` is what tells those two apart.
 * The flush itself runs under [NonCancellable] so the teardown case can
 * still reach the database after every suspension point has died.
 *
 * MAIN-THREAD ONLY for [persist] (the merge state is a plain map) — the
 * callers are the engine's page callbacks, which the facade delivers on
 * main; [BrowserViewModel.persistTab] documents the same contract.
 */
internal class TabWriteCoalescer(
    private val scope: CoroutineScope,
    private val windowMs: Long,
    private val write: suspend (id: String, url: String, title: String?, touch: Boolean) -> Unit
) {
    private class Pending(
        var url: String,
        var title: String?,
        var touch: Boolean
    )

    private val pending = LinkedHashMap<String, Pending>()
    private var flushJob: Job? = null

    fun persist(id: String, url: String, title: String?, touch: Boolean) {
        mergeInto(id, url, title, touch)
        flushJob?.cancel()
        flushJob = scope.launch {
            try {
                delay(windowMs)
            } catch (cancelled: CancellationException) {
                // Superseded by a newer persist: the merged state stays put,
                // the new window will flush it.
                if (scope.isActive) throw cancelled
                // Scope teardown: fall through and land the write below.
            }
            withContext(NonCancellable) { flushNow() }
        }
    }

    /**
     * The awaited variant the profile-switch save uses: merges [id]'s values
     * in and lands EVERY pending write right now — this one and every other
     * tab's — so a later window can never stamp pre-switch values back over
     * the snapshot, and no other tab's pending write is left racing the
     * process restart that follows. MAIN-THREAD ONLY like [persist] (the
     * switch executor runs on the activity's Main.immediate lifecycleScope,
     * which is what serializes it against the window coroutines).
     */
    suspend fun persistNow(id: String, url: String, title: String?, touch: Boolean) {
        mergeInto(id, url, title, touch)
        flushJob?.cancel()
        withContext(NonCancellable) { flushNow() }
    }

    /** The merge rules above, as one place for both entry points. */
    private fun mergeInto(id: String, url: String, title: String?, touch: Boolean) {
        val existing = pending[id]
        if (existing == null) {
            pending[id] = Pending(url, title, touch)
        } else {
            existing.url = url
            if (title != null) existing.title = title
            existing.touch = existing.touch || touch
        }
    }

    private suspend fun flushNow() {
        val writes = pending.toList()
        pending.clear()
        for ((id, state) in writes) {
            write(id, state.url, state.title, state.touch)
        }
    }
}

/**
 * Batches blocked-resource records: [record] queues an event (from any
 * engine callback thread — the channel never suspends), and a single
 * drainer coroutine writes each ~[windowMs] window as one batch.
 *
 * WHY A PARKED DRAINER AND NOT A TICKER: the drainer suspends on
 * [Channel.receive] until the first block of a burst arrives, so a session
 * that blocks nothing costs one parked continuation and zero wakeups; a
 * periodic ticker would burn a wakeup per interval forever. The window is
 * measured from the batch's FIRST event, so a burst's tail always flushes
 * within [windowMs] of going quiet — the "last items in a burst" can never
 * sit queued waiting for a next event that never comes.
 *
 * NOTHING IS DROPPED AT TEARDOWN: the drainer is a child of the scope it
 * was given (an IO child of the ViewModel's scope). When that scope is
 * cancelled the `finally` flushes BOTH the batch that was already being
 * assembled ([inFlight]) AND whatever was still queued — through a
 * [NonCancellable] flush, because every suspension point in a cancelled
 * coroutine is dead by then. The in-flight batch has to be a FIELD for
 * this to work: a cancelled `withTimeoutOrNull` unwinds straight past the
 * local variable that held it.
 */
internal class BlockRecorder(
    private val scope: CoroutineScope,
    private val windowMs: Long,
    private val flush: suspend (List<Pair<String, String>>) -> Unit
) {
    private val events = Channel<Pair<String, String>>(Channel.UNLIMITED)

    /** The batch currently being assembled. Owned by the drainer alone. */
    private var inFlight: MutableList<Pair<String, String>>? = null

    init {
        scope.launch { drain() }
    }

    fun record(host: String, category: String) {
        // trySend on an UNLIMITED channel always succeeds without suspending,
        // which is what makes this safe from the interception threads.
        events.trySend(host to category)
    }

    private suspend fun drain() {
        try {
            while (true) {
                val batch = mutableListOf<Pair<String, String>>()
                inFlight = batch
                // Park until the burst's first event, then keep absorbing
                // until the window closes on it.
                batch.add(events.receive())
                withTimeoutOrNull(windowMs) {
                    while (true) batch.add(events.receive())
                }
                // Handed to flush — cleared BEFORE it runs so a cancellation
                // mid-flush cannot write the same batch twice.
                inFlight = null
                flush(batch)
            }
        } finally {
            val batch = inFlight ?: mutableListOf()
            inFlight = null
            while (true) {
                val event = events.tryReceive().getOrNull() ?: break
                batch.add(event)
            }
            if (batch.isNotEmpty()) {
                withContext(NonCancellable) { flush(batch) }
            }
        }
    }
}
