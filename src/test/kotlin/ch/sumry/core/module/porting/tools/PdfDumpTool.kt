package ch.sumry.core.module.porting.tools

import ch.sumry.core.module.porting.PdfStatementParser
import ch.sumry.core.module.porting.StatementDiagnostics
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File

/** Dev tool, not a test: prints a real statement as redacted lines with word x-positions. */
@EnabledIfEnvironmentVariable(named = "SUMRY_DUMP_PDF", matches = ".+")
class PdfDumpTool {
    @Test
    fun dump() {
        val pdf = File(System.getenv("SUMRY_DUMP_PDF")).readBytes()
        val lines = PdfStatementParser.extractLines(pdf)
        val redacted = StatementDiagnostics.redact(lines.map { it.text })
        val out = StringBuilder()
        for ((i, l) in lines.withIndex()) {
            val r = redacted[i]
            val words = if (r.contains("[hidden]") || r != l.text) "(masked)" else l.words.joinToString(" ") { "${StatementDiagnostics.redactText(it.text)}@${it.x.toInt()}-${it.xEnd.toInt()}" }
            out.append("${l.no} p${l.page} y${l.y.toInt()} | $r\n    $words\n")
        }
        val parsed = PdfStatementParser.parseLines(lines)
        out.append("\n== warnings\n").append(parsed.warnings.filterNot { it.startsWith("Diagnostics") }.joinToString("\n") { StatementDiagnostics.redactText(it) })
        out.append("\n== opening ${parsed.openingBalance} closing ${parsed.closingBalance} rows ${parsed.rows.size}\n")
        for (r in parsed.rows) out.append("${r.line} ${r.date} ${r.bookingDate ?: ""} ${r.kind} ${r.amount} bal=${r.balanceAfter} | ${StatementDiagnostics.redactText(r.description)}\n")
        File(System.getenv("SUMRY_DUMP_OUT")).writeText(out.toString())
    }
}
