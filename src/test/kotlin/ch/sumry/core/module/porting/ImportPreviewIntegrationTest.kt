package ch.sumry.core.module.porting

import ch.sumry.core.module.porting.PfLayout.booking
import ch.sumry.core.module.porting.PfLayout.header
import ch.sumry.core.module.receivable.dto.ReceivableRuleCreateDTO
import ch.sumry.core.module.receivable.service.ReceivableService
import ch.sumry.core.module.rule.model.MatchType
import ch.sumry.core.support.DatabaseIntegrationTest
import ch.sumry.core.types.TransactionKind
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.math.BigDecimal
import java.security.Principal
import java.time.LocalDate
import java.util.*
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Preview against a real ledger: green/yellow/red rows, the balance check and the pasted bank balance. */
class ImportPreviewIntegrationTest : DatabaseIntegrationTest() {

    @Autowired lateinit var porting: PortingService
    @Autowired lateinit var receivables: ReceivableService

    private fun api(token: String, path: String, json: String): String = mockMvc.perform(
        post(path).header("Authorization", "Bearer $token").contentType(MediaType.APPLICATION_JSON).content(json),
    ).andExpect(status().is2xxSuccessful).andReturn().response.contentAsString

    private fun idOf(body: String) = Regex("\"id\"\\s*:\\s*\"([0-9a-f-]{36})\"").find(body)!!.groupValues[1]

    private fun statement(): ByteArray = SyntheticPdf().page {
        text(40f, 150f, "Kontoauszug 01.11.2026 - 30.11.2026")
        header(200f)
        text(PfLayout.DATE, 215f, "31.10.26"); text(PfLayout.TEXT, 215f, "Kontostand"); right(PfLayout.BALANCE, 215f, "500.00")
        var y = 232f
        y = booking(y, "03.11.26", listOf("APPLE PAY KAUF/DIENSTLEISTUNG VOM", "03.11.2026 KARTENNUMMER XXXX1111", "BEISPIEL BAECKEREI AG"), debit = "7.40", balance = "492.60")
        y = booking(y, "10.11.26", listOf("TWINT GELD EMPFANGEN VOM", "10.11.2026", "VON +41 79 000 00 00 MUSTER ANNA"), credit = "150.00", balance = "642.60")
        y = booking(y, "10.11.26", listOf("TWINT KAUF/DIENSTLEISTUNG", "VOM 10.11.2026", "BEISPIEL ELEKTRONIK"), debit = "149.00", balance = "493.60")
        y = booking(y, "23.11.26", listOf(
            "KAUF/ONLINE-SHOPPING VOM", "22.11.2026", "BETRAG IN KONTOWÄHRUNG", "33.30", "1.5% BEARBEITUNGSZUSCHLAG",
            "CHF 0.50", "KARTEN NR. XXXX1111", "PAYPAL *SHOPIFYINTE", "DUBLIN",
        ), debit = "33.80", balance = "459.80")
        y = booking(y, "27.11.26", listOf("TWINT KAUF/DIENSTLEISTUNG", "VOM 27.11.2026", "BLUE BEISPIEL"), debit = "15.00", balance = "444.80")
        text(PfLayout.DATE, y, "30.11.26"); text(PfLayout.TEXT, y, "Kontostand"); right(PfLayout.BALANCE, y, "444.80")
    }.bytes()

