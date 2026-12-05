package ch.sumry.core.module.budget.dto

import ch.sumry.core.types.BudgetType
import java.math.BigDecimal
import java.time.LocalDate
import java.util.*

data class BudgetProgressDTO(
    val categoryLabel: String,
    /** The limit of the shown period (from the limit history; today's limit for the current one). */
    val limitAmount: BigDecimal,
    val spentAmount: BigDecimal,
    /** Against the effective limit, so rollover is already accounted for. */
    val remaining: BigDecimal,
    /** spent / effective limit × 100, not capped: 143.0 means 43 % over. */
    val percentage: Double,

    val budgetId: UUID,
    val categoryColor: String?,
    val period: BudgetType,
    val periodStart: LocalDate,
    /** Inclusive. */
    val periodEnd: LocalDate,
    val daysLeft: Int,
    val rollover: Boolean,
    /** What earlier periods handed over; negative when they overspent. Zero without rollover. */
    val carry: BigDecimal,
    val effectiveLimit: BigDecimal,
    /** under | on | over — spend so far against how much of the period has elapsed. */
    val pace: String,
    /** How much can still go per remaining day to land exactly on the limit. */
    val perDayLeft: BigDecimal,
    /** How far spending is past the effective limit; 0 when within. */
    val overBy: BigDecimal = BigDecimal.ZERO,
    val rolloverSince: LocalDate? = null,
)
