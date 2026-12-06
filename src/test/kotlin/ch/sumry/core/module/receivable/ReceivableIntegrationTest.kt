package ch.sumry.core.module.receivable

import ch.sumry.core.module.insights.service.InsightsService
import ch.sumry.core.module.receivable.service.ReceivableService
import ch.sumry.core.module.statement.StatementService
import ch.sumry.core.support.DatabaseIntegrationTest
import ch.sumry.core.support.MoneyFixture
import ch.sumry.core.support.money
import ch.sumry.core.support.uuid
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.math.BigDecimal
import java.security.Principal
import java.time.LocalDate
import java.time.YearMonth
import java.util.*

class ReceivableIntegrationTest : DatabaseIntegrationTest() {

    @Autowired lateinit var statements: StatementService
    @Autowired lateinit var insights: InsightsService
    @Autowired lateinit var receivableService: ReceivableService

    private lateinit var me: MoneyFixture
    private lateinit var account: UUID

    private fun fixture(email: String): MoneyFixture {
        val id = createUser(email, "Password123456")
        return MoneyFixture(mockMvc, jdbc, id, login(email, "Password123456"))
    }

    private fun d(v: String) = BigDecimal(v).setScale(2)
    private fun principal(f: MoneyFixture) = Principal { f.userId.toString() }

    @BeforeEach
    fun setUp() {
        me = fixture("elyes@example.com")
        account = me.account(balance = "1000.00")
        me.category("Groceries")
        me.category("Eating out")
        me.category("Other income", "INCOME")
    }

    private fun repay(person: String, amount: String? = null, share: String? = null) =
        mapOf("repay" to mapOf("person" to person, "amount" to amount?.let { BigDecimal(it) }, "share" to share?.let { BigDecimal(it) }))

    // ------------------------------------------------------------- stats rule

    @Test
    fun `money others pay back stays out of budgets, search sums, forecast and the statement, but not the balance`() {
        me.call("POST", "/api/budgets", mapOf("maxAmount" to 300, "categoryLabel" to "Groceries"))
        val part = me.book("146.00", "Groceries", account, "Moto part for Levin", extra = repay("Levin"))
        me.book("50.00", "Groceries", account, "Migros")

        assertEquals(d("146.00"), part.money("reimbursable"))
        assertEquals(d("0.00"), part.money("ownAmount"))
        assertEquals("Levin", part.get("receivables")[0].get("person").asText())
        // The balance moved by the full amount.
        assertEquals(d("804.00"), me.balance(account))

        val progress = me.json(me.call("GET", "/api/budgets/progress"))[0]
        assertEquals(d("50.00"), progress.money("spentAmount"))

        val sums = me.json(me.call("GET", "/api/transactions/search?kind=EXPENSE")).get("sums")
        assertEquals(d("50.00"), sums.money("expense"))

        val forecast = insights.forecast(principal(me), LocalDate.now())
        assertEquals(d("50.00"), forecast.spentSoFar)

        val statement = statements.statement(principal(me), YearMonth.now())
        assertEquals(d("50.00"), statement.expense)
        assertEquals(listOf("Groceries"), statement.byCategory.map { it.label })
        assertEquals(d("50.00"), statement.byCategory[0].amount)
        assertEquals(listOf(d("50.00")), statement.largest.map { it.amount })
        assertEquals(d("50.00"), statement.budgets.single().spent)
        assertEquals(d("804.00"), statement.accounts.single().balance)

        val cashflow = me.json(me.call("GET", "/api/transactions/cashflow/$account"))
        assertEquals(d("50.00"), cashflow.money("expenses"))
    }

    @Test
    fun `a partial share leaves the rest as own spending`() {
        val doener = me.book("25.50", "Eating out", account, "Alaa Ismail", extra = repay("Mama", share = "0.5"))
        assertEquals(d("12.75"), doener.money("reimbursable"))
        assertEquals(d("12.75"), doener.money("ownAmount"))
        assertEquals(d("12.75"), me.json(me.call("GET", "/api/transactions/search")).get("sums").money("expense"))
    }

