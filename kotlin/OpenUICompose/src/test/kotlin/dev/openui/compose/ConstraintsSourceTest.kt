package dev.openui.compose

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Compose's `Constraints` pack four sizes into 64 bits, and a raw
 * `Constraints(...)` built from a computed width and height throws when the
 * pair doesn't fit ("Can't represent a width of ... and height of ..."):
 * #262 met it twice, a wide word and a wide Card floor beside a 262,142 px
 * bound. So every constraint the library builds goes through one helper that
 * fits ([fitConstraints], `Constraints.fitPrioritizingWidth`). This reads the
 * library's source and fails on any raw `Constraints(` call whose arguments
 * are not all constants (integer literals or `Constraints.Infinity`), so the
 * class can't come back unseen.
 */
class ConstraintsSourceTest {
    /** The library's sources: the JVM tests run in the module's folder. */
    private val sources = File("src/main/kotlin").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    @Test
    fun noRawConstraintsWithComputedSizesInTheLibrary() {
        assertTrue("found the library's sources in ${File("src/main/kotlin").absolutePath}", sources.any { it.name == "Flex.kt" })
        val raw = sources.flatMap { file -> rawConstraintsIn(file.readText()).map { "${file.name}:${it.first}: ${it.second}" } }
        assertTrue(
            "a raw Constraints(...) with computed sizes; build it with fitConstraints instead:\n" + raw.joinToString("\n"),
            raw.isEmpty(),
        )
    }

    @Test
    fun theCheckFindsARawConstructorAndAllowsConstantsAndTheHelper() {
        val found = rawConstraintsIn(
            """
            val a = Constraints(0, width, 0, innerHeight)
            val b = Constraints(0, 10, minHeight = 0, maxHeight = Constraints.Infinity)
            val c = Constraints.fitPrioritizingWidth(0, width, 0, height)
            val d = fitConstraints(0, width, 0, height)
            // Constraints(width, height) in a comment
            /* Constraints(w, h) in a block */
            val e = Constraints(
                minWidth = floor,
                maxWidth = floor,
            )
            """.trimIndent(),
        )
        assertEquals(listOf(1, 7), found.map { it.first })
    }

    /** Each raw `Constraints(` call in [source] with a non-constant argument: its line and the call. Comments are skipped. */
    private fun rawConstraintsIn(source: String): List<Pair<Int, String>> {
        val code = stripComments(source)
        val found = ArrayList<Pair<Int, String>>()
        Regex("""(?<![\w.])Constraints\s*\(""").findAll(code).forEach { match ->
            // The arguments, up to the matching parenthesis.
            var depth = 0
            var end = match.range.last
            while (end < code.length) {
                when (code[end]) {
                    '(' -> depth++
                    ')' -> if (--depth == 0) break
                }
                end++
            }
            val args = code.substring(match.range.last + 1, end.coerceAtMost(code.length))
            val constant = args.isBlank() || args.split(',').filter { it.isNotBlank() }.all {
                it.trim().matches(Regex("""(\w+\s*=\s*)?(-?\d+|Constraints\.Infinity)"""))
            }
            if (!constant) {
                val line = code.substring(0, match.range.first).count { it == '\n' } + 1
                found += line to code.substring(match.range.first, (end + 1).coerceAtMost(code.length)).replace(Regex("\\s+"), " ")
            }
        }
        return found
    }

    /** [source] with its comments blanked out, keeping its line breaks so line numbers stay. */
    private fun stripComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            when {
                source.startsWith("//", i) -> while (i < source.length && source[i] != '\n') i++
                source.startsWith("/*", i) -> {
                    val close = source.indexOf("*/", i + 2).let { if (it < 0) source.length else it + 2 }
                    source.substring(i, close).forEach { if (it == '\n') out.append('\n') }
                    i = close
                }
                source[i] == '"' -> {
                    // A string literal is kept as it is, without looking inside it for comments.
                    var close = i + 1
                    while (close < source.length && source[close] != '"') close += if (source[close] == '\\') 2 else 1
                    close = (close + 1).coerceAtMost(source.length)
                    out.append(source, i, close)
                    i = close
                }
                else -> out.append(source[i++])
            }
        }
        return out.toString()
    }
}
