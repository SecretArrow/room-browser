package com.roombrowser

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import com.roombrowser.data.db.AppDatabase
import com.roombrowser.domain.model.ProfileSettings
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ConcurrentHashMap

/**
 * THE TAP-HOLD LINK MENU — the Chrome-style context sheet a long-press on a
 * page link raises ("Open in new tab / Open in background tab / Copy link
 * address / Share / Download"). The menu itself shipped earlier; this file
 * walks the REAL UI to hold its three seams to the wire:
 *
 *  1. "Open in background tab" must open the tab WITHOUT taking the screen
 *     (it shipped calling the same foreground loadUrl as "Open in new tab").
 *  2. "Copy link address" must put the ANCHOR's target on the clipboard.
 *  3. A long-press on a LINKED PICTURE must open the page the picture points
 *     to — the hit test's raw extra is the IMAGE src, and the anchor resolves
 *     through requestFocusNodeHref. The wire answer (/imagetarget requested,
 *     /img.png never used as a target) is the proof.
 */
@RunWith(AndroidJUnit4::class)
class LinkContextMenuE2eTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device: UiDevice = UiDevice.getInstance(instrumentation)
    private val targetContext: Context = instrumentation.targetContext

    private lateinit var server: MockWebServer

    private val hitsByPath = ConcurrentHashMap<String, Int>()

    private val tag = (System.currentTimeMillis() % 100000).toString()
    private val profileName = "E2ELinkMenu$tag"

    /** A 1x1 transparent PNG — the linked picture must actually decode. */
    private val pixelPng = java.util.Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
    )

    /**
     * One page for every path: a fixed-position text link and a fixed-position
     * LINKED PICTURE, both always on screen so the long-press coordinates come
     * straight from the accessibility tree.
     */
    private val pageBody = """
        <!DOCTYPE html><html><body style="margin:0;background:#fff">
        <a href="/target" style="position:fixed;left:30px;top:90px;font-size:26px;padding:14px;display:inline-block">Open me</a>
        <a href="/imagetarget" style="position:fixed;left:30px;top:210px;display:block">
        <img src="/img.png" alt="Image link" style="width:210px;height:110px;display:block;border:0"></a>
        </body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = (request.path ?: "").substringBefore('?')
                hitsByPath[path] = (hitsByPath[path] ?: 0) + 1
                return if (path == "/img.png") {
                    MockResponse()
                        .setHeader("Content-Type", "image/png")
                        .setBody(okio.Buffer().write(pixelPng))
                } else {
                    MockResponse()
                        .setHeader("Content-Type", "text/html; charset=utf-8")
                        .setBody(pageBody)
                }
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    // ------------------------------------------------------------- helpers

    private fun launchMainActivity() {
        val intent = targetContext.packageManager.getLaunchIntentForPackage(targetContext.packageName)
            ?: Intent(Intent.ACTION_MAIN).apply {
                setClassName(targetContext.packageName, "com.roombrowser.main.MainActivity")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
        targetContext.startActivity(intent)
    }

    private fun launchEngineAt(url: String, profileId: String) {
        targetContext.startActivity(
            Intent()
                .setClassName(targetContext.packageName, "com.roombrowser.browser.BrowserActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                .putExtra("com.roombrowser.extra.PROFILE_ID", profileId)
                .putExtra("com.roombrowser.extra.INITIAL_URL", url)
        )
    }

    private fun hasText(text: String, timeoutMs: Long): Boolean =
        device.wait(Until.hasObject(By.text(text)), timeoutMs)

    private fun hasDesc(desc: String, timeoutMs: Long): Boolean =
        device.wait(Until.hasObject(By.desc(desc)), timeoutMs)

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            try {
                Thread.sleep(250)
            } catch (_: InterruptedException) {
            }
        }
        return condition()
    }

    private fun uiTree(): String {
        val dump = StringBuilder()
        runCatching {
            device.executeShellCommand("uiautomator dump /sdcard/e2e-link-menu.xml")
            dump.append(device.executeShellCommand("cat /sdcard/e2e-link-menu.xml").take(2000))
        }
        return dump.toString()
    }

    private fun clickDesc(desc: String, timeoutMs: Long): Boolean {
        val node = device.wait(Until.findObject(By.desc(desc)), timeoutMs) ?: return false
        val b = runCatching { node.visibleBounds }.getOrNull() ?: return false
        device.executeShellCommand("input tap ${b.centerX()} ${b.centerY()}")
        device.waitForIdle(1_000)
        return true
    }

    /** THE long-press: a held swipe at the node's centre (no movement, >500 ms). */
    private fun longPress(node: UiObject2): Boolean {
        val b = runCatching { node.visibleBounds }.getOrNull() ?: return false
        device.executeShellCommand(
            "input swipe ${b.centerX()} ${b.centerY()} ${b.centerX()} ${b.centerY()} 1200"
        )
        device.waitForIdle(1_200)
        return true
    }

    private fun longPressText(text: String): Boolean {
        val node = device.wait(Until.findObject(By.text(text)), 10_000)
            ?: device.wait(Until.findObject(By.desc(text)), 10_000)
            ?: return false
        return longPress(node)
    }

    private fun engineUiUp(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (hasDesc("Address bar", 400)) return true
            if (hasText("Search or type URL", 400)) return true
            if (hasText("Privacy Dashboard", 400)) return true
            try {
                Thread.sleep(250)
            } catch (_: InterruptedException) {
            }
        }
        return hasDesc("Address bar", 500)
    }

    private fun clickCreateScrollAware(): Boolean {
        // Scroll with viewport-relative coordinates: a hardcoded 200,700
        // start lands BELOW the 320x640 CI emulator's screen (y=640), so the
        // swipe never moved anything and the CTA below the fold stayed
        // unreachable — three red CI runs with this exact signature.
        for (round in 1..6) {
            if (clickDesc("Create Profile", 3_000) || clickText("Create Profile", 3_000)) return true
            val h = device.displayHeight
            device.executeShellCommand("input swipe 200 ${h * 8 / 10} 200 ${h * 4 / 10} 300")
            device.waitForIdle(600)
        }
        return false
    }

    private fun clickText(text: String, timeoutMs: Long): Boolean {
        val node = device.wait(Until.findObject(By.text(text)), timeoutMs) ?: return false
        val b = runCatching { node.visibleBounds }.getOrNull() ?: return false
        device.executeShellCommand("input tap ${b.centerX()} ${b.centerY()}")
        device.waitForIdle(1_000)
        return true
    }

    private fun bootstrapFreshProfile(): Boolean {
        device.pressHome()
        launchMainActivity()
        device.waitForIdle(2_000)
        assertTrue(
            "Profile list or first-run state must appear",
            hasText("Your profiles", 90_000) || hasText("Create Profile", 90_000)
        )
        assertTrue("Create Profile affordance must be reachable", clickCreateScrollAware())
        assertTrue("Create-profile dialog should open", hasText("Cancel", 8_000))
        val field = device.wait(Until.findObject(By.clazz("android.widget.EditText")), 8_000)
        assertTrue("Name text field must be visible", field != null)
        device.executeShellCommand("input tap ${field!!.visibleBounds.centerX()} ${field.visibleBounds.centerY()}")
        device.executeShellCommand("input text $profileName")
        device.waitForIdle(1_000)
        val cancel = device.findObjects(By.text("Cancel")).minByOrNull { it.visibleBounds.top }
        val confirm = device.findObjects(By.text("Create Profile"))
            .filter { c ->
                cancel != null && kotlin.math.abs(
                    c.visibleBounds.centerY() - cancel.visibleBounds.centerY()
                ) < 200
            }
            .maxByOrNull { c -> c.visibleBounds.centerX() }
        assertTrue("Dialog confirm button must be found", confirm != null)
        device.executeShellCommand("input tap ${confirm!!.visibleBounds.centerX()} ${confirm.visibleBounds.centerY()}")
        assertTrue("Create dialog should close after confirm", waitUntil(10_000) {
            !device.hasObject(By.text("Cancel"))
        })
        return engineUiUp(40_000)
    }

    private fun readStoredProfile(): Pair<String, ProfileSettings>? {
        val db = Room.databaseBuilder(targetContext, AppDatabase::class.java, AppDatabase.NAME)
            .allowMainThreadQueries()
            .build()
        try {
            val row = runBlocking {
                db.profileDao().all().firstOrNull { it.name == profileName }
            } ?: return null
            val settings = runCatching {
                Json { ignoreUnknownKeys = true }
                    .decodeFromString(ProfileSettings.serializer(), row.settingsJson)
            }.getOrNull() ?: return null
            return Pair(row.id, settings)
        } finally {
            db.close()
        }
    }

    private fun clipboardText(): String? = runCatching {
        val clipboard = targetContext.getSystemService(ClipboardManager::class.java)
        clipboard?.primaryClip?.getItemAt(0)?.text?.toString()
    }.getOrNull()

    // ---------------------------------------------------------------- test

    @Test
    fun tap_hold_menu_opens_background_without_hijack_copies_and_resolves_image_links() {
        val base = server.url("/").toString().trimEnd('/')

        assertTrue("Engine must come up on a fresh profile", bootstrapFreshProfile())
        val storedProfile = readStoredProfile()
        assertTrue(
            "The freshly created profile must be readable from the database\n${uiTree()}",
            storedProfile != null
        )
        val profileId = storedProfile!!.first

        launchEngineAt("$base/page", profileId)
        assertTrue(
            "The server must receive the page request",
            waitUntil(40_000) { (hitsByPath["/page"] ?: 0) >= 1 }
        )

        // BACKGROUND OPEN must not hijack the screen. The menu is up, the
        // row is clicked, /target IS requested — and the omnibox still shows
        // the page the user was reading.
        assertTrue(
            "The long-press must raise the context menu\n${uiTree()}",
            longPressText("Open me") && hasText("Copy link address", 8_000)
        )
        assertTrue(
            "The background-tab row must be present\n${uiTree()}",
            hasDesc("Open in background tab", 4_000)
        )
        assertTrue("The background row must be clickable", clickDesc("Open in background tab", 6_000))
        assertTrue(
            "The background tab must fetch its target on the wire",
            waitUntil(40_000) { (hitsByPath["/target"] ?: 0) >= 1 }
        )
        assertTrue(
            "A background open must leave the reading tab on screen\n${uiTree()}",
            waitUntil(8_000) { device.hasObject(By.textContains("/page")) }
        )

        // COPY LINK ADDRESS: the clipboard carries the anchor's absolute
        // target, not the page URL and not an empty label.
        assertTrue(
            "The long-press must raise the context menu again\n${uiTree()}",
            longPressText("Open me") && hasText("Copy link address", 8_000)
        )
        assertTrue("The copy row must be clickable", clickDesc("Copy link address", 6_000))
        assertTrue(
            "The clipboard must carry the anchor's target\n${uiTree()}",
            waitUntil(8_000) { clipboardText()?.endsWith("/target") == true }
        )

        // THE LINKED PICTURE: the hit test's extra is /img.png; the menu's
        // "Open in new tab" must open the ANCHOR's target (/imagetarget) —
        // the shipped bug opened the picture instead of the page it points to.
        assertTrue(
            "The long-press on the linked picture must raise the menu\n${uiTree()}",
            longPressText("Image link") && hasText("Copy link address", 8_000)
        )
        assertTrue(
            "The image rows must be present for a linked picture\n${uiTree()}",
            hasDesc("Copy image address", 4_000)
        )
        assertTrue("The open row must be clickable", clickDesc("Open in new tab", 6_000))
        assertTrue(
            "The linked picture must open its ANCHOR target, not the image",
            waitUntil(40_000) { (hitsByPath["/imagetarget"] ?: 0) >= 1 }
        )
        assertTrue(
            "The image asset itself must not be the menu's target",
            waitUntil(2_000) { (hitsByPath["/img.png"] ?: 0) <= 1 }
        )
    }
}
