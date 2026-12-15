package ch.sumry.core.module.insights

import ch.sumry.core.support.DatabaseIntegrationTest
import ch.sumry.core.support.MoneyFixture
import ch.sumry.core.support.money
import com.fasterxml.jackson.databind.JsonNode
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.*

class SubscriptionsIntegrationTest : DatabaseIntegrationTest() {

    private lateinit var me: MoneyFixture
    private lateinit var account: UUID
    private val today: LocalDate = LocalDate.now()

    private fun fixture(email: String): MoneyFixture {
        val id = createUser(email, "Password123456")
        return MoneyFixture(mockMvc, jdbc, id, login(email, "Password123456"))
    }

    private fun d(v: String) = BigDecimal(v).setScale(2)

    @BeforeEach
    fun setUp() {
        me = fixture("elyes@example.com")
        account = me.account(balance = "5000.00")
        me.category("Eating out")
        me.category("Subscriptions")
        me.category("Housing")
        me.category("Salary", "INCOME")
    }

    private fun subscriptions(f: MoneyFixture = me): JsonNode {
        val result = f.call("GET", "/api/insights/subscriptions")
        assertEquals(200, f.status(result))
        return f.json(result)
    }

    private fun items(f: MoneyFixture = me): List<JsonNode> = subscriptions(f).get("subscriptions").toList()
    private fun item(key: String, f: MoneyFixture = me): JsonNode? = items(f).firstOrNull { it.get("key").asText() == key }

    /** Netflix every 30 days, [times] payments ending today. */
    private fun netflix(f: MoneyFixture = me, acc: UUID = account, times: Int = 4) {
        for (i in times - 1 downTo 0) f.book("15.90", "Subscriptions", acc, "Netflix ${i}/2026", date = today.minusDays(30L * i))
    }

    private fun plan(name: String, amount: String, frequency: String, category: String?, start: LocalDate = today.plusDays(5), extra: Map<String, Any?> = emptyMap()): JsonNode {
        val body = mutableMapOf<String, Any?>(
            "name" to name, "amount" to BigDecimal(amount), "startDate" to start.toString(),
            "frequency" to frequency, "categoryLabel" to category, "accountId" to account.toString(),
        )
        body.putAll(extra)
        val result = me.call("POST", "/api/planned", body)
        assertEquals(201, me.status(result), me.json(result).toString())
        return me.json(result)
    }

    // --------------------------------------------------------------- detection

    @Test
    fun `two different coffees a year apart are not a yearly subscription`() {
        me.book("3.65", "Eating out", account, "Avec", date = today.minusDays(430))
        me.book("1.95", "Eating out", account, "Avec", date = today.minusDays(77))

        assertNull(item("avec"))
    }

    @Test
    fun `two equal payments a year apart are a yearly subscription with low confidence`() {
        me.book("99.00", "Subscriptions", account, "Hostpoint domain", date = today.minusDays(430))
        me.book("97.00", "Subscriptions", account, "Hostpoint domain", date = today.minusDays(65))

        val s = item("hostpoint domain")!!
        assertEquals("YEARLY", s.get("interval").asText())
        assertEquals("LOW", s.get("confidence").asText())
        assertEquals("Only two payments - often a coincidence", s.get("reason").asText())
        assertEquals("DETECTED", s.get("source").asText())
    }