    // -------------------------------------------------------------- settling

    @Test
    fun `settling with an incoming transaction moves that money out of income, and undo brings it back`() {
        val doener = me.book("20.00", "Eating out", account, "Alaa Ismail", extra = repay("Mama"))
        val twint = me.book("20.00", "Other income", account, "TWINT VON TELEFON-NR. +41 79 123 45 67 BARGELLESI, CLAUDIA")
        val receivableId = doener.get("receivables")[0].uuid()

        val settled = me.json(me.call("POST", "/api/receivables/settle", mapOf(
            "transactionId" to twint.uuid(),
            "allocations" to listOf(mapOf("receivableId" to receivableId)),
        )))
        assertEquals("SETTLED", settled[0].get("status").asText())
        assertEquals(d("0.00"), settled[0].money("open"))

        val incoming = me.json(me.call("GET", "/api/transactions/search?kind=INCOME")).get("items")[0]
        assertEquals(d("20.00"), incoming.money("repayment"))
        assertEquals(d("0.00"), incoming.money("ownAmount"))
        assertEquals(d("0.00"), statements.statement(principal(me), YearMonth.now()).income)
        assertEquals(d("0.00"), statements.statement(principal(me), YearMonth.now()).expense)

        // The payer name was learnt as an alias of Mama.
        val people = me.json(me.call("GET", "/api/receivables/people"))
        assertEquals("Mama", people[0].get("person").asText())
        assertEquals("bargellesi claudia", people[0].get("aliases")[0].asText())

        // Nothing is open, so the overview shows nothing expected back.
        assertEquals(d("0.00"), me.json(me.call("GET", "/api/receivables")).money("totalOpen"))
        assertEquals(1, me.json(me.call("GET", "/api/receivables?status=settled")).get("items").size())

        // Undo.
        val settlementId = settled[0].get("settlements")[0].uuid()
        assertEquals(204, me.status(me.call("DELETE", "/api/receivables/settlements/$settlementId")))
        val again = me.json(me.call("GET", "/api/receivables"))
        assertEquals(d("20.00"), again.money("totalOpen"))
        assertEquals("Mama", again.get("people")[0].get("person").asText())
        assertEquals(d("20.00"), statements.statement(principal(me), YearMonth.now()).income)
    }

    @Test
    fun `settling outside Sumry can be partial and leaves income alone`() {
        val part = me.book("146.00", "Groceries", account, "Part", extra = repay("Levin"))
        val id = part.get("receivables")[0].uuid()
        val r = me.json(me.call("POST", "/api/receivables/settle", mapOf(
            "allocations" to listOf(mapOf("receivableId" to id, "amount" to 100)),
            "note" to "cash",
        )))[0]
        assertEquals(d("100.00"), r.money("settled"))
        assertEquals(d("46.00"), r.money("open"))
        assertEquals("OPEN", r.get("status").asText())
        assertTrue(r.get("settlements")[0].get("transactionId").isNull)
        // The expense stays fully reimbursable: whether it came back in cash or not, it was not own spending.
        assertEquals(d("0.00"), statements.statement(principal(me), YearMonth.now()).expense)
        assertEquals(d("46.00"), me.json(me.call("GET", "/api/receivables")).money("totalOpen"))
    }

