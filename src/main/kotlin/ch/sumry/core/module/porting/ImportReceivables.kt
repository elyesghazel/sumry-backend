package ch.sumry.core.module.porting

import java.math.BigDecimal
import java.time.LocalDate
import java.util.*

/**
 * What the statement import needs from the receivables module: rule-based "someone pays this
 * back" suggestions for expenses, repayment suggestions for incoming rows, and booking both.
 * Kept as an interface so the import works (without suggestions) when no implementation exists.
 */
interface ImportReceivables {
    fun repayFor(userId: UUID, description: String, rawDescription: String, amount: BigDecimal): RepaySuggestion?
    fun settleFor(userId: UUID, amount: BigDecimal, date: LocalDate, description: String, taken: Set<UUID>): SettleSuggestion?
    fun createReceivable(userId: UUID, transactionId: UUID, person: String, amount: BigDecimal?)
    fun settle(userId: UUID, transactionId: UUID, receivableIds: List<UUID>)
}
