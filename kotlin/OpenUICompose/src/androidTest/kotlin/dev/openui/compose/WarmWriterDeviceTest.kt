package dev.openui.compose

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

/**
 * `WarmWriterTest`'s checks on ART: the JSON text writer is warmed with
 * every kind of character it treats differently, so ART's JIT compiles it
 * as a long-lived app's would, and then every UTF-16 unit, as a value and as
 * a key, and 20,000 random strings must be written exactly as kotlinx's
 * `toString()` writes them (`WarmWriterChecks`, shared with the JVM test);
 * and the path on which HotSpot's C2 once misran an earlier writer
 * (`WarmWriterChecks.triggerPath`) is walked here too.
 */
@RunWith(AndroidJUnit4::class)
class WarmWriterDeviceTest {
    @Test
    fun everyUnitIsWrittenAsKotlinxWritesItAfterTheWriterIsHot() {
        WarmWriterChecks.warm()
        WarmWriterChecks.everyUnitAndRandomTextAreWrittenAsKotlinxWritesThem()
    }

    /** The path on which HotSpot's C2 once ran the wrong branch of an earlier writer, walked on ART. */
    @Test
    fun theWriterIsRightOnThePathWhereC2OnceMisranIt() {
        WarmWriterChecks.triggerPath(::jsonText)
    }
}