    @Test
    fun `over-allocation is refused everywhere`() {
        val part = me.book("100.00", "Groceries", account, "Part", extra = repay("Levin", amount = "60"))
        val txId = part.uuid()
        val rId = part.get("receivables")[0].uuid()

        // A second claim beyond the remaining 40.
        assertEquals(409, me.status(me.call("POST", "/api/receivables", mapOf("transactionId" to txId, "person" to "Mama", "amount" to 41))))
        assertEquals(201, me.status(me.call("POST", "/api/receivables", mapOf("transactionId" to txId, "person" to "Mama", "amount" to 40))))
        assertEquals(409, me.status(me.call("POST", "/api/receivables", mapOf("transactionId" to txId, "person" to "Aziz"))))
        // Raising one claim beyond the expense.
        assertEquals(409, me.status(me.call("PUT", "/api/receivables/$rId", mapOf("amount" to 61))))
        // Booking with a repay larger than the expense.
        assertEquals(409, me.status(me.call("POST", "/api/transactions/", mapOf(
            "amount" to 10, "categoryLabel" to "Groceries", "date" to LocalDate.now().toString() + "T12:00:00",
            "userAccountId" to account.toString(), "repay" to mapOf("person" to "Levin", "amount" to 11),
        ))))
        assertEquals(d("900.00"), me.balance(account), "the refused booking must leave no trace")

        // Settling more than is open, or more than the incoming money has left.
        val twint = me.book("50.00", "Other income", account, "TWINT Levin")
        assertEquals(409, me.status(me.call("POST", "/api/receivables/settle", mapOf(
            "allocations" to listOf(mapOf("receivableId" to rId, "amount" to 61)),
        ))))
        assertEquals(409, me.status(me.call("POST", "/api/receivables/settle", mapOf(
            "transactionId" to twint.uuid(), "allocations" to listOf(mapOf("receivableId" to rId)),
        ))))
        assertEquals(200, me.status(me.call("POST", "/api/receivables/settle", mapOf(
            "transactionId" to twint.uuid(), "allocations" to listOf(mapOf("receivableId" to rId, "amount" to 50)),
        ))))

        // Editing the transactions below what is claimed or repaid.
        assertEquals(409, me.status(me.call("PUT", "/api/transactions/$txId", mapOf("amount" to 99))))
        assertEquals(409, me.status(me.call("PUT", "/api/transactions/$txId", mapOf("categoryLabel" to "Other income"))))
        assertEquals(409, me.status(me.call("PUT", "/api/transactions/${twint.uuid()}", mapOf("amount" to 49))))
        assertEquals(200, me.status(me.call("PUT", "/api/transactions/$txId", mapOf("amount" to 120))))
        assertEquals(d("20.00"), me.json(me.call("GET", "/api/transactions/search?kind=EXPENSE")).get("sums").money("expense"))
    }

    @Test
    fun `deleting transactions keeps receivables and settlements consistent`() {
        val part = me.book("30.00", "Groceries", account, "Part", extra = repay("Levin"))
        val twint = me.book("30.00", "Other income", account, "TWINT Levin")
        val rId = part.get("receivables")[0].uuid()
        me.call("POST", "/api/receivables/settle", mapOf("transactionId" to twint.uuid(), "allocations" to listOf(mapOf("receivableId" to rId))))

        // Deleting the incoming money reopens the receivable.
        assertEquals(204, me.status(me.call("DELETE", "/api/transactions/${twint.uuid()}")))
        assertEquals(d("30.00"), me.json(me.call("GET", "/api/receivables")).money("totalOpen"))

        // Deleting the expense removes its receivable.
        assertEquals(204, me.status(me.call("DELETE", "/api/transactions/${part.uuid()}")))
        assertEquals(0, count("SELECT count(*) FROM receivables"))
        assertEquals(d("1000.00"), me.balance(account))
    }

    @Test
    fun `deleting a receivable gives the incoming money back to income`() {
        val part = me.book("30.00", "Groceries", account, "Part", extra = repay("Levin"))
        val twint = me.book("30.00", "Other income", account, "TWINT Levin")
        val rId = part.get("receivables")[0].uuid()
        me.call("POST", "/api/receivables/settle", mapOf("transactionId" to twint.uuid(), "allocations" to listOf(mapOf("receivableId" to rId))))
        assertEquals(204, me.status(me.call("DELETE", "/api/receivables/$rId")))
        val s = statements.statement(principal(me), YearMonth.now())
        assertEquals(d("30.00"), s.income)
        assertEquals(d("30.00"), s.expense)
        assertEquals(0, count("SELECT count(*) FROM receivable_settlements"))
    }

