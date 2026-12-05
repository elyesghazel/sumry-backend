package ch.sumry.core.support

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.time.LocalDate
import java.util.*

/** A user with an account and categories, and terse JSON calls as that user. */
class MoneyFixture(
    private val mockMvc: MockMvc,
    private val jdbc: JdbcTemplate,
    val userId: UUID,
    val token: String,
) {
    val mapper = jacksonObjectMapper()

    fun account(name: String = "PostFinance", balance: String = "1000.00", currency: String = "CHF"): UUID {
        val id = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO user_accounts (id, account_name, current_balance, currency, spending, user_id, version) VALUES (?, ?, ?, ?, true, ?, 0)",
            id, name, BigDecimal(balance), currency, userId,
        )
        return id
    }

    fun category(label: String, type: String = "EXPENSE"): UUID {
        val id = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO categories (id, label, category_type, user_id, is_active) VALUES (?, ?, ?, ?, true)",
            id, label, type, userId,
        )
        return id
    }

    fun call(method: String, url: String, body: Any? = null): ResultActions {
        val builder = MockMvcRequestBuilders.request(org.springframework.http.HttpMethod.valueOf(method), url)
            .header("Authorization", "Bearer $token")
        if (body != null) {
            builder.contentType(MediaType.APPLICATION_JSON)
                .content(if (body is String) body else mapper.writeValueAsString(body))
        }
        return mockMvc.perform(builder)
    }

    fun json(result: ResultActions): JsonNode = mapper.readTree(result.andReturn().response.contentAsString)

    fun status(result: ResultActions): Int = result.andReturn().response.status

    /** Books a transaction and returns the response; fails the test unless it was accepted. */
    fun book(
        amount: String,
        category: String,
        account: UUID,
        description: String? = null,
        date: LocalDate = LocalDate.now(),
        extra: Map<String, Any?> = emptyMap(),
    ): JsonNode {
        val body = mutableMapOf<String, Any?>(
            "amount" to BigDecimal(amount),
            "description" to description,
            "categoryLabel" to category,
            "date" to date.toString() + "T12:00:00",
            "userAccountId" to account.toString(),
        )
        body.putAll(extra)
        val result = call("POST", "/api/transactions/", body)
        val code = status(result)
        check(code == 200) { "booking failed with $code: ${result.andReturn().response.contentAsString}" }
        return json(result)
    }

    fun balance(account: UUID): BigDecimal =
        jdbc.queryForObject("SELECT current_balance FROM user_accounts WHERE id = ?", BigDecimal::class.java, account)!!
}

fun JsonNode.money(field: String): BigDecimal = BigDecimal(this.get(field).asText()).setScale(2)
fun JsonNode.uuid(field: String = "id"): UUID = UUID.fromString(this.get(field).asText())