    @Test
    fun `preview sorts rows into logged, probable and new and commit fixes confirmed amounts`() {
        val userId = createUser("ledger@example.com", "password-123")
        val token = login("ledger@example.com", "password-123")
        api(token, "/api/category/", """{"label":"Food","categoryType":"EXPENSE"}""")
        api(token, "/api/category/", """{"label":"Shopping","categoryType":"EXPENSE"}""")
        api(token, "/api/category/", """{"label":"Family","categoryType":"INCOME"}""")
        val account = idOf(api(token, "/api/users/accounts", """{"accountName":"PostFinance","currentBalance":500,"currency":"CHF"}"""))
        fun log(amount: String, label: String, day: Int, desc: String) = idOf(api(token, "/api/transactions/",
            """{"amount":$amount,"description":"$desc","categoryLabel":"$label","date":"2026-11-${"%02d".format(day)}T12:00:00Z","userAccountId":"$account"}"""))
        log("7.40", "Food", 3, "Gipfeli")
        log("1.00", "Family", 10, "Mom TWINT 150 for NVMe")
        val shopify = log("33.75", "Shopping", 22, "Shopify")
        // Sumry now: 500 - 7.40 + 1 - 33.75 = 459.85; the bank today says 430.00.

        val principal = Principal { userId.toString() }
        val preview = porting.preview(
            ImportPreviewRequest(
                UUID.fromString(account), "auto", fileBase64 = Base64.getEncoder().encodeToString(statement()),
                fileName = "nov.pdf", currentBalance = BigDecimal("430.00"),
            ),
            principal,
        )
        val byAmount = preview.rows.associateBy { it.amount.toPlainString() }
        assertEquals("logged", byAmount["7.40"]!!.status)
        assertEquals("probable", byAmount["150.00"]!!.status)
        assertEquals("probable", byAmount["149.00"]!!.status)
        assertEquals(byAmount["150.00"]!!.group, byAmount["149.00"]!!.group)
        val fx = byAmount["33.80"]!!
        assertEquals("probable", fx.status)
        assertEquals(0, BigDecimal("0.05").compareTo(fx.diff))
        assertEquals("Shopify", fx.description)
        assertEquals(0, BigDecimal("0.50").compareTo(fx.fee))
        assertEquals("new", byAmount["15.00"]!!.status)
        assertEquals(ImportCountsDTO(logged = 1, probable = 3, new = 1, unread = 0), preview.counts)

        val balance = assertNotNull(preview.balance)
        assertEquals(true, balance.ok)
        assertEquals(0, BigDecimal("444.80").compareTo(balance.computedClosing))
        val current = assertNotNull(preview.current)
        assertEquals(0, BigDecimal("459.85").compareTo(current.sumryBalance))
        assertEquals(0, BigDecimal("-29.85").compareTo(current.gap))
        // New: -15.00; the Shopify fee: -0.05 -> -15.05 explained, -14.80 still unlogged.
        assertEquals(0, BigDecimal("-15.05").compareTo(current.newRowsNet))
        assertEquals(0, BigDecimal("-14.80").compareTo(current.unexplained))

        val commit = porting.commit(
            ImportCommitRequest(
                accountId = UUID.fromString(account),
                rows = listOf(ImportCommitRow(byAmount["15.00"]!!.line, LocalDate.of(2026, 11, 27), "Blue Beispiel", BigDecimal("15.00"), TransactionKind.EXPENSE, "Food", note = "test note")),
                adjust = listOf(ImportAdjust(UUID.fromString(shopify), BigDecimal("33.80"))),
            ),
            principal,
        )
        assertEquals(1, commit.booked)
        assertEquals(1, commit.adjusted)
        assertTrue(commit.skipped.isEmpty(), commit.skipped.toString())
        assertEquals("Blue Beispiel · test note", commit.transactions[0].description)
        assertEquals(0, BigDecimal("33.80").compareTo(jdbc.queryForObject("SELECT amount FROM transactions WHERE id = ?", BigDecimal::class.java, UUID.fromString(shopify))))
        // 459.85 - 0.05 - 15.00 = 444.80, the statement's closing balance.
        assertEquals(0, BigDecimal("444.80").compareTo(jdbc.queryForObject("SELECT current_balance FROM user_accounts WHERE id = ?", BigDecimal::class.java, UUID.fromString(account))))
    }

