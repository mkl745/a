package com.mobilenative.buildengine.core.process

import com.mobilenative.buildengine.core.model.Diagnostic
import com.mobilenative.buildengine.core.model.Severity

/** Parsers that turn raw tool output into structured compile errors for the UI. */
object DiagnosticParsers {
    // Kotlin 2.x: "e: file:///p/Main.kt:3:5 Unresolved reference 'foo'."
    private val kotlinUri = Regex("""^([ewi]): (?:file://)?(.+?):(\d+):(\d+) (.*)$""")
    // Kotlin (older) / javac style: "/p/Main.kt:3:5: error: msg"
    private val fileLineColSev = Regex("""^(.+?):(\d+):(?:(\d+):)? (error|warning|Error|Warning): (.*)$""")
    private val kotlinNoLoc = Regex("""^([ew]): (.*)$""")

    val kotlin = DiagnosticParser { line ->
        kotlinUri.matchEntire(line)?.let { m ->
            val (sev, file, l, c, msg) = m.destructured
            return@DiagnosticParser Diagnostic(sev.toSeverity(), msg, file, l.toInt(), c.toInt(), "kotlinc")
        }
        fileLineColSev.matchEntire(line)?.let { m ->
            val (file, l, c, sev, msg) = m.destructured
            return@DiagnosticParser Diagnostic(sev.toSeverity(), msg, file, l.toInt(), c.toIntOrNull(), "kotlinc")
        }
        kotlinNoLoc.matchEntire(line)?.let { m ->
            val (sev, msg) = m.destructured
            return@DiagnosticParser Diagnostic(sev.toSeverity(), msg, tool = "kotlinc")
        }
        if (line.startsWith("exception: ")) Diagnostic(Severity.ERROR, line, tool = "kotlinc") else null
    }

    // aapt2: "/p/res/values/strings.xml:3: error: msg" or "error: msg"
    private val aaptLoc = Regex("""^(.+?):(\d+)(?::(\d+))?: (error|warn|warning): (.*)$""", RegexOption.IGNORE_CASE)
    private val aaptNoLoc = Regex("""^(?:.*?: )?(error|warn|warning): (.*)$""", RegexOption.IGNORE_CASE)

    val aapt2 = DiagnosticParser { line ->
        aaptLoc.matchEntire(line)?.let { m ->
            val (file, l, c, sev, msg) = m.destructured
            return@DiagnosticParser Diagnostic(sev.toSeverity(), msg, file, l.toInt(), c.toIntOrNull(), "aapt2")
        }
        aaptNoLoc.matchEntire(line)?.let { m ->
            val (sev, msg) = m.destructured
            return@DiagnosticParser Diagnostic(sev.toSeverity(), msg, tool = "aapt2")
        }
        null
    }

    // javac: "/p/A.java:5: error: msg"
    val javac = DiagnosticParser { line ->
        fileLineColSev.matchEntire(line)?.let { m ->
            val (file, l, c, sev, msg) = m.destructured
            Diagnostic(sev.toSeverity(), msg, file, l.toInt(), c.toIntOrNull(), "javac")
        }
    }

    /** ECJ prints "1. ERROR in /p/A.java (at line 5)" followed by source + message lines. */
    class Ecj : DiagnosticParser {
        private val header = Regex("""^\d+\. (ERROR|WARNING) in (.+?) \(at line (\d+)\)$""")
        private var pending: Diagnostic? = null
        private var linesSinceHeader = 0

        override fun parse(line: String): Diagnostic? {
            header.matchEntire(line)?.let { m ->
                pending = Diagnostic(m.groupValues[1].toSeverity(), "", m.groupValues[2], m.groupValues[3].toInt(), null, "ecj")
                linesSinceHeader = 0
                return null
            }
            val p = pending ?: return null
            linesSinceHeader++
            // The message is the first line after the source excerpt and caret line.
            if (linesSinceHeader >= 3 && line.isNotBlank() && !line.startsWith("----")) {
                pending = null
                return p.copy(message = line.trim())
            }
            if (line.startsWith("----")) pending = null
            return null
        }
    }

    // D8/R8: "Error in /p/x.jar:a/B.class: msg", "Error: msg", "Warning: msg"
    private val d8 = Regex("""^(Error|Warning)(?: in (.+?))?: (.*)$""")
    val dexer = DiagnosticParser { line ->
        d8.matchEntire(line.trim())?.let { m ->
            Diagnostic(m.groupValues[1].toSeverity(), m.groupValues[3], m.groupValues[2].ifBlank { null }, tool = "d8")
        }
    }

    // Dart CFE: "lib/main.dart:3:5: Error: msg"
    private val dart = Regex("""^(.+?\.dart):(\d+):(\d+): (Error|Warning|Context): (.*)$""")
    val dartFrontend = DiagnosticParser { line ->
        dart.matchEntire(line)?.let { m ->
            val (file, l, c, sev, msg) = m.destructured
            if (sev == "Context") null else Diagnostic(sev.toSeverity(), msg, file, l.toInt(), c.toInt(), "dart")
        } ?: if (line.startsWith("Error: ")) Diagnostic(Severity.ERROR, line.removePrefix("Error: "), tool = "dart") else null
    }

    private fun String.toSeverity(): Severity = when (lowercase()) {
        "e", "error" -> Severity.ERROR
        "w", "warn", "warning" -> Severity.WARNING
        else -> Severity.INFO
    }
}
