package ch.sumry.core.module.receivable.dto

import ch.sumry.core.module.rule.model.MatchType
import java.math.BigDecimal
import java.time.LocalDate
import java.util.*

data class ReceivableCreateDTO(
    val transactionId: UUID,
    val person: String,
    /** Either [amount] or [share] (0 < share ≤ 1, of the transaction amount); neither = all that is still unclaimed. */
    val amount: BigDecimal? = null,
    val share: BigDecimal? = null,
    val note: String? = null,
)

data class ReceivableUpdateDTO(
    val person: String? = null,
    val amount: BigDecimal? = null,
    val note: String? = null,
)

data class SettleAllocationDTO(
    val receivableId: UUID,
    /** Defaults to what is still open on the receivable. */
    val amount: BigDecimal? = null,
)

data class SettleDTO(
    /**
     * The incoming transaction that brought the money back. Null with [deposit] = book that
     * money now; null without it = forgiven or settled outside Sumry, nothing is booked.
     */
    val transactionId: UUID? = null,
    val allocations: List<SettleAllocationDTO> = emptyList(),
    val note: String? = null,
    /** Only used without [transactionId]; defaults to today. With one, its booking date is used. */
    val date: LocalDate? = null,
    /** Books the money as an INCOME transaction and settles against it, in one DB transaction. */
    val deposit: SettleDepositDTO? = null,
)

/** Where repaid money arrived, when it is not booked yet: the settle books it. */
data class SettleDepositDTO(
    val accountId: UUID,
    /** An active INCOME category; default = the one the last booked repayment used, else a "Rückzahlung"-like one. */
    val categoryLabel: String? = null,
    /** Default: [SettleDTO.date], else today (Europe/Zurich). */
    val date: LocalDate? = null,
    /** Default: "<person> - <expense description>" for one receivable, else "Repayment from <person>". */
    val description: String? = null,
)

data class ReceivableTransactionDTO(
    val id: UUID,
    val date: Date?,
    val description: String?,
    val amount: BigDecimal,
    val categoryLabel: String?,
    val accountId: UUID?,
    val accountName: String?,
    val currency: String,
)

data class SettlementDTO(
    val id: UUID,
    val transactionId: UUID?,
    val amount: BigDecimal,
    val date: LocalDate,
    val note: String?,
    /** True when the settle booked [transactionId] itself; undoing the settlement removes that money again. */
    val booked: Boolean = false,
    /** The incoming transaction's account and category; null without one. */
    val accountName: String? = null,
    val categoryLabel: String? = null,
)

data class ReceivableDTO(
    val id: UUID,
    val transactionId: UUID,
    val person: String,
    val amount: BigDecimal,
    val settled: BigDecimal,
    val open: BigDecimal,
    /** OPEN | SETTLED */
    val status: String,
    val note: String?,
    val createdAt: Date,
    val transaction: ReceivableTransactionDTO,
    val settlements: List<SettlementDTO>,
)

data class PersonOpenDTO(val person: String, val open: BigDecimal, val count: Int)

data class ReceivableListDTO(
    /** Everything still expected back, in the base currency (each item at its booking rate). */
    val totalOpen: BigDecimal,
    /** Per person, open receivables only, in the base currency. */
    val people: List<PersonOpenDTO>,
    val items: List<ReceivableDTO>,
)

data class ReceivableSuggestionDTO(
    /** The incoming transaction; null when asked for a row that is not booked yet (import preview). */
    val transactionId: UUID?,
    val date: LocalDate,
    val description: String?,
    val amount: BigDecimal,
    val person: String,
    val receivableIds: List<UUID>,
    val total: BigDecimal,
    val label: String,
    /** high | medium */
    val confidence: String,
)

data class ReceivableRuleCreateDTO(
    val pattern: String,
    val matchType: MatchType = MatchType.CONTAINS,
    val person: String,
    val share: BigDecimal = BigDecimal.ONE,
    val active: Boolean = true,
)

data class ReceivableRuleUpdateDTO(
    val pattern: String? = null,
    val matchType: MatchType? = null,
    val person: String? = null,
    val share: BigDecimal? = null,
    val active: Boolean? = null,
)

data class ReceivableRuleDTO(
    val id: UUID,
    val pattern: String,
    val matchType: MatchType,
    val person: String,
    val share: BigDecimal,
    val active: Boolean,
    val hits: Int,
)

data class ReceivableRuleTestDTO(val rule: ReceivableRuleDTO?, val person: String?, val share: BigDecimal?)

/** What a receivable rule says about a note: for the import preview and for booking. */
data class RuleMatch(val ruleId: UUID, val person: String, val share: BigDecimal)

/** A person with the payer names that identify their incoming money. */
data class PersonAliasesDTO(val person: String, val aliases: List<String>)

data class PersonAliasesUpdateDTO(val aliases: List<String> = emptyList())

/** The import's view of a receivable rule hit: [amount] = the row amount × the rule's share. */
data class RepayMatch(val person: String, val amount: BigDecimal, val ruleId: UUID)
