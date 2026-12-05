package ch.sumry.core.module.receivable.service

import ch.sumry.core.module.porting.ImportReceivables
import ch.sumry.core.module.porting.RepaySuggestion
import ch.sumry.core.module.porting.SettleSuggestion
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.*

/** Connects the statement import to receivables: rule suggestions on expenses, repayment matches on incoming rows. */
@Component
class ImportReceivablesAdapter(private val receivables: ReceivableService) : ImportReceivables {

    override fun repayFor(userId: UUID, description: String, rawDescription: String, amount: BigDecimal): RepaySuggestion? =
        (receivables.repayFor(userId, description, amount) ?: receivables.repayFor(userId, rawDescription, amount))
            ?.let { RepaySuggestion(it.person, it.amount, it.ruleId) }

    override fun settleFor(userId: UUID, amount: BigDecimal, date: LocalDate, description: String, taken: Set<UUID>): SettleSuggestion? =
        receivables.suggestionsForIncoming(userId, amount, date, description, taken = taken)
            ?.let { SettleSuggestion(it.receivableIds, it.person, it.total, it.label) }

    override fun settle(userId: UUID, transactionId: UUID, receivableIds: List<UUID>) {
        receivables.settleAll(userId, transactionId, receivableIds)
    }
}
