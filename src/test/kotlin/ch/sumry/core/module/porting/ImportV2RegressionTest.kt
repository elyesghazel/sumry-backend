package ch.sumry.core.module.porting

import ch.sumry.core.module.porting.PfLayout.booking
import ch.sumry.core.module.porting.PfLayout.header
import ch.sumry.core.types.TransactionKind
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.*
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Regressions from the November 2026 PostFinance statement, rebuilt with invented data:
 * thousands printed with a gap instead of an apostrophe, rows that were dropped because of it,
 * foreign-currency card payments, and the matches a hand-kept ledger needs.
 */
class ImportV2RegressionTest {

    private val account = UUID.fromString("00000000-0000-0000-0000-000000000001")

    private fun read(pdf: ByteArray) = StatementReader.read(
        ImportPreviewRequest(account, "auto", fileBase64 = Base64.getEncoder().encodeToString(pdf), fileName = "auszug.pdf"),
    )

    /** PostFinance's "1 724.35": the thousands digit is its own word, a thin gap before the rest. */
    private fun SyntheticPdf.PageBuilder.gapped(pdf: SyntheticPdf, right: Float, y: Float, thousands: String, rest: String) {
        right(right, y, rest)
        text(right - pdf.width(rest) - 2.5f - pdf.width(thousands), y, thousands)
    }

    private fun statement(): ByteArray {
        val pdf = SyntheticPdf()
        return pdf.page {
            text(40f, 150f, "Kontoauszug 01.11.2026 - 30.11.2026")
            header(200f)
            text(PfLayout.DATE, 215f, "31.10.26")
            text(PfLayout.TEXT, 215f, "Kontostand")
            right(PfLayout.BALANCE, 215f, "475.09")
            var y = 232f
            // Salary over a thousand: the credit itself is gapped.
            text(PfLayout.DATE, y, "25.11.26"); text(PfLayout.TEXT, y, "GUTSCHRIFT")
            gapped(pdf, PfLayout.CREDIT, y, "1", "724.35"); text(PfLayout.VALUTA, y, "25.11.26")
            text(PfLayout.TEXT, y + 11f, "AUFTRAGGEBER: BEISPIEL AG")
            y += 28f
            // A booking whose balance is over a thousand: once the amount was lost (line 488).
            text(PfLayout.TEXT, y, "APPLE PAY"); right(PfLayout.DEBIT, y, "5.05"); text(PfLayout.VALUTA, y, "25.11.26")
            gapped(pdf, PfLayout.BALANCE, y, "2", "194.39")
            text(PfLayout.TEXT, y + 11f, "KAUF/DIENSTLEISTUNG VOM"); text(PfLayout.TEXT, y + 22f, "25.11.2026")
            text(PfLayout.TEXT, y + 33f, "KARTEN NR. XXXX1111"); text(PfLayout.TEXT, y + 44f, "MIGROS BEISPIEL")
            y += 60f
            // Foreign currency with a CHF-before-fee line split over two lines, Shopify behind PayPal.
            y = booking(y, "26.11.26", listOf(
                "KAUF/ONLINE-SHOPPING VOM", "25.11.2026", "BETRAG IN KONTOWÄHRUNG", "33.30", "1.5% BEARBEITUNGSZUSCHLAG",
                "CHF 0.50", "KARTEN NR. XXXX1111", "PAYPAL *SHOPIFYINTE", "DUBLIN",
            ), debit = "33.80")
            // USD with conversion: nine continuation lines, the merchant is the last but one.
            y = booking(y, null, listOf(
                "KAUF/ONLINE-SHOPPING VOM", "25.11.2026", "USD 21.62 ZUM KURS VON 0.8532", "BETRAG IN KONTOWÄHRUNG", "18.45",
                "1.5% BEARBEITUNGSZUSCHLAG", "CHF 0.28", "KARTEN NR. XXXX1111", "PAYPAL *FACEBOOK", "DUBLIN",
            ), debit = "18.73")
            // Amount on one line with the converted value on the same line.
            y = booking(y, null, listOf(
                "KAUF/ONLINE-SHOPPING VOM", "25.11.2026", "BETRAG IN KONTOWÄHRUNG 4.00", "1.5% BEARBEITUNGSZUSCHLAG",
                "CHF 0.06", "KARTEN NR. XXXX1111", "PAYPAL *FACEBOOK", "DUBLIN",
            ), debit = "4.06")
            // Another gapped balance (line 524): 2194.39 - 33.80 - 18.73 - 4.06 - 23.00 = 2114.80
            text(PfLayout.TEXT, y, "APPLE PAY"); right(PfLayout.DEBIT, y, "23.00"); text(PfLayout.VALUTA, y, "26.11.26")
            gapped(pdf, PfLayout.BALANCE, y, "2", "114.80")
            text(PfLayout.TEXT, y + 11f, "KAUF/DIENSTLEISTUNG VOM"); text(PfLayout.TEXT, y + 22f, "26.11.2026")
            text(PfLayout.TEXT, y + 33f, "KARTEN NR. XXXX1111"); text(PfLayout.TEXT, y + 44f, "MUNDO BEISPIEL")
            y += 60f
            // The next row's balance has to add up again (line 574).
            y = booking(y, "27.11.26", listOf("TWINT KAUF/DIENSTLEISTUNG", "VOM 27.11.2026", "POST ONLINE"), debit = "3.70", balance = null)
            text(PfLayout.DATE, y, "30.11.26"); text(PfLayout.TEXT, y, "Kontostand")
            gapped(pdf, PfLayout.BALANCE, y, "2", "111.10")
        }.bytes()
    }

