package ch.sumry.core.module.budget

import ch.sumry.core.support.DatabaseIntegrationTest
import ch.sumry.core.support.MoneyFixture
import ch.sumry.core.support.money
import ch.sumry.core.support.uuid
import ch.sumry.core.types.BudgetType
import com.fasterxml.jackson.databind.JsonNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.math.BigDecimal
import java.sql.Date
import java.sql.Timestamp
import java.time.LocalDate
import java.time.YearMonth
import java.util.*

class BudgetRolloverIntegrationTest : DatabaseIntegrationTest() {

    private lateinit var me: MoneyFixture
    private lateinit var account: UUID
    private val month = YearMonth.now()

    private fun d(v: String) = BigDecimal(v).setScale(2)
    private fun start(monthsBack: Long): LocalDate = month.minusMonths(monthsBack).atDay(1)

    @BeforeEach
    fun setUp() {
        val id = createUser("elyes@example.com", "Password123456")
        me = MoneyFixture(mockMvc, jdbc, id, login("elyes@example.com", "Password123456"))
        account = me.account(balance = "5000.00")
        me.category("Clothes")
    }

    /** A monthly Clothes budget that looks as if it was created [createdMonthsBack] months ago. */
    private fun budget(limit: Int, rollover: Boolean, createdMonthsBack: Long = 0): UUID {
        val created = me.json(me.call("POST", "/api/budgets", mapOf("maxAmount" to limit, "categoryLabel" to "Clothes", "rollover" to rollover)))
        val id = created.uuid()
        jdbc.update("UPDATE user_budgets SET created_at = ? WHERE id = ?", Timestamp.valueOf(start(createdMonthsBack).atStartOfDay()), id)
        return id
    }

    private fun since(budget: UUID, date: LocalDate) =
        jdbc.update("UPDATE user_budgets SET rollover_since = ? WHERE id = ?", Date.valueOf(date), budget)

    private fun history(budget: UUID, vararg rows: Pair<LocalDate, Int>) {
        jdbc.update("DELETE FROM budget_limits WHERE budget_id = ?", budget)
        rows.forEach { (from, amount) ->
            jdbc.update("INSERT INTO budget_limits (id, budget_id, amount, valid_from) VALUES (?, ?, ?, ?)", UUID.randomUUID(), budget, amount, Date.valueOf(from))
        }
    }

    private fun spend(amount: String, monthsBack: Long) =
        me.book(amount, "Clothes", account, "Shop", date = month.minusMonths(monthsBack).atDay(10))

    private fun progress(): JsonNode = me.json(me.call("GET", "/api/budgets/progress"))[0]

    @Test
    fun `carry starts in the period rollover was switched on, not at creation`() {
        val b = budget(100, rollover = true, createdMonthsBack = 3)
        since(b, start(1).plusDays(14))
        spend("30.00", 1)
        // Months 3 and 2 were untouched; before the fix they carried +200 more.
        val p = progress()
        assertEquals(d("70.00"), p.money("carry"))
        assertEquals(d("170.00"), p.money("effectiveLimit"))
    }

    @Test
    fun `switching rollover on later starts it today, with no carry from the past`() {
        val b = budget(100, rollover = false, createdMonthsBack = 4)
        val updated = me.json(me.call("PUT", "/api/budgets/$b", mapOf("rollover" to true)))
        assertEquals(LocalDate.now().toString(), updated.get("rolloverSince").asText())
        assertEquals(d("0.00"), progress().money("carry"))

        me.call("PUT", "/api/budgets/$b", mapOf("rollover" to false))
        assertEquals(0, count("SELECT count(*) FROM user_budgets WHERE rollover_since IS NOT NULL"))
    }

    @Test
    fun `past periods use the limit they had`() {
        val b = budget(100, rollover = true, createdMonthsBack = 2)
        since(b, start(2))
        history(b, start(2) to 100, start(1) to 200, LocalDate.now() to 300)
        jdbc.update("UPDATE user_budgets SET max_amount = 300 WHERE id = ?", b)
        spend("50.00", 2)  // 100 - 50 = +50
        spend("150.00", 1) // 200 - 150 = +50
        val p = progress()
        assertEquals(d("100.00"), p.money("carry"))
        assertEquals(d("300.00"), p.money("limitAmount"))
        assertEquals(d("400.00"), p.money("effectiveLimit"))
    }

