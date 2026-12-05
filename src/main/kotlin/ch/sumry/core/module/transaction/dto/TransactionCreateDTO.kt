package ch.sumry.core.module.transaction.dto

import java.math.BigDecimal

import jakarta.validation.constraints.PositiveOrZero
import java.util.*

data class TransactionCreateDTO(
    @field:PositiveOrZero(message = "Amount must be positive")
    val amount: BigDecimal,

    val description: String?,

    /** Optional: when absent the category rules decide, and the request fails if none matches. */
    val categoryLabel: String? = null,

    val date: Date,

    val userAccountId: String,

    /** Someone pays (part of) this expense back; booked in the same DB transaction. */
    val repay: RepayDTO? = null,

    /**
     * Without [repay], an active receivable rule matching the description marks its share as
     * expected back. False skips that (the import decides per row itself).
     */
    val applyRepayRules: Boolean? = null,
)

data class RepayDTO(
    val person: String,
    /** Either amount or share (0 < share ≤ 1); neither = the whole amount. */
    val amount: BigDecimal? = null,
    val share: BigDecimal? = null,
)