    @Test
    fun `person names merge case-insensitively and keep the first spelling`() {
        me.book("10.00", "Groceries", account, "a", extra = repay("Levin"))
        me.book("15.00", "Groceries", account, "b", extra = repay("  levin "))
        val list = me.json(me.call("GET", "/api/receivables"))
        assertEquals(1, list.get("people").size())
        assertEquals("Levin", list.get("people")[0].get("person").asText())
        assertEquals(d("25.00"), list.get("people")[0].money("open"))
        assertEquals(2, list.get("people")[0].get("count").asInt())
        assertEquals(setOf("Levin"), list.get("items").map { it.get("person").asText() }.toSet())
    }

    // ------------------------------------------------- settling with a deposit

    private fun settleInto(vararg allocations: Pair<UUID, String?>, into: UUID, extra: Map<String, Any?> = emptyMap(), top: Map<String, Any?> = emptyMap()) =
        me.call("POST", "/api/receivables/settle", mapOf(
            "allocations" to allocations.map { (id, amount) -> mapOf("receivableId" to id, "amount" to amount?.let { BigDecimal(it) }) },
            "deposit" to mapOf("accountId" to into) + extra,
        ) + top)

    private fun incomeRows() = me.json(me.call("GET", "/api/transactions/search?kind=INCOME")).get("items")

    @Test
    fun `mark paid into an account books the money as non-income and raises the balance`() {
        me.category("Rückzahlung", "INCOME")
        val part = me.book("146.00", "Groceries", account, "Moto part", extra = repay("Levin"))
        assertEquals(d("854.00"), me.balance(account))
        val rId = part.get("receivables")[0].uuid()

        val result = settleInto(rId to null, into = account)
        assertEquals(200, me.status(result))
        val r = me.json(result)[0]
        assertEquals("SETTLED", r.get("status").asText())
        val s = r.get("settlements")[0]
        assertTrue(s.get("booked").asBoolean())
        assertEquals("Rückzahlung", s.get("categoryLabel").asText())
        assertEquals("PostFinance", s.get("accountName").asText())
        assertEquals(LocalDate.now(java.time.ZoneId.of("Europe/Zurich")).toString(), s.get("date").asText())

        // Balance back to where it was before the expense: the money is in the account again.
        assertEquals(d("1000.00"), me.balance(account))
        val income = incomeRows()
        assertEquals(1, income.size())
        assertEquals(s.uuid("transactionId"), income[0].uuid())
        assertEquals(d("146.00"), income[0].money("amount"))
        assertEquals(d("146.00"), income[0].money("repayment"))
        assertEquals(d("0.00"), income[0].money("ownAmount"))
        assertEquals("Levin - Moto part", income[0].get("description").asText())
        assertEquals("Rückzahlung", income[0].get("categoryLabel").asText())
        // Neither income nor spending in the statistics.
        val statement = statements.statement(principal(me), YearMonth.now())
        assertEquals(d("0.00"), statement.income)
        assertEquals(d("0.00"), statement.expense)
        assertEquals(d("0.00"), me.json(me.call("GET", "/api/receivables")).money("totalOpen"))
        // No alias is learnt from our own booking note.
        assertTrue(me.json(me.call("GET", "/api/receivables/people"))[0].get("aliases").isEmpty)
    }

