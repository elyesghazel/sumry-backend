package ch.sumry.core.module.receivable.service

import ch.sumry.core.exception.RequestException
import ch.sumry.core.module.category.model.Category
import ch.sumry.core.module.category.repo.CategoryRepository
import ch.sumry.core.module.receivable.dto.ReceivableDTO
import ch.sumry.core.module.receivable.dto.SettleDTO
import ch.sumry.core.module.transaction.dto.TransactionCreateDTO
import ch.sumry.core.module.transaction.dto.TransactionUpdateDTO
import ch.sumry.core.module.transaction.service.TransactionService
import ch.sumry.core.module.user.repo.UserAccountRepository
import ch.sumry.core.types.CategoryType
import ch.sumry.core.types.money
import ch.sumry.core.types.orZero
import ch.sumry.core.types.sumMoney
import ch.sumry.core.module.transaction.repo.TransactionRepository
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.Principal
import java.time.LocalDate
import java.time.ZoneId
import java.util.*

/**
 * Settling that moves money: "Mark paid" with the account the repayment arrived on books an
 * INCOME transaction for it and settles against that, so the balance goes up while the money
 * still does not count as income. Undoing such a settlement takes the money back out.
 *
 * Lives apart from [ReceivableService] because it books through [TransactionService], which
 * itself depends on [ReceivableService].
 */
@Service
class ReceivableBookingService(
    private val receivables: ReceivableService,
    private val transactionService: TransactionService,
    private val transactions: TransactionRepository,
    private val accounts: UserAccountRepository,
    private val categories: CategoryRepository,
) {

    /** POST /api/receivables/settle: with a deposit books first, otherwise as before. */
    @Transactional
    fun settle(userId: UUID, dto: SettleDTO): List<ReceivableDTO> {
        val deposit = dto.deposit ?: return receivables.settle(userId, dto)
        if (dto.transactionId != null) {
            throw RequestException(HttpStatus.BAD_REQUEST, "Give transactionId (money already booked) or deposit (book it now), not both")
        }
        val planned = receivables.plan(userId, dto.allocations)
        val account = accounts.findById(deposit.accountId).orElseThrow { RequestException(HttpStatus.NOT_FOUND, "Account not found") }
        if (account.user?.id != userId) throw RequestException(HttpStatus.FORBIDDEN, "Access denied")
        planned.forEach {
            if (!it.currency.equals(account.currency, ignoreCase = true)) {
                throw RequestException(
                    HttpStatus.BAD_REQUEST,
                    "The receivable is in ${it.currency} but ${account.accountName} is in ${account.currency}",
                )
            }
        }
        val category = incomeCategory(userId, deposit.categoryLabel)
        val date = deposit.date ?: dto.date ?: LocalDate.now(ZURICH)
        val amount = planned.map { it.amount }.sumMoney()
        val booked = transactionService.logTransaction(
            TransactionCreateDTO(
                amount = amount,
                description = deposit.description?.trim()?.takeIf { it.isNotEmpty() }?.take(255) ?: describe(planned),
                categoryLabel = category.label,
                date = Date.from(date.atTime(12, 0).atZone(ZURICH).toInstant()),
                userAccountId = account.id.toString(),
                applyRepayRules = false,
            ),
            principal(userId),
        )
        return receivables.settleBooked(userId, planned, booked.id!!, date, dto.note)
    }

    /**
     * DELETE /api/receivables/settlements/{id}. A booked settlement also takes its amount back
     * out of the income it booked; the income goes once nothing of it is left.
     */
    @Transactional
    fun deleteSettlement(userId: UUID, id: UUID) {
        val undone = receivables.deleteSettlement(userId, id)
        val txId = undone.transactionId ?: return
        if (!undone.booked) return
        val tx = transactions.findById(txId).orElse(null) ?: return
        val rest = (tx.amount.orZero() - undone.amount).money()
        if (rest.signum() <= 0) {
            transactionService.delete(txId, principal(userId))
        } else {
            transactionService.update(txId, TransactionUpdateDTO(amount = rest), principal(userId))
        }
    }

    /**
     * The category for booked repayments: the one asked for, else the one the newest repayment
     * income used, else the first active income category that reads like a repayment.
     */
    private fun incomeCategory(userId: UUID, label: String?): Category {
        val asked = label?.trim()?.takeIf { it.isNotEmpty() }
        if (asked != null) {
            val c = categories.findByLabelAndUser_IdAndIsActiveTrue(asked, userId)
                .orElseThrow { RequestException(HttpStatus.NOT_FOUND, "Category '$asked' not found") }
            if (c.categoryType != CategoryType.INCOME) {
                throw RequestException(HttpStatus.BAD_REQUEST, "'$asked' is not an income category; repaid money is booked as income")
            }
            return c
        }
        receivables.lastRepaymentIncome(userId)?.category
            ?.takeIf { it.isActive != false && it.categoryType == CategoryType.INCOME }
            ?.let { return it }
        val income = categories.findByUser_Id(userId).filter { it.isActive != false && it.categoryType == CategoryType.INCOME }
        for (word in REPAYMENT_WORDS) {
            income.filter { it.label.orEmpty().lowercase().contains(word) }.minByOrNull { it.label.orEmpty().lowercase() }?.let { return it }
        }
        throw RequestException(
            HttpStatus.BAD_REQUEST,
            "Which income category should the repayment be booked under? Send deposit.categoryLabel (e.g. create a 'Rückzahlung' income category)",
        )
    }

    /** "Mama - Alaa Ismail" for one receivable, "Repayment from Mama" for several. */
    private fun describe(planned: List<ReceivableService.PlannedSettlement>): String {
        val people = planned.map { it.receivable.person }.distinct().joinToString(", ")
        val text = if (planned.size == 1) {
            planned.single().receivable.transaction?.description?.trim()?.takeIf { it.isNotEmpty() }?.let { "$people - $it" }
        } else null
        return (text ?: "Repayment from $people").take(255)
    }

    private fun principal(userId: UUID) = Principal { userId.toString() }

    companion object {
        private val ZURICH: ZoneId = ZoneId.of("Europe/Zurich")
        /** In order of preference: a "Rückzahlung" category beats a "Familie" one. */
        private val REPAYMENT_WORDS = listOf("rückzahl", "ruckzahl", "rueckzahl", "repay", "familie", "freund")
    }
}