    private fun pdf(vararg rows: Triple<String, List<String>, Pair<String?, String?>>, opening: String, closing: String): String =
        Base64.getEncoder().encodeToString(SyntheticPdf().page {
            text(40f, 150f, "Kontoauszug 01.11.2026 - 30.11.2026")
            header(200f)
            text(PfLayout.DATE, 215f, "31.10.26"); text(PfLayout.TEXT, 215f, "Kontostand"); right(PfLayout.BALANCE, 215f, opening)
            var y = 232f
            var bal = BigDecimal(opening)
            for ((day, lines, amt) in rows) {
                bal = bal + (amt.first?.let { BigDecimal(it) } ?: BigDecimal.ZERO) - (amt.second?.let { BigDecimal(it) } ?: BigDecimal.ZERO)
                y = booking(y, day, lines, credit = amt.first, debit = amt.second, balance = bal.toPlainString())
            }
            text(PfLayout.DATE, y, "30.11.26"); text(PfLayout.TEXT, y, "Kontostand"); right(PfLayout.BALANCE, y, closing)
        }.bytes())

    @Test
    fun `import suggests repayments from rules, books them and settles them with a later incoming row`() {
        val userId = createUser("repay@example.com", "password-123")
        val token = login("repay@example.com", "password-123")
        api(token, "/api/category/", """{"label":"Shopping","categoryType":"EXPENSE"}""")
        api(token, "/api/category/", """{"label":"Family","categoryType":"INCOME"}""")
        val account = UUID.fromString(idOf(api(token, "/api/users/accounts", """{"accountName":"PostFinance","currentBalance":500,"currency":"CHF"}""")))
        receivables.createRule(userId, ReceivableRuleCreateDTO("ALAA ISMAIL", MatchType.CONTAINS, "Mama", BigDecimal("0.5")))
        val principal = Principal { userId.toString() }

        // 1. An expense the rule covers: the preview suggests Mama pays half, the commit books it.
        val first = porting.preview(ImportPreviewRequest(account, "auto", fileBase64 = pdf(
            Triple("17.11.26", listOf("TWINT KAUF/DIENSTLEISTUNG", "VOM 17.11.2026", "ALAA ISMAIL"), null to "47.00"),
            opening = "500.00", closing = "453.00"), fileName = "a.pdf"), principal)
        val row = first.rows.single()
        val repay = assertNotNull(row.repay)
        assertEquals("Mama", repay.person)
        assertEquals(0, BigDecimal("23.50").compareTo(repay.amount))
        val booked = porting.commit(ImportCommitRequest(account, listOf(ImportCommitRow(
            row.line, row.date, row.description, row.amount, row.kind, "Shopping", repay = RepayRequest("Mama", repay.amount),
        ))), principal)
        assertEquals(1, booked.booked, booked.skipped.toString())
        val open = receivables.list(userId, "open")
        assertEquals(1, open.items.size, "one receivable, not a second one from the rule")
        assertEquals(0, BigDecimal("23.50").compareTo(open.totalOpen))
        assertEquals(0, BigDecimal("23.50").compareTo(
            jdbc.queryForObject("SELECT own_base_amount FROM transactions WHERE id = ?", BigDecimal::class.java, booked.transactions[0].id)))

        // 2. Mama's TWINT: the preview offers to settle it, the commit does.
        val second = porting.preview(ImportPreviewRequest(account, "auto", fileBase64 = pdf(
            Triple("20.11.26", listOf("TWINT GELD EMPFANGEN VOM", "20.11.2026", "VON +41 79 000 00 00 MUSTER ANNA"), "23.50" to null),
            opening = "453.00", closing = "476.50"), fileName = "b.pdf"), principal)
        val incoming = second.rows.single()
        val settle = assertNotNull(incoming.settle)
        assertEquals(listOf(open.items[0].id), settle.receivableIds)
        val paid = porting.commit(ImportCommitRequest(account, listOf(ImportCommitRow(
            incoming.line, incoming.date, incoming.description, incoming.amount, incoming.kind, "Family",
            settle = SettleRequest(settle.receivableIds),
        ))), principal)
        assertEquals(1, paid.booked, paid.skipped.toString())
        assertTrue(paid.skipped.isEmpty(), paid.skipped.toString())
        assertEquals(0, BigDecimal.ZERO.compareTo(receivables.list(userId, "open").totalOpen))
        assertEquals(0, BigDecimal("476.50").compareTo(jdbc.queryForObject("SELECT current_balance FROM user_accounts WHERE id = ?", BigDecimal::class.java, account)))
    }
}
