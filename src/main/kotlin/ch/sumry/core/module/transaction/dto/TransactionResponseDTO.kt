package ch.sumry.core.module.transaction.dto

import java.math.BigDecimal

import ch.sumry.core.types.TransactionKind
import java.util.*

data class TransactionResponseDTO(
    val id: UUID?,
    val amount: BigDecimal?,
    val description: String?,

    // null for transfer legs
    var categoryId: UUID?,
    val categoryLabel: String?,

    val kind: TransactionKind,
    val transferGroupId: UUID?,

    val date: Date?,
    val userAccountId: UUID?,
    val userId: UUID?,

    val balanceBefore: BigDecimal?,
    val balanceAfter: BigDecimal?,
    val currency: String = "CHF",
    val fxRate: BigDecimal = BigDecimal.ONE,
    val baseAmount: BigDecimal? = amount,
    /** Expense: the part others pay back. In the account currency, 0 when none. */
    val reimbursable: BigDecimal = BigDecimal.ZERO,
    /** Income / transfer in: the part that settled receivables. 0 when none. */
    val repayment: BigDecimal = BigDecimal.ZERO,
    /** amount - reimbursable - repayment: what every spending and income statistic counts. */
    val ownAmount: BigDecimal? = amount,
    val receivables: List<TransactionReceivableDTO> = emptyList(),
)

data class TransactionReceivableDTO(
    val id: UUID,
    val person: String,
    val amount: BigDecimal,
    val open: BigDecimal,
)