    @Test
    fun `a steady monthly payee is detected and keeps every existing field`() {
        netflix()

        val body = subscriptions()
        val s = body.get("subscriptions").single()
        // Fields the current web app and Expo app read.
        for (field in listOf(
            "name", "interval", "medianAmount", "monthlyEquivalent", "occurrences", "firstDate", "lastDate",
            "nextExpected", "active", "categoryLabel", "accountId", "accountName", "paidLast12Months", "planned",
        )) assertTrue(s.has(field), "missing $field")
        for (field in listOf("activeCount", "monthlyTotal", "yearlyTotal")) assertTrue(body.has(field), "missing $field")

        assertEquals("netflix", s.get("key").asText())
        assertEquals("MONTHLY", s.get("interval").asText())
        assertEquals("DETECTED", s.get("source").asText())
        assertEquals("DETECTED", s.get("status").asText())
        assertEquals("HIGH", s.get("confidence").asText())
        assertEquals(4, s.get("occurrences").asInt())
        assertEquals(d("15.90"), s.money("perMonth"))
        assertEquals(d("15.90"), s.money("amount"))
        assertFalse(s.get("planned").asBoolean())
        assertEquals(1, body.get("activeCount").asInt())
        assertEquals(d("15.90"), body.money("monthlyTotal"))
        // Next payment expected 30 days after today's.
        assertEquals(d("15.90"), body.money("next30Days"))
        assertEquals(today.plusDays(30).toString(), body.get("nextCharge").get("date").asText())
        assertEquals(0, body.get("dismissed").size())
    }

    @Test
    fun `three payments are medium confidence`() {
        netflix(times = 3)
        assertEquals("MEDIUM", item("netflix")!!.get("confidence").asText())
    }

    // --------------------------------------------------------------- dismissal

    @Test
    fun `dismissing a payee hides it, lists it for undo, and undo brings it back`() {
        netflix()

        val first = me.call("POST", "/api/insights/subscriptions/dismissed", mapOf("key" to "Netflix 12/2026"))
        assertEquals(201, me.status(first))
        assertEquals("netflix", me.json(first).get("key").asText())
        // Idempotent.
        assertEquals(200, me.status(me.call("POST", "/api/insights/subscriptions/dismissed", mapOf("key" to "netflix"))))

        val body = subscriptions()
        assertEquals(0, body.get("subscriptions").size())
        assertEquals(d("0.00"), body.money("monthlyTotal"))
        val dismissed = body.get("dismissed").single()
        assertEquals("netflix", dismissed.get("key").asText())
        assertTrue(dismissed.get("name").asText().startsWith("Netflix"))
        assertTrue(dismissed.has("dismissedAt"))

        assertEquals(204, me.status(me.call("DELETE", "/api/insights/subscriptions/dismissed?key=netflix")))
        assertNotNull(item("netflix"))
        assertEquals(0, subscriptions().get("dismissed").size())
        assertEquals(404, me.status(me.call("DELETE", "/api/insights/subscriptions/dismissed?key=netflix")))
    }

    @Test
    fun `a dismissed payee keeps the name the list showed`() {
        // Booked out of date order, as an import of older rows does.
        me.book("1.95", "Eating out", account, "avec", date = today.minusDays(65))
        me.book("1.95", "Eating out", account, "Avec", date = today.minusDays(430))
        val listed = item("avec")!!.get("name").asText()

        assertEquals(201, me.status(me.call("POST", "/api/insights/subscriptions/dismissed", mapOf("key" to "avec"))))
        assertEquals(listed, subscriptions().get("dismissed").single().get("name").asText())
    }

    @Test
    fun `dismissals are per user and cannot be undone by someone else`() {
        val bob = fixture("bob@example.com")
        val bobAccount = bob.account()
        bob.category("Subscriptions")
        netflix()
        netflix(bob, bobAccount)

        assertEquals(201, me.status(me.call("POST", "/api/insights/subscriptions/dismissed", mapOf("key" to "netflix"))))

        // Bob still sees his own, sees nothing of mine, and cannot undo mine.
        assertNotNull(item("netflix", bob))
        assertEquals(0, subscriptions(bob).get("dismissed").size())
        assertEquals(404, bob.status(bob.call("DELETE", "/api/insights/subscriptions/dismissed?key=netflix")))
        assertNull(item("netflix"))
        assertEquals(1, count("SELECT count(*) FROM subscription_dismissals WHERE user_id = ?", me.userId))
    }

