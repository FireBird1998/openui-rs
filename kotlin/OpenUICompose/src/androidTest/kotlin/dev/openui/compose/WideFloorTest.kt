package dev.openui.compose

import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A container's floor wider than Compose's `Constraints` hold beside the
 * column's bound: an app's density of 256 makes a default Card's two 16 dp
 * pads 8,192 px, so a Card growing in a row narrower than that is given its
 * floor, and a row that built that width by hand beside the 262,142 px
 * height bound (a host that doesn't scroll) threw "Can't represent a width
 * of 8192 and height of 262142". Every constraint the library makes from a
 * bound and a floor or a minimum is fitted (`fitConstraints`): the Card is
 * laid out at its floor and its text draws.
 */
@RunWith(AndroidJUnit4::class)
class WideFloorTest {
    @get:Rule
    val compose = createComposeRule()

    private val shown = mutableListOf<LiveProgram>()

    @After
    fun dispose() {
        shown.forEach(LiveProgram::dispose)
    }

    private var shift by mutableStateOf(IntOffset.Zero)

    @Test
    fun aGrowingCardWhoseFloorIsWiderThanConstraintsHoldBesideTheBoundIsDrawn() {
        val density = Density(256f, 1f)
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show("root = Stack([Card([TextContent(\"Wide\")])], \"row\")") }
        compose.setContent {
            // The text 40 px tall at this density, so it fits the screen when brought into view.
            MaterialTheme(colorScheme = lightColorScheme(), typography = Typography(bodyLarge = TextStyle(fontSize = (40f / 256f).sp, lineHeight = (52f / 256f).sp))) {
                Surface(Modifier.fillMaxSize()) {
                    CompositionLocalProvider(LocalDensity provides density) {
                        // A host that doesn't scroll; the drawing is moved by placement only.
                        Box(Modifier.fillMaxSize()) {
                            Box(Modifier.layout { measurable, constraints ->
                                val placeable = measurable.measure(constraints)
                                layout(placeable.width, placeable.height) { placeable.placeRelative(shift.x, shift.y) }
                            }) { ElementView(live) }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        // A default Card's padding is Material 3's 16 dp on each side (README, Card padding).
        val floor = 2 * with(density) { 16.dp.roundToPx() }
        val drawn = compose.drawnText("Wide")
        val screen = compose.onRoot().fetchSemanticsNode().size
        assertEquals("a default Card's floor at density 256", 8_192, floor)
        assertTrue("the row is narrower than the floor: ${screen.width}", screen.width < floor)
        assertEquals("the text sits inside the Card's left pad, laid out at its floor: $drawn", floor / 2f, drawn.rect.left, 0.5f)
        // Move the text into the screen, by placement, and read its ink there.
        shift = IntOffset(-drawn.rect.left.toInt() + 4, -drawn.rect.top.toInt() + 4)
        compose.waitForIdle()
        val moved = compose.drawnText("Wide")
        Log.i("OpenUICompose", "WideFloorTest: floor $floor, screen ${screen.width}x${screen.height}, text $drawn, moved $moved")
        assertTrue("the text is laid out: $moved", moved.rect.width > 0f && moved.rect.height > 0f)
        assertEquals("brought to the screen's top left", Offset(4f, 4f), moved.rect.topLeft)
        assertTrue("and draws its ink: $moved", moved.ink > 0)
    }
}
