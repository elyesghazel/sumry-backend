package ch.sumry.core.module.budget.service

import ch.sumry.core.exception.RequestException
import ch.sumry.core.module.budget.dto.BudgetCreateDTO
import ch.sumry.core.module.budget.dto.BudgetProgressDTO
import ch.sumry.core.module.budget.dto.BudgetResponseDTO
import ch.sumry.core.module.budget.dto.BudgetUpdateDTO
import ch.sumry.core.module.budget.model.Budget
import ch.sumry.core.module.budget.model.BudgetLimit
import ch.sumry.core.module.budget.repo.BudgetLimitRepository
import ch.sumry.core.module.budget.repo.BudgetRepository
import ch.sumry.core.module.category.repo.CategoryRepository
import ch.sumry.core.module.transaction.repo.TransactionRepository
import ch.sumry.core.module.user.repo.UserRepository
import ch.sumry.core.types.Money
import ch.sumry.core.types.Period
import ch.sumry.core.types.money
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.Principal
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.*

@Service
class BudgetService(
    private val budgetRepository: BudgetRepository,
    private val transactionRepository: TransactionRepository,
    private val categoryRepository: CategoryRepository,
    private val userRepository: UserRepository,
    private val limits: BudgetLimitRepository,
) {
    fun getAllFromPrincipal(principal: Principal): List<BudgetResponseDTO> =
        budgetRepository.findAllByUserId(UUID.fromString(principal.name)).map { toDto(it) }

    /**
     * Progress of every budget for the period containing [date].
     *
     * With rollover on, the limit for this period is its own limit plus the carry: what the
     * periods since rollover was switched on left over (or overspent), each with the limit it
     * had then. See [carryInto] for the caps.
     */
    fun getBudgetProgress(userId: UUID, date: LocalDate): List<BudgetProgressDTO> {
        val today = LocalDate.now()
        return budgetRepository.findAllByUserId(userId).map { budget ->
            val categoryId = budget.category?.id!!
            val period = budget.period.periodContaining(date, budget.startDay)
            val spent = spentIn(userId, categoryId, period)
            val history = limits.findByBudget_IdOrderByValidFromAsc(budget.id!!)
            val limit = limitFor(budget, history, period)

            val carry = if (budget.rollover) carryInto(userId, categoryId, budget, history, period) else Money.ZERO
            val effective = (limit + carry).money()
            val remaining = (effective - spent).money()
            val percentage = percentage(spent, effective, limit)

            // Pace compares the share spent with the share of the period that has elapsed.
            val totalDays = ChronoUnit.DAYS.between(period.start, period.end).toInt().coerceAtLeast(1)
            val elapsedDays = when {
                today.isBefore(period.start) -> 0
                !today.isBefore(period.end) -> totalDays
                else -> ChronoUnit.DAYS.between(period.start, today).toInt() + 1
            }
            val daysLeft = totalDays - elapsedDays
            val elapsedShare = elapsedDays.toDouble() / totalDays
            val spentShare = if (effective.signum() > 0) spent.divide(effective, 6, RoundingMode.HALF_UP).toDouble() else 1.0
            val pace = when {
                spentShare > 1.0 -> "over"
                spentShare > elapsedShare + 0.05 -> "over"
                spentShare < elapsedShare - 0.05 -> "under"
                else -> "on"
            }
            val perDayLeft = if (daysLeft > 0 && remaining.signum() > 0)
                remaining.divide(BigDecimal(daysLeft), 2, RoundingMode.DOWN) else Money.ZERO

            BudgetProgressDTO(
                categoryLabel = budget.category?.label ?: "Unknown",
                limitAmount = limit,
                spentAmount = spent,
                remaining = remaining,
                percentage = percentage,
                budgetId = budget.id!!,
                categoryColor = budget.category?.color,
                period = budget.period,
                periodStart = period.start,
                periodEnd = period.lastDay,
                daysLeft = daysLeft,
                rollover = budget.rollover,
                carry = carry,
                effectiveLimit = effective,
                pace = pace,
                perDayLeft = perDayLeft,
                overBy = (spent - effective).max(Money.ZERO).money(),
                rolloverSince = budget.rolloverSince,
            )
        }
    }

    private fun spentIn(userId: UUID, categoryId: UUID, period: Period): BigDecimal {
        val zone = ZoneId.systemDefault()
        val start = Date.from(period.start.atStartOfDay(zone).toInstant())
        // The repository query is BETWEEN (inclusive), so stop one millisecond before the next period.
        val end = Date(Date.from(period.end.atStartOfDay(zone).toInstant()).time - 1)
        return transactionRepository.getSpentAmountForCategory(userId, categoryId, start, end).money().abs()
    }

    /**
     * What the past periods hand to [current]: from the period containing `rolloverSince`
     * (never earlier) up to the one before [current], at most [MAX_ROLLOVER_PERIODS] back.
     * Walking forward, each period adds its limit minus its spending, and the running carry is
     * held within ±1× that period's limit: one bad month can't sink a year, and savings can
     * build up at most one period's worth.
     */
    private fun carryInto(userId: UUID, categoryId: UUID, budget: Budget, history: List<BudgetLimit>, current: Period): BigDecimal {
        val since = budget.rolloverSince ?: return Money.ZERO
        val firstPeriod = budget.period.periodContaining(since, budget.startDay)
        val past = ArrayList<Period>()
        var p = budget.period.previous(current)
        while (!p.start.isBefore(firstPeriod.start) && past.size < MAX_ROLLOVER_PERIODS) {
            past += p
            p = budget.period.previous(p)
        }
        var carry = Money.ZERO
        for (period in past.asReversed()) {
            val limit = limitFor(budget, history, period)
            val next = carry + limit - spentIn(userId, categoryId, period)
            carry = next.max(limit.negate()).min(limit).money()
        }
        return carry
    }

    /** The limit in force on the period's last day; the oldest known one before any history. */
    private fun limitFor(budget: Budget, history: List<BudgetLimit>, period: Period): BigDecimal {
        if (history.isEmpty()) return budget.maxAmount
        return (history.lastOrNull { !it.validFrom.isAfter(period.lastDay) } ?: history.first()).amount.money()
    }

    /**
     * The real share of the effective limit, uncapped (143.0 = 43 % over). When carry has
     * used the whole limit up front (effective ≤ 0), the period starts at 100 % and spending
     * adds its share of the period's own limit.
     */
    private fun percentage(spent: BigDecimal, effective: BigDecimal, limit: BigDecimal): Double = when {
        effective.signum() > 0 -> spent.multiply(BigDecimal(100)).divide(effective, 2, RoundingMode.HALF_UP).toDouble()
        limit.signum() > 0 -> BigDecimal(100).add(spent.multiply(BigDecimal(100)).divide(limit, 2, RoundingMode.HALF_UP)).toDouble()
        else -> 100.0
    }

    /** Records [amount] as the limit from today on (one row per day; a later change the same day replaces it). */
    private fun recordLimit(budget: Budget, amount: BigDecimal) {
        val today = LocalDate.now()
        if (limits.findByBudget_IdOrderByValidFromAsc(budget.id!!).isEmpty()) {
            // No history yet: the limit so far held since creation.
            val created = budget.createdAt.toInstant().atZone(ZoneId.systemDefault()).toLocalDate()
            if (created.isBefore(today)) limits.save(BudgetLimit(budget = budget, amount = budget.maxAmount.money(), validFrom = created))
        }
        val row = limits.findByBudget_IdAndValidFrom(budget.id!!, today) ?: BudgetLimit(budget = budget, validFrom = today)
        row.amount = amount.money()
        limits.save(row)
    }

    @Transactional
    fun update(id: UUID, dto: BudgetUpdateDTO, principal: Principal): BudgetResponseDTO {
        val budget = owned(id, UUID.fromString(principal.name))
        val wasRollover = budget.rollover
        val oldShape = budget.period to budget.startDay
        dto.limitAmount?.let {
            if (it.money().compareTo(budget.maxAmount) != 0) recordLimit(budget, it)
            budget.maxAmount = it.money()
        }
        dto.period?.let { budget.period = it }
        dto.rollover?.let { budget.rollover = it }
        dto.startDay?.let { budget.startDay = validStartDay(it) }
        budget.rolloverSince = when {
            !budget.rollover -> null
            // Switched on now, or the periods themselves changed: carry starts afresh today.
            !wasRollover || oldShape != (budget.period to budget.startDay) -> LocalDate.now()
            else -> budget.rolloverSince ?: LocalDate.now()
        }
        return toDto(budgetRepository.save(budget))
    }

    @Transactional
    fun create(dto: BudgetCreateDTO, principal: Principal): BudgetResponseDTO {
        val userId = UUID.fromString(principal.name)
        val category = categoryRepository.findByLabelAndUser_IdAndIsActiveTrue(dto.categoryLabel, userId)
            .orElseThrow { RequestException(HttpStatus.NOT_FOUND, "Category not found") }
        if (budgetRepository.existsByCategory_Id(category.id!!)) {
            throw RequestException(HttpStatus.CONFLICT, "Budget for this category already exists")
        }
        val budget = Budget(
            maxAmount = dto.maxAmount.money(),
            category = category,
            user = userRepository.getReferenceById(userId),
            period = dto.period,
            rollover = dto.rollover,
            startDay = validStartDay(dto.startDay),
            rolloverSince = if (dto.rollover) LocalDate.now() else null,
        )
        val saved = budgetRepository.save(budget)
        recordLimit(saved, saved.maxAmount)
        return toDto(saved)
    }

    @Transactional
    fun delete(id: UUID, principal: Principal) {
        budgetRepository.delete(owned(id, UUID.fromString(principal.name)))
    }

    private fun owned(id: UUID, userId: UUID): Budget {
        val budget = budgetRepository.findById(id).orElseThrow { RequestException(HttpStatus.NOT_FOUND, "Budget not found") }
        if (budget.user?.id != userId) throw RequestException(HttpStatus.FORBIDDEN, "Access denied")
        return budget
    }

    private fun validStartDay(day: Int): Int {
        if (day !in 1..28) throw RequestException(HttpStatus.BAD_REQUEST, "startDay must be between 1 and 28")
        return day
    }

    private fun toDto(entity: Budget) = BudgetResponseDTO(
        id = entity.id!!,
        limitAmount = entity.maxAmount,
        categoryLabel = entity.category?.label!!,
        categoryColor = entity.category?.color,
        period = entity.period,
        rollover = entity.rollover,
        startDay = entity.startDay,
        rolloverSince = entity.rolloverSince,
    )

    private companion object {
        const val MAX_ROLLOVER_PERIODS = 24
    }
}