    @Test
    fun `swiss thousands printed with a gap are read as one amount`() {
        val r = read(statement())
        val salary = r.rows.first { it.kind == TransactionKind.INCOME }
        assertEquals(0, BigDecimal("1724.35").compareTo(salary.amount), r.warnings.joinToString("\n"))
        assertEquals(0, BigDecimal("475.09").compareTo(r.openingBalance))
        assertEquals(0, BigDecimal("2111.10").compareTo(r.closingBalance))
    }

    @Test
    fun `rows with a balance over a thousand keep their amount and the balance adds up`() {
        val r = read(statement())
        assertTrue(r.unread.isEmpty(), r.unread.toString())
        assertTrue(r.warnings.none { "no credit or debit" in it || "does not add up" in it }, r.warnings.joinToString("\n"))
        assertTrue(r.rows.any { it.amount.compareTo(BigDecimal("5.05")) == 0 })
        assertTrue(r.rows.any { it.amount.compareTo(BigDecimal("23.00")) == 0 })
        assertEquals(7, r.rows.size)
        assertEquals(0, ImportMatcher.computedClosing(r.openingBalance, r.rows)!!.compareTo(r.closingBalance))
        assertTrue(r.rows.none { it.warning != null })
    }

    @Test
    fun `foreign currency rows name the merchant and carry original amount and fee`() {
        val r = read(statement())
        val shopify = r.rows.first { it.amount.compareTo(BigDecimal("33.80")) == 0 }
        assertEquals("Shopify", shopify.description)
        assertEquals(0, BigDecimal("33.30").compareTo(shopify.originalAmount))
        assertEquals("CHF", shopify.originalCurrency)
        assertEquals(0, BigDecimal("0.50").compareTo(shopify.fee))
        assertEquals(LocalDate.of(2026, 11, 25), shopify.date)

        val meta = r.rows.first { it.amount.compareTo(BigDecimal("18.73")) == 0 }
        assertEquals("Meta", meta.description)
        assertEquals(0, BigDecimal("21.62").compareTo(meta.originalAmount))
        assertEquals("USD", meta.originalCurrency)
        assertEquals(0, BigDecimal("0.28").compareTo(meta.fee))
        assertTrue("DUBLIN" in meta.rawDescription, meta.rawDescription)

        val small = r.rows.first { it.amount.compareTo(BigDecimal("4.06")) == 0 }
        assertEquals(0, BigDecimal("4.00").compareTo(small.originalAmount))
        assertEquals(0, BigDecimal("0.06").compareTo(small.fee))
        assertFalse(r.rows.any { "BETRAG IN" in it.description || "BEARBEITUNG" in it.description })
    }

    @Test
    fun `cleaned text of a foreign currency booking keeps the merchant`() {
        val raw = "KAUF/ONLINE-SHOPPING VOM 22.11.2026 BETRAG IN KONTOWÄHRUNG 33.30 1.5% BEARBEITUNGSZUSCHLAG CHF 0.50 KARTEN NR. XXXX1111 PAYPAL *SHOPIFYINTE DUBLIN"
        assertEquals("PAYPAL *SHOPIFYINTE DUBLIN", CsvParsers.cleanPostFinance(raw))
        assertEquals("AliExpress", CardText.merchant("KARTEN NR. XXXX1111 PAYPAL *ALIPAY EUR LUXEMBOURG"))
        assertNull(CardText.merchant("COOP-1234 METALLBAU ZUERICH"))
        assertEquals("DIGITEC GALAXUS ZÜRICH (CH)", CsvParsers.cleanPostFinance("TWINT KAUF/DIENSTLEISTUNG VOM 02.11.2026 DIGITEC GALAXUS ZÜRICH (CH)"))
    }

    @Test
    fun `a row that cannot be read is listed with its reason, not dropped`() {
        val pdf = SyntheticPdf().page {
            text(40f, 150f, "Kontoauszug 01.11.2026 - 30.11.2026")
            header(200f)
            text(PfLayout.DATE, 215f, "31.10.26"); text(PfLayout.TEXT, 215f, "Kontostand"); right(PfLayout.BALANCE, 215f, "100.00")
            // Figures only in the balance column: no credit, no debit.
            text(PfLayout.DATE, 232f, "02.11.26"); text(PfLayout.TEXT, 232f, "RÄTSELHAFTE BUCHUNG"); right(PfLayout.BALANCE, 232f, "90.00")
        }.bytes()
        val r = read(pdf)
        assertEquals(1, r.unread.size)
        assertEquals("figures but no credit or debit amount", r.unread[0].reason)
        assertTrue("RÄTSELHAFTE" in r.unread[0].text)
    }

