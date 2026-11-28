package dev.openui.compose

import java.lang.reflect.InvocationTargetException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The writer after it is hot: the library's JSON text writer is warmed with
 * every kind of character it treats differently (ASCII, quotes and
 * backslashes, short and long control escapes, two- and three-byte units,
 * surrogate pairs, lone surrogates), so the JVM compiles it as a long-lived
 * app would, and then every UTF-16 unit alone, and thousands of random
 * strings, must be written exactly as kotlinx's `toString()` writes them.
 * Once, HotSpot's C2 compiler was seen sending U+0301 down the control
 * escape branch of the earlier code on one JDK build; this fails if any
 * compiled form of the writer ever writes a different byte. The checks are
 * `WarmWriterChecks`, which the instrumented `WarmWriterDeviceTest` runs on
 * ART too.
 */
class WarmWriterTest {
    /**
     * A copy of the writer's classes (JsonText.kt's) loaded afresh, so the
     * JVM profiles and compiles them from nothing, whatever ran before in
     * this JVM; everything else, kotlinx and OpenUIException included, is
     * the test's own.
     */
    private class FreshWriter(parent: ClassLoader) : ClassLoader(parent) {
        private fun ours(name: String) = name == "dev.openui.compose.JsonTextKt" ||
            name.startsWith("dev.openui.compose.CountedText") || name.startsWith("dev.openui.compose.Children")

        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (!ours(name)) return super.loadClass(name, resolve)
            synchronized(this) {
                findLoadedClass(name)?.let { return it }
                val bytes = checkNotNull(parent.getResourceAsStream(name.replace('.', '/') + ".class")) { "no class file for $name" }
                    .use { it.readBytes() }
                return defineClass(name, bytes, 0, bytes.size)
            }
        }

        private val method = loadClass("dev.openui.compose.JsonTextKt").getMethod("jsonText", JsonElement::class.java)

        fun write(json: JsonElement): String = try {
            method.invoke(null, json) as String
        } catch (thrown: InvocationTargetException) {
            throw thrown.targetException
        }

        /** The writer's string loop ran in this copy, not the test's own. */
        fun isFresh(): Boolean = loadClass("dev.openui.compose.CountedText").classLoader === this
    }

    /**
     * The path on which HotSpot's C2 once ran the wrong branch of an
     * earlier writer (`WarmWriterChecks.triggerPath`): walked by three fresh
     * copies of the writer, each starting cold as in a new JVM, and then by
     * the library's own.
     */
    @Test
    fun theWriterIsRightOnThePathWhereC2OnceMisranIt() {
        repeat(3) {
            val fresh = FreshWriter(WarmWriterTest::class.java.classLoader!!)
            WarmWriterChecks.triggerPath(fresh::write)
            assertTrue("the copy's classes are its own", fresh.isFresh())
        }
        WarmWriterChecks.triggerPath(::jsonText)
    }

    @Test
    fun everyUnitIsWrittenAsKotlinxWritesItAfterTheWriterIsHot() {
        WarmWriterChecks.warm()
        WarmWriterChecks.everyUnitAndRandomTextAreWrittenAsKotlinxWritesThem()
    }

    /** The UTF-8 length of [s], a lone surrogate counted as U+FFFD's three bytes: counted here, not by the writer. */
    private fun utf8(s: String): Long {
        var n = 0L
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            n += when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            i += Character.charCount(cp)
        }
        return n
    }

    /**
     * Text of two-byte, three-byte and four-byte (surrogate pair) units, in
     * turn, whose JSON is at most [bytes] long: every two-byte code from
     * U+0080 to U+07FF, three-byte codes across the plane, astral ones across
     * all of them.
     */
    private fun multiByte(bytes: Long): String {
        val text = StringBuilder()
        var size = 2L
        var k = 0
        while (size + 9 <= bytes) {
            text.append((0x80 + k % 0x780).toChar())
            val three = 0x800 + (k * 7) % (0x10000 - 0x800)
            text.append((if (three in 0xD800..0xDFFF) three - 0x800 else three).toChar())
            text.appendCodePoint(0x10000 + ((k * 7919L) % 0x100000).toInt())
            size += 9
            k++
        }
        return text.toString()
    }

    @Test
    fun multiByteTextExactlyAtTheLimitIsWrittenWholeAndOneByteOverIsRefusedAfterTheWriterIsHot() {
        WarmWriterChecks.warm()
        // Each ending is the last unit before the closing quote, with its size in the JSON text.
        val endings = listOf("a" to 1L, "é" to 2L, "ࠀ" to 3L, "😀" to 4L, "\u0001" to 6L, "\"" to 2L, "\uD800" to 3L)
        val body = multiByte(maxJsonBytes - 16)
        val bodyBytes = utf8(JsonPrimitive(body).toString())
        for ((ending, size) in endings) {
            val label = "ending ${ending.map { "U+%04X".format(it.code) }}"
            // ASCII fills what the body leaves, so the text is exactly the limit; one more makes it one byte over.
            val fill = (maxJsonBytes - bodyBytes - size).toInt()
            assertTrue(label, fill in 0..32)
            val exact = body + "a".repeat(fill) + ending
            assertEquals(label, maxJsonBytes, utf8(JsonPrimitive(exact).toString()))
            val written = try {
                jsonText(JsonPrimitive(exact))
            } catch (refusal: OpenUIException) {
                fail("$label: refused at exactly the limit: ${refusal.message}")
                return
            }
            assertEquals(label, JsonPrimitive(exact).toString(), written)
            val over = body + "a".repeat(fill + 1) + ending
            assertEquals(label, maxJsonBytes + 1, utf8(JsonPrimitive(over).toString()))
            try {
                jsonText(JsonPrimitive(over))
                fail("$label: accepted one byte over the limit")
            } catch (refusal: OpenUIException) {
                assertEquals(label, OpenUIException.Kind.LimitExceeded, refusal.kind)
                assertEquals(label, "host input byte limit", refusal.message)
            }
        }
    }
}