    @Test
    fun `a partial deposit books only that amount and leaves the rest open`() {
        me.category("Rückzahlung", "INCOME")
        val rId = me.book("146.00", "Groceries", account, "Part", extra = repay("Levin")).get("receivables")[0].uuid()
        val r = me.json(settleInto(rId to "100", into = account, extra = mapOf("date" to "2026-11-30", "description" to "TWINT Levin")))[0]
        assertEquals(d("46.00"), r.money("open"))
        assertEquals("OPEN", r.get("status").asText())
        assertEquals("2026-11-30", r.get("settlements")[0].get("date").asText())
        assertEquals(d("954.00"), me.balance(account))
        val income = incomeRows()[0]
        assertEquals(d("100.00"), income.money("amount"))
        assertEquals(d("0.00"), income.money("ownAmount"))
        assertEquals("TWINT Levin", income.get("description").asText())
        assertTrue(income.get("date").asText().startsWith("2026-11-30"), income.get("date").asText())
    }

    @Test
    fun `all paid books one income for several receivables`() {
        me.category("Rückzahlung", "INCOME")
        val a = me.book("20.00", "Groceries", account, "a", extra = repay("Mama")).get("receivables")[0].uuid()
        val b = me.book("30.00", "Groceries", account, "b", extra = repay("Mama")).get("receivables")[0].uuid()
        val settled = me.json(settleInto(a to null, b to null, into = account))
        assertEquals(2, settled.size())
        val income = incomeRows()
        assertEquals(1, income.size())
        assertEquals(d("50.00"), income[0].money("amount"))
        assertEquals(d("0.00"), income[0].money("ownAmount"))
        assertEquals("Repayment from Mama", income[0].get("description").asText())
        assertEquals(d("1000.00"), me.balance(account))

        // Undoing one of the two takes only its part back out.
        val sA = settled.first { it.uuid() == a }.get("settlements")[0].uuid()
        assertEquals(204, me.status(me.call("DELETE", "/api/receivables/settlements/$sA")))
        val left = incomeRows()
        assertEquals(1, left.size())
        assertEquals(d("30.00"), left[0].money("amount"))
        assertEquals(d("30.00"), left[0].money("repayment"))
        assertEquals(d("980.00"), me.balance(account))
        assertEquals(d("20.00"), me.json(me.call("GET", "/api/receivables")).money("totalOpen"))
    }

    @Test
    fun `undoing a booked settlement deletes the income and restores the balance`() {
        me.category("Rückzahlung", "INCOME")
        val rId = me.book("146.00", "Groceries", account, "Part", extra = repay("Levin")).get("receivables")[0].uuid()
        val s = me.json(settleInto(rId to null, into = account))[0].get("settlements")[0]
        assertEquals(d("1000.00"), me.balance(account))

        assertEquals(204, me.status(me.call("DELETE", "/api/receivables/settlements/${s.uuid()}")))
        assertEquals(0, incomeRows().size())
        assertEquals(0, count("SELECT count(*) FROM transactions WHERE id = '${s.uuid("transactionId")}'"))
        assertEquals(d("854.00"), me.balance(account))
        assertEquals(d("146.00"), me.json(me.call("GET", "/api/receivables")).money("totalOpen"))
    }

    @Test
    fun `deleting the booked income directly reopens the receivable`() {
        me.category("Rückzahlung", "INCOME")
        val rId = me.book("146.00", "Groceries", account, "Part", extra = repay("Levin")).get("receivables")[0].uuid()
        val txId = me.json(settleInto(rId to null, into = account))[0].get("settlements")[0].uuid("transactionId")
        assertEquals(204, me.status(me.call("DELETE", "/api/transactions/$txId")))
        assertEquals(d("854.00"), me.balance(account))
        assertEquals(d("146.00"), me.json(me.call("GET", "/api/receivables")).money("totalOpen"))
        assertEquals(0, count("SELECT count(*) FROM receivable_settlements"))
    }

    @Test
    fun `without a deposit nothing is booked, as before`() {
        val rId = me.book("146.00", "Groceries", account, "Part", extra = repay("Levin")).get("receivables")[0].uuid()
        val r = me.json(me.call("POST", "/api/receivables/settle", mapOf("allocations" to listOf(mapOf("receivableId" to rId)))))[0]
        assertEquals("SETTLED", r.get("status").asText())
        assertFalse(r.get("settlements")[0].get("booked").asBoolean())
        assertEquals(0, incomeRows().size())
        assertEquals(d("854.00"), me.balance(account))
    }