    @Test
    fun `booking text digits are not glued into an amount`() {
        val w = listOf(
            PdfStatementParser.Word("NR.", 100f, 112f, 10f),
            PdfStatementParser.Word("1", 114f, 118f, 10f),
            PdfStatementParser.Word("234.00", 120f, 150f, 10f),
        )
        assertEquals(3, PdfStatementParser.mergeThousands(w, amountArea = 300f).size)
        assertEquals("1'234.00", PdfStatementParser.mergeThousands(w, amountArea = null)[1].text)
    }

    // ---------------------------------------------------------------- matching

    private fun row(line: Int, amount: String, kind: TransactionKind = TransactionKind.EXPENSE, day: Int = 22, fee: String? = null, desc: String = "Row $line") =
        ParsedRow(line, LocalDate.of(2026, 11, day), desc, desc, BigDecimal(amount), kind, null, null,
            fee = fee?.let { BigDecimal(it) }, originalAmount = fee?.let { BigDecimal(amount) - BigDecimal(it) })

    private fun entry(amount: String, kind: TransactionKind = TransactionKind.EXPENSE, day: Int = 22, label: String = "e$amount") =
        ImportMatcher.Entry(UUID.randomUUID(), LocalDate.of(2026, 11, day), BigDecimal(amount), kind, label)

    @Test
    fun `foreign currency fee tolerance makes a probable match`() {
        val e1 = entry("33.75", label = "Shopify")
        val e2 = entry("109.83", day = 23, label = "AliExpress")
        val m = ImportMatcher.match(listOf(row(1, "33.80", fee = "0.50"), row(2, "111.48", day = 23, fee = "1.65")), listOf(e1, e2))
        assertEquals(ImportMatcher.Kind.FX, m[0]!!.kind)
        assertEquals("probable", m[0]!!.kind.status)
        assertEquals(0, BigDecimal("0.05").compareTo(m[0]!!.diff))
        assertEquals(listOf(e2.id), m[1]!!.ids)
        assertTrue("1.65" in m[1]!!.reason!!, m[1]!!.reason)
    }

    @Test
    fun `without a fee a different amount is not matched`() {
        val m = ImportMatcher.match(listOf(row(1, "33.80")), listOf(entry("33.75")))
        assertNull(m[0])
    }

    @Test
    fun `several small ad charges match one summed entry`() {
        val rows = listOf(
            row(1, "1.56", day = 21, fee = "0.02", desc = "Meta"), row(2, "2.03", day = 21, fee = "0.03", desc = "Meta"),
            row(3, "3.57", day = 22, fee = "0.05", desc = "Meta"), row(4, "5.08", day = 22, fee = "0.08", desc = "Meta"),
            row(5, "9.90", day = 22, desc = "Coop"),
        )
        val ads = entry("12.54", day = 22, label = "ADs")
        val m = ImportMatcher.match(rows, listOf(ads))
        val group = (0..3).map { m[it]!! }
        assertTrue(group.all { it.kind == ImportMatcher.Kind.SUM && it.ids == listOf(ads.id) })
        assertEquals(1, group.map { it.group }.distinct().size)
        assertEquals(0, BigDecimal("-0.30").compareTo(group[0].diff))
        assertNull(m[4])
    }

    @Test
    fun `an exact sum of rows from different shops is not a match`() {
        val m = ImportMatcher.match(listOf(row(1, "10.00", desc = "Coop"), row(2, "15.00", desc = "Migros")), listOf(entry("25.00")))
        assertTrue(m.isEmpty())
    }

    @Test
    fun `an incoming and an outgoing row logged as their difference are netted`() {
        val rows = listOf(
            row(1, "150.00", TransactionKind.INCOME, day = 10, desc = "TWINT Mama"),
            row(2, "149.00", day = 10, desc = "Digitec"),
            row(3, "40.00", TransactionKind.INCOME, day = 11),
        )
        val net = entry("1.00", TransactionKind.INCOME, day = 10, label = "Mom TWINT 150 für NVMe")
        val m = ImportMatcher.match(rows, listOf(net))
        assertEquals(ImportMatcher.Kind.NETTED, m[0]!!.kind)
        assertEquals(ImportMatcher.Kind.NETTED, m[1]!!.kind)
        assertEquals(m[0]!!.group, m[1]!!.group)
        assertNull(m[2])
        assertNotNull(m[0]!!.reason)
    }

    @Test
    fun `exact matches stay logged`() {
        val m = ImportMatcher.match(listOf(row(1, "9.90")), listOf(entry("9.90", day = 21)))
        assertEquals("logged", m[0]!!.kind.status)
    }
}