    @Test
    fun `changing the limit records history and leaves past periods alone`() {
        val b = budget(100, rollover = true, createdMonthsBack = 1)
        since(b, start(1))
        jdbc.update("DELETE FROM budget_limits WHERE budget_id = ?", b) // a budget from before the history
        spend("40.00", 1)
        me.call("PUT", "/api/budgets/$b", mapOf("limitAmount" to 500))
        val p = progress()
        // Last month still counts with its 100: 60 left over, not 460.
        assertEquals(d("60.00"), p.money("carry"))
        assertEquals(d("560.00"), p.money("effectiveLimit"))
        assertEquals(2, count("SELECT count(*) FROM budget_limits WHERE budget_id = ?", b))
    }

    @Test
    fun `overspend carry is capped at minus one limit`() {
        val b = budget(100, rollover = true, createdMonthsBack = 2)
        since(b, start(2))
        spend("350.00", 2) // -250, capped at -100
        spend("0.01", 1)   // +99.99 on top of -100
        assertEquals(d("-0.01"), progress().money("carry"))
    }

    @Test
    fun `positive carry is capped at plus one limit`() {
        val b = budget(100, rollover = true, createdMonthsBack = 3)
        since(b, start(3))
        // Three untouched months would carry 300; the cap keeps it at one period's limit.
        assertEquals(d("100.00"), progress().money("carry"))
    }

    @Test
    fun `percentage is the real share and overBy says how far past the limit`() {
        budget(100, rollover = false)
        me.book("143.00", "Clothes", account, "Jacket")
        val p = progress()
        assertEquals(143.0, p.get("percentage").asDouble())
        assertEquals(d("43.00"), p.money("overBy"))
        assertEquals(d("-43.00"), p.money("remaining"))
        assertEquals("over", p.get("pace").asText())
    }

    @Test
    fun `a period whose limit carry used up starts at 100 percent`() {
        val b = budget(100, rollover = true, createdMonthsBack = 1)
        since(b, start(1))
        spend("400.00", 1) // carry -100: nothing left this month
        me.book("20.00", "Clothes", account, "Socks")
        val p = progress()
        assertEquals(d("0.00"), p.money("effectiveLimit"))
        assertEquals(120.0, p.get("percentage").asDouble())
        assertEquals(d("20.00"), p.money("overBy"))
    }

    @Test
    fun `the migration starts existing rollovers at the current period`() {
        val sql = File("src/main/resources/db/migration/V15_1__budget_rollover.sql").readText()
        val update = Regex("(?s)UPDATE user_budgets.*?WHERE rollover;").find(sql)!!.value
        val category = UUID.fromString(jdbc.queryForObject("SELECT id::text FROM categories LIMIT 1", String::class.java))
        val cases = listOf(BudgetType.MONTHLY to 1, BudgetType.MONTHLY to 25, BudgetType.MONTHLY to 28, BudgetType.WEEKLY to 1, BudgetType.YEARLY to 1, BudgetType.DAILY to 1)
        val ids = cases.map { (type, day) ->
            val id = UUID.randomUUID()
            jdbc.update(
                "INSERT INTO user_budgets (id, max_amount, category_id, user_id, period, rollover, start_day) VALUES (?, 100, ?, ?, ?, true, ?)",
                id, category, me.userId, type.name, day,
            )
            id
        }
        val off = UUID.randomUUID()
        jdbc.update("INSERT INTO user_budgets (id, max_amount, category_id, user_id, rollover) VALUES (?, 100, ?, ?, false)", off, category, me.userId)
        jdbc.execute(update)
        val today = LocalDate.now()
        cases.zip(ids).forEach { (case, id) ->
            val expected = case.first.periodContaining(today, case.second).start
            val actual = jdbc.queryForObject("SELECT rollover_since FROM user_budgets WHERE id = ?", Date::class.java, id)!!.toLocalDate()
            assertEquals(expected, actual, "$case")
        }
        assertTrue(jdbc.queryForObject("SELECT rollover_since IS NULL FROM user_budgets WHERE id = ?", Boolean::class.java, off)!!)
    }
}