    @Test
    fun `the deposit category defaults to the last repayment's, then a repayment-like one, else asks`() {
        val r1 = me.book("10.00", "Groceries", account, "a", extra = repay("Levin")).get("receivables")[0].uuid()
        val r2 = me.book("10.00", "Groceries", account, "b", extra = repay("Levin")).get("receivables")[0].uuid()
        val r3 = me.book("10.00", "Groceries", account, "c", extra = repay("Levin")).get("receivables")[0].uuid()
        val before = me.balance(account)

        // Only "Other income" exists: no default, the client must ask.
        val refused = settleInto(r1 to null, into = account)
        assertEquals(400, me.status(refused))
        assertTrue(me.json(refused).toString().contains("category", ignoreCase = true))
        assertEquals(before, me.balance(account), "a refused settle must book nothing")
        assertEquals(0, incomeRows().size())

        // An expense category is refused, an unknown one is 404.
        assertEquals(400, me.status(settleInto(r1 to null, into = account, extra = mapOf("categoryLabel" to "Groceries"))))
        assertEquals(404, me.status(settleInto(r1 to null, into = account, extra = mapOf("categoryLabel" to "Nope"))))

        // A repayment-like income category is found by name; "Rückzahlung" beats "Familie".
        me.category("Familie", "INCOME")
        me.category("Rückzahlung Freunde", "INCOME")
        assertEquals("Rückzahlung Freunde", me.json(settleInto(r1 to null, into = account))[0].get("settlements")[0].get("categoryLabel").asText())

        // After an explicit pick, that pick is the default.
        assertEquals("Other income", me.json(settleInto(r2 to null, into = account, extra = mapOf("categoryLabel" to "Other income")))[0]
            .get("settlements")[0].get("categoryLabel").asText())
        assertEquals("Other income", me.json(settleInto(r3 to null, into = account))[0].get("settlements")[0].get("categoryLabel").asText())
        assertEquals(before + d("30.00"), me.balance(account))
    }

    @Test
    fun `a deposit is refused with a transaction id, in another currency, or for too much`() {
        me.category("Rückzahlung", "INCOME")
        val rId = me.book("50.00", "Groceries", account, "Part", extra = repay("Levin")).get("receivables")[0].uuid()
        val twint = me.book("50.00", "Rückzahlung", account, "TWINT Levin")
        val before = me.balance(account)

        assertEquals(400, me.status(settleInto(rId to null, into = account, top = mapOf("transactionId" to twint.uuid()))))
        val euro = me.account(name = "Revolut EUR", balance = "0.00", currency = "EUR")
        assertEquals(400, me.status(settleInto(rId to null, into = euro)))
        assertEquals(409, me.status(settleInto(rId to "50.01", into = account)))
        val bob = fixture("bob@example.com")
        assertEquals(403, me.status(settleInto(rId to null, into = bob.account())))

        assertEquals(before, me.balance(account))
        assertEquals(d("0.00"), me.balance(euro))
        assertEquals(1, incomeRows().size())
        assertEquals(0, count("SELECT count(*) FROM receivable_settlements"))
        assertEquals(d("50.00"), me.json(me.call("GET", "/api/receivables")).money("totalOpen"))
    }

    // ------------------------------------------------------------ suggestions