    @Test
    fun `dismissal input is validated`() {
        assertEquals(400, me.status(me.call("POST", "/api/insights/subscriptions/dismissed", mapOf("key" to ""))))
        assertEquals(400, me.status(me.call("POST", "/api/insights/subscriptions/dismissed", mapOf("key" to "12 / 2026 !"))))
        assertEquals(400, me.status(me.call("POST", "/api/insights/subscriptions/dismissed", "{}")))
        assertEquals(400, me.status(me.call("POST", "/api/insights/subscriptions/dismissed", mapOf("key" to "x".repeat(201)))))
        assertEquals(400, me.status(me.call("DELETE", "/api/insights/subscriptions/dismissed")))
        assertEquals(0, count("SELECT count(*) FROM subscription_dismissals"))
    }

    @Test
    fun `dismissal needs a login`() {
        val result = mockMvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/insights/subscriptions/dismissed")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("""{"key":"netflix"}""")
        ).andReturn().response.status
        assertTrue(result == 401 || result == 403, "got $result")
    }

    // ------------------------------------------------------------------- plans

    @Test
    fun `subscription-like plans are listed, rent, savings, transfers and income are not`() {
        val savings = me.account(name = "Sparkonto", balance = "0.00")
        plan("Spotify", "12.90", "MONTHLY", "Subscriptions")
        plan("iCloud", "36.00", "YEARLY", "Subscriptions", start = today.plusDays(100))
        plan("Miete", "1200.00", "MONTHLY", "Housing")
        plan("Salary", "4000.00", "MONTHLY", "Salary")
        plan("To savings", "200.00", "MONTHLY", null, extra = mapOf("toAccountId" to savings.toString()))
        plan("Gym day pass", "10.00", "WEEKLY", "Subscriptions")

        val body = subscriptions()
        val list = body.get("subscriptions").toList()
        assertEquals(listOf("Spotify", "iCloud"), list.map { it.get("name").asText() })
        val spotify = list[0]
        assertEquals("PLANNED", spotify.get("source").asText())
        assertEquals("PLANNED", spotify.get("status").asText())
        assertEquals("spotify", spotify.get("key").asText())
        assertEquals(0, spotify.get("occurrences").asInt())
        assertTrue(spotify.get("planned").asBoolean())
        assertFalse(spotify.get("plannedId").isNull)
        assertEquals(d("12.90"), spotify.money("perMonth"))
        assertTrue(spotify.get("trialEnds").isNull)
        assertTrue(spotify.get("thenAmount").isNull)
        assertEquals(d("3.00"), list[1].money("perMonth"))

        assertEquals(d("15.90"), body.money("monthlyTotal"))
        // Spotify in 5 days falls inside the window, iCloud in 100 days does not.
        assertEquals(d("12.90"), body.money("next30Days"))
        val next = body.get("nextCharge")
        assertEquals("spotify", next.get("key").asText())
        assertEquals(today.plusDays(5).toString(), next.get("date").asText())
        assertEquals(d("12.90"), next.money("amount"))
    }

    @Test
    fun `a plan with the same name as a detected payee merges into one item`() {
        netflix()
        plan("Netflix", "17.90", "MONTHLY", "Subscriptions", start = today.plusDays(10))

        val list = items()
        assertEquals(1, list.size)
        val s = list.single()
        assertEquals("netflix", s.get("key").asText())
        assertEquals("PLANNED", s.get("source").asText())
        assertEquals("PLANNED", s.get("status").asText())
        assertEquals(4, s.get("occurrences").asInt())
        assertEquals(d("17.90"), s.money("amount"))
        assertEquals(today.minusDays(90).toString(), s.get("firstDate").asText())
        assertEquals(today.plusDays(10).toString(), s.get("nextExpected").asText())
        assertEquals("Planned, and seen 4 times", s.get("reason").asText())
    }

    @Test
    fun `a plan whose end date has passed is listed as ended`() {
        plan("Old magazine", "8.00", "MONTHLY", "Subscriptions", start = today.minusMonths(6),
            extra = mapOf("endDate" to today.minusDays(3).toString()))

        val s = item("old magazine")!!
        assertEquals("ENDED", s.get("status").asText())
        assertFalse(s.get("active").asBoolean())
        assertEquals(d("0.00"), subscriptions().money("monthlyTotal"))
    }
}
