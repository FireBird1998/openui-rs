package dev.openui.compose

import android.app.Activity
import android.util.Log
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A landscape activity (set in the test manifest), for the form with the real keyboard up. */
class LandscapeActivity : ComponentActivity()

/**
 * Draws the signup form ([signupForm]) in a host that doesn't scroll, of
 * [height] (null: the whole window), and checks what a person filling it
 * needs: each field and the button has a height and its ink is drawn (the
 * drawing is moved by placement only to bring each into the window, since
 * nothing scrolls); typing writes; the Select's menu opens and a pick is
 * written; and Send submits once with the form's state. A column never gives
 * its own child less than its content height (CSS's `min-height: auto`), so
 * nothing is squeezed to nothing by a short host (#262 round 5).
 */
class FormInHost<A : ComponentActivity>(private val compose: AndroidComposeTestRule<ActivityScenarioRule<A>, A>) {
    val events = mutableListOf<HostEvent>()
    val live = formProgram(events)
    private var shift by mutableStateOf(IntOffset.Zero)
    private var keyboardPx by mutableStateOf(0)

    fun draw(height: Dp?) {
        compose.onMain { live.show(signupForm) }
        assertTrue(live.validationErrors.toString(), live.validationErrors.isEmpty())
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    // A fixed height, or the window less the keyboard (once it is up), as an app that pads for it lays out.
                    val padded = keyboardPx
                    val host = when {
                        height != null -> Modifier.fillMaxWidth().height(height)
                        padded > 0 -> Modifier.fillMaxSize().padding(bottom = with(LocalDensity.current) { padded.toDp() })
                        else -> Modifier.fillMaxSize()
                    }
                    // A Box between: a Surface passes its own minimum size on to its content.
                    Box {
                        Box(host) {
                            // The host is what is left inside any padding.
                            Box(Modifier.fillMaxSize().testTag("host")) {
                                Box(Modifier.offset { shift }) {
                                    CompositionLocalProvider(LocalElementDrawing provides formDrawing, LocalFormLive provides live) { ElementView(live) }
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    fun hostHeight(): Int = compose.onNodeWithTag("host").fetchSemanticsNode().layoutInfo.height

    private fun node(label: String) = compose.onNodeWithTag("field:$label", useUnmergedTree = true)

    /** Moves the drawing (placement only) so [label]'s top is at the host's top. */
    private fun bringIntoView(label: String) {
        shift = IntOffset.Zero
        compose.waitForIdle()
        val host = compose.onNodeWithTag("host").fetchSemanticsNode().unclippedBoundsInRoot()
        val field = node(label).fetchSemanticsNode().unclippedBoundsInRoot()
        shift = IntOffset(0, -(field.top - host.top).toInt())
        compose.waitForIdle()
    }

    /**
     * The dark pixels in [area] of the window's own drawing, drawn into a
     * bitmap (not a screen capture, which came back misplaced in landscape
     * with the keyboard up: half of an empty host read as ink).
     */
    private fun inkIn(area: androidx.compose.ui.geometry.Rect): Int {
        var dark = 0
        compose.runOnUiThread {
            val view = compose.activity.window.decorView
            val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bitmap))
            val root = IntArray(2).also { compose.activity.findViewById<android.view.View>(android.R.id.content).getLocationInWindow(it) }
            for (y in (area.top.toInt() + root[1]).coerceAtLeast(0) until (area.bottom.toInt() + root[1]).coerceAtMost(bitmap.height)) {
                for (x in (area.left.toInt() + root[0]).coerceAtLeast(0) until (area.right.toInt() + root[0]).coerceAtMost(bitmap.width)) {
                    val c = bitmap.getPixel(x, y)
                    val luminance = 0.299 * ((c shr 16) and 255) + 0.587 * ((c shr 8) and 255) + 0.114 * (c and 255)
                    if (luminance < 0.45 * 255) dark++
                }
            }
            bitmap.recycle()
        }
        return dark
    }

    /** Every field and the button: a height, laid out where it is, and its ink drawn there. */
    fun everyFieldIsDrawn(where: String) {
        val drawn = signupFields.map { label ->
            bringIntoView(label)
            val rect = node(label).fetchSemanticsNode().unclippedBoundsInRoot()
            val with = inkIn(rect)
            // The same pixels with the drawing moved away: what is dark there
            // without the field (in landscape with the keyboard up the window
            // has a dark band at its top) is not the field's ink.
            shift = IntOffset(shift.x, shift.y + 5_000)
            compose.waitForIdle()
            val without = inkIn(rect)
            Log.i("OpenUICompose", "FormInHost $label: ink $with in place, $without with the drawing moved away")
            label to (rect to (with - without))
        }
        shift = IntOffset.Zero
        compose.waitForIdle()
        val shot = compose.onRoot().captureToImage().asAndroidBitmap()
        val host = compose.onNodeWithTag("host").fetchSemanticsNode().unclippedBoundsInRoot()
        Log.i("OpenUICompose", "FormInHost $where screenshot ${shot.width}x${shot.height}, host $host, ink of the whole host ${inkIn(host)}, by screen capture ${compose.inkIn(host)}")
        Log.i("OpenUICompose", "FormInHost $where host=${hostHeight()} " + drawn.joinToString(" ") { (l, d) -> "$l:h=${d.first.height.toInt()},ink=${d.second}" })
        for ((label, d) in drawn) {
            assertTrue("$where: $label has a height: ${d.first}", d.first.height > 0f)
            assertTrue("$where: $label's ink is drawn: ${d.second}", d.second > 0)
        }
    }

    private fun stored(name: String): JsonPrimitive? = ((live.state["signup"] as? JsonObject)?.get(name) as? JsonObject)?.get("value") as? JsonPrimitive

    private fun until(what: String, holds: () -> Boolean) = assertTrue(what, compose.framesUntil(drawn = holds))

    /** Types into [label], through Compose's input connection or, with [keyboard], the real keyboard's. */
    private fun type(label: String, text: String, keyboard: Boolean) {
        bringIntoView(label)
        node(label).performTouchInput { click() }
        if (!keyboard) {
            node(label).performTextInput(text)
            return
        }
        compose.runOnUiThread {
            val decor = compose.activity.window.decorView
            val connection = checkNotNull(decor.findFocus()?.onCreateInputConnection(EditorInfo()))
            try {
                assertTrue("the editor accepts an IME commit", connection.commitText(text, 1))
            } finally {
                connection.closeConnection()
            }
        }
    }

    /** Fills the form, opens the Select and picks, and submits; one event carries the form's state. */
    fun fillPickAndSubmit(where: String, keyboard: Boolean = false) {
        // Where the real keyboard is, step by step, in the log.
        fun step(name: String) {
            if (!keyboard) return
            compose.waitForIdle()
            var focus = "none"
            compose.runOnUiThread { focus = compose.activity.window.decorView.findFocus()?.javaClass?.simpleName ?: "none" }
            Log.i("OpenUICompose", "FormInHost $where keyboard after $name: visible=${keyboardVisible()} focus=$focus")
        }
        step("start")
        type("Name", "Ada", keyboard)
        until("$where: the name is written") { live.value("\$name") == JsonPrimitive("Ada") }
        step("the name")
        type("Email", "ada@example.com", keyboard)
        until("$where: the email is written") { stored("email") == JsonPrimitive("ada@example.com") }
        step("the email")
        // Typed into both fields with the real keyboard, it is still up. The
        // Select's menu (a popup window) takes the focus next, and Android
        // hides the keyboard then, as a browser closes it when a select is
        // tapped: measured on the arm64 emulator, visible after the email,
        // hidden once the menu opened, after the pick and after Send.
        if (keyboard) assertTrue("$where: the keyboard is still up after typing both fields", keyboardVisible())
        bringIntoView("Colour")
        node("Colour").performTouchInput { click() }
        val inMenu = hasText("Blue") and hasAnyAncestor(isPopup())
        until("$where: the Select's menu opens") { compose.onAllNodes(inMenu).fetchSemanticsNodes().isNotEmpty() }
        step("the Select's menu opened")
        compose.onNode(inMenu).performClick()
        until("$where: the pick is written") { stored("colour") == JsonPrimitive("blue") }
        step("the pick")
        bringIntoView("Send")
        node("Send").performClick()
        until("$where: Send submits") { events.isNotEmpty() }
        step("Send")
        compose.waitForIdle()
        assertEquals("$where: one submit", 1, events.size)
        val form = (events.single().formState as JsonObject)["signup"] as JsonObject
        assertEquals(JsonPrimitive("blue"), (form["colour"] as JsonObject)["value"])
        assertEquals(JsonPrimitive("ada@example.com"), (form["email"] as JsonObject)["value"])
        Log.i("OpenUICompose", "FormInHost $where submitted: ${events.single().formState}")
    }

    fun keyboardVisible(): Boolean {
        var visible = false
        compose.runOnUiThread { visible = compose.activity.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true }
        return visible
    }

    /** Brings the real keyboard up by tapping the Name field, and waits for the host to shrink for it. */
    fun raiseTheKeyboard(where: String): Int {
        val before = hostHeight()
        bringIntoView("Name")
        node("Name").performTouchInput { click() }
        until("$where: the real keyboard is visible") { keyboardVisible() }
        // The window keeps its size for the keyboard (edge to edge); the host
        // pads by the keyboard's inset, read from the window, as an app does.
        compose.runOnUiThread {
            val decor = compose.activity.window.decorView
            keyboardPx = decor.rootWindowInsets.getInsets(WindowInsets.Type.ime()).bottom
        }
        until("$where: the host shrinks for it") { hostHeight() < before }
        Log.i("OpenUICompose", "FormInHost $where: keyboard inset $keyboardPx px")
        return before
    }

    fun dispose() = live.dispose()
}

/** The signup form in portrait hosts that don't scroll, 300 dp and 150 dp tall. */
@RunWith(AndroidJUnit4::class)
class FormHostTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val forms = mutableListOf<FormInHost<ComponentActivity>>()

    @After
    fun dispose() = forms.forEach { it.dispose() }

    private fun inHost(height: Dp) {
        val form = FormInHost(compose).also(forms::add)
        form.draw(height)
        form.everyFieldIsDrawn("$height host")
        form.fillPickAndSubmit("$height host")
        form.everyFieldIsDrawn("$height host, filled")
    }

    @Test
    fun theFormInA300DpHostThatDoesNotScrollIsDrawnWholeAndSubmits() = inHost(300.dp)

    @Test
    fun theFormInA150DpHostThatDoesNotScrollIsDrawnWholeAndSubmits() = inHost(150.dp)
}

/** The signup form filling a landscape window that doesn't scroll, with the real keyboard (Gboard) up. */
@RunWith(AndroidJUnit4::class)
class LandscapeFormTest {
    @get:Rule
    val compose = createAndroidComposeRule<LandscapeActivity>()

    private var form: FormInHost<LandscapeActivity>? = null

    @After
    fun dispose() {
        form?.dispose()
    }

    @Test
    fun theFormInLandscapeWithTheRealKeyboardUpIsDrawnWholeAndSubmits() {
        val activity: Activity = compose.activity
        assertTrue("landscape", activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
        val f = FormInHost(compose).also { form = it }
        f.draw(null)
        val before = f.raiseTheKeyboard("landscape")
        Log.i("OpenUICompose", "LandscapeFormTest: host $before px before the keyboard, ${f.hostHeight()} px with it")
        f.everyFieldIsDrawn("landscape, keyboard up")
        assertTrue("the keyboard is up while every field is drawn", f.keyboardVisible())
        // Asserts the keyboard is up after typing; the Select's menu then
        // hides it (fillPickAndSubmit), so after the submit it is down and
        // the host keeps its padding for it.
        f.fillPickAndSubmit("landscape, keyboard up", keyboard = true)
        f.everyFieldIsDrawn("landscape, host short of the keyboard, filled")
    }
}