    @Test
    fun `suggestions find an exact match, a person's sum, and rate named payers high`() {
        val yesterday = LocalDate.now().minusDays(1)
        me.book("17.50", "Eating out", account, "Alaa Ismail", date = yesterday.minusDays(5), extra = repay("Mama"))
        me.book("20.00", "Groceries", account, "Part 1", date = yesterday.minusDays(4), extra = repay("Levin"))
        me.book("30.00", "Groceries", account, "Part 2", date = yesterday.minusDays(3), extra = repay("Levin"))
        val exact = me.book("17.50", "Other income", account, "TWINT VON TELEFON-NR. +41 79 000 00 00 SOMEONE", date = yesterday)
        val sum = me.book("50.00", "Other income", account, "TWINT von Levin Muster", date = yesterday)
        me.book("999.00", "Other income", account, "Salary", date = yesterday)

        val suggestions = me.json(me.call("GET", "/api/receivables/suggestions?days=45"))
        assertEquals(2, suggestions.size())
        val byTx = suggestions.associateBy { it.uuid("transactionId") }

        val single = byTx[exact.uuid()]!!
        assertEquals("Mama", single.get("person").asText())
        assertEquals("medium", single.get("confidence").asText())
        assertEquals(d("17.50"), single.money("total"))
        assertTrue(single.get("label").asText().startsWith("Repayment for Alaa Ismail "), single.get("label").asText())

        val levin = byTx[sum.uuid()]!!
        assertEquals("Levin", levin.get("person").asText())
        assertEquals("high", levin.get("confidence").asText())
        assertEquals(2, levin.get("receivableIds").size())
        assertEquals(d("50.00"), levin.money("total"))
    }

    @Test
    fun `a subset of up to three of one person's receivables matches, and an alias makes it high`() {
        me.book("10.00", "Groceries", account, "a", date = LocalDate.now().minusDays(3), extra = repay("Mama"))
        me.book("7.00", "Groceries", account, "b", date = LocalDate.now().minusDays(3), extra = repay("Mama"))
        me.book("4.00", "Groceries", account, "c", date = LocalDate.now().minusDays(3), extra = repay("Mama"))
        me.book("100.00", "Groceries", account, "d", date = LocalDate.now().minusDays(3), extra = repay("Mama"))
        assertEquals(200, me.status(me.call("PUT", "/api/receivables/people/mama", mapOf("aliases" to listOf("Bargellesi, Claudia")))))
        val twint = me.book("21.00", "Other income", account, "TWINT VON TELEFON-NR. +41 79 123 45 67 BARGELLESI, CLAUDIA")

        val s = me.json(me.call("GET", "/api/receivables/suggestions"))[0]
        assertEquals(twint.uuid(), s.uuid("transactionId"))
        assertEquals(3, s.get("receivableIds").size())
        assertEquals("high", s.get("confidence").asText())

        // The import's per-row question, with receivables another row already took.
        val taken = s.get("receivableIds").map { UUID.fromString(it.asText()) }.toSet()
        assertNotNull(receivableService.suggestionsForIncoming(me.userId, BigDecimal("21.00"), LocalDate.now(), "x"))
        assertNull(receivableService.suggestionsForIncoming(me.userId, BigDecimal("21.00"), LocalDate.now(), "x", taken = taken))
    }

    // ------------------------------------------------------------------ rules

    @Test
    fun `receivable rules apply on booking unless switched off`() {
        val rule = me.json(me.call("POST", "/api/receivables/rules", mapOf(
            "pattern" to "ALAA ISMAIL", "matchType" to "CONTAINS", "person" to "Mama", "share" to 0.5,
        )))
        assertEquals("Mama", rule.get("person").asText())

        val booked = me.book("21.00", "Eating out", account, "Alaa Ismail Zürich")
        assertEquals(d("10.50"), booked.money("reimbursable"))
        assertEquals("Mama", booked.get("receivables")[0].get("person").asText())

        val skipped = me.book("21.00", "Eating out", account, "Alaa Ismail Zürich", extra = mapOf("applyRepayRules" to false))
        assertEquals(d("0.00"), skipped.money("reimbursable"))

        val explicit = me.book("21.00", "Eating out", account, "Alaa Ismail Zürich", extra = repay("Levin", amount = "5"))
        assertEquals(d("5.00"), explicit.money("reimbursable"))
        assertEquals("Levin", explicit.get("receivables")[0].get("person").asText())

        val test = me.json(me.call("GET", "/api/receivables/rules/test?description=alaa ismail st gallen"))
        assertEquals("Mama", test.get("person").asText())
        assertTrue(me.json(me.call("GET", "/api/receivables/rules/test?description=migros")).get("rule").isNull)

        assertEquals(1, me.json(me.call("GET", "/api/receivables/rules"))[0].get("hits").asInt())
        val match = receivableService.repayFor(me.userId, "ALAA ISMAIL", BigDecimal("25.50"))!!
        assertEquals(d("12.75"), match.amount)
        assertEquals(rule.uuid(), match.ruleId)

        assertEquals(400, me.status(me.call("POST", "/api/receivables/rules", mapOf("pattern" to "x", "person" to "Mama", "share" to 1.5))))
    }

    // ------------------------------------------------------------- isolation

    @Test
    fun `another user can neither see nor touch my receivables`() {
        val part = me.book("146.00", "Groceries", account, "Part", extra = repay("Levin"))
        val myIncome = me.book("10.00", "Other income", account, "TWINT")
        val rId = part.get("receivables")[0].uuid()
        val settlement = me.json(me.call("POST", "/api/receivables/settle", mapOf(
            "allocations" to listOf(mapOf("receivableId" to rId, "amount" to 1)),
        )))[0].get("settlements")[0].uuid()
        val myRule = me.json(me.call("POST", "/api/receivables/rules", mapOf("pattern" to "coop", "person" to "Mama"))).uuid()

        val bob = fixture("bob@example.com")
        val bobAccount = bob.account()
        bob.category("Other income", "INCOME")
        bob.category("Groceries")
        val bobIncome = bob.book("146.00", "Other income", bobAccount, "TWINT")

        val list = bob.json(bob.call("GET", "/api/receivables?status=all"))
        assertEquals(0, list.get("items").size())
        assertEquals(d("0.00"), list.money("totalOpen"))
        assertEquals(0, bob.json(bob.call("GET", "/api/receivables/rules")).size())
        assertEquals(0, bob.json(bob.call("GET", "/api/receivables/suggestions")).size())

        assertEquals(403, bob.status(bob.call("POST", "/api/receivables", mapOf("transactionId" to part.uuid(), "person" to "Bob"))))
        assertEquals(403, bob.status(bob.call("PUT", "/api/receivables/$rId", mapOf("amount" to 1))))
        assertEquals(403, bob.status(bob.call("DELETE", "/api/receivables/$rId")))
        assertEquals(403, bob.status(bob.call("POST", "/api/receivables/settle", mapOf(
            "transactionId" to bobIncome.uuid(), "allocations" to listOf(mapOf("receivableId" to rId)),
        ))))
        assertEquals(403, bob.status(bob.call("DELETE", "/api/receivables/settlements/$settlement")))
        assertEquals(403, bob.status(bob.call("PUT", "/api/receivables/rules/$myRule", mapOf("person" to "Bob"))))
        assertEquals(403, bob.status(bob.call("DELETE", "/api/receivables/rules/$myRule")))

        // And I can't settle with Bob's money either.
        assertEquals(403, me.status(me.call("POST", "/api/receivables/settle", mapOf(
            "transactionId" to bobIncome.uuid(), "allocations" to listOf(mapOf("receivableId" to rId)),
        ))))

        // Nothing changed.
        val mine = me.json(me.call("GET", "/api/receivables")).get("items")[0]
        assertEquals(d("146.00"), mine.money("amount"))
        assertEquals(d("145.00"), mine.money("open"))
        assertEquals(1, count("SELECT count(*) FROM receivable_rules"))
        assertEquals(d("0.00"), BigDecimal(myIncome.get("repayment").asText()).setScale(2))
        assertEquals(0, count("SELECT count(*) FROM transactions WHERE repayment > 0"))
    }
}
