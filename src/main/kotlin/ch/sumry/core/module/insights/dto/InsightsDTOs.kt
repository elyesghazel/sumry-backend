package ch.sumry.core.module.insights.dto

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.LocalDate
import java.util.*

data class SubscriptionDTO(
    val name: String,
    /** WEEKLY | MONTHLY | QUARTERLY | YEARLY */
    val interval: String,
    /** Typical charge: the median of the history, or the plan's amount when only a plan backs it. */
    val medianAmount: BigDecimal,
    val monthlyEquivalent: BigDecimal,
    /** Payments seen in the history; 0 for a plan with no matching payments yet. */
    val occurrences: Int,
    /** First payment seen, or the plan's start date when none was seen. */
    val firstDate: LocalDate,
    /** Last payment seen, or the plan's last booked (else start) date when none was seen. */
    val lastDate: LocalDate,
    val nextExpected: LocalDate,
    /** Seen recently enough that it is presumably still running. */
    val active: Boolean,
    val categoryLabel: String?,
    val categoryColor: String?,
    val accountId: UUID?,
    val accountName: String?,
    val paidLast12Months: BigDecimal,
    /** True when a planned transaction with the same name already exists. */
    val planned: Boolean,

    /** The normalised payee: what dismissal works on, and stable across calls. */
    val key: String,
    /** PLANNED when a planned transaction backs it (merged with history when the name matches), DETECTED when only history does. */
    val source: String,
    /** PLANNED | DETECTED | TRIAL | ENDED. TRIAL is reserved: nothing in the data model marks a trial yet. */
    val status: String,
    /** What this costs per month in the base currency; the same figure as [monthlyEquivalent]. */
    val perMonth: BigDecimal,
    /** The amount of one charge in the base currency: the plan's when planned, else the median. */
    val amount: BigDecimal,
    /** HIGH | MEDIUM | LOW: how sure the detection is. */
    val confidence: String,
    /** One line on why it is listed, e.g. "Only two payments - often a coincidence". */
    val reason: String,
    /** The planned transaction behind it, when there is one. */
    val plannedId: UUID? = null,
    /** Always null for now: plans have no trial or price-change concept. */
    val trialEnds: LocalDate? = null,
    val thenAmount: BigDecimal? = null,
)

/** A payee ruled out with "not a subscription", so the page can offer Undo. */
data class DismissedSubscriptionDTO(
    val key: String,
    /** The most common note for this payee in the history, else the key. */
    val name: String,
    val dismissedAt: Date,
)

data class NextChargeDTO(
    val key: String,
    val name: String,
    val date: LocalDate,
    val amount: BigDecimal,
)

data class SubscriptionsDTO(
    val subscriptions: List<SubscriptionDTO>,
    val activeCount: Int,
    val monthlyTotal: BigDecimal,
    val yearlyTotal: BigDecimal,
    val dismissed: List<DismissedSubscriptionDTO> = emptyList(),
    /** Charges of running subscriptions due from today through today + 30 days, base currency. */
    val next30Days: BigDecimal = BigDecimal.ZERO,
    /** The earliest charge from today on; null when nothing is running. */
    val nextCharge: NextChargeDTO? = null,
)

data class DismissSubscriptionDTO(
    @field:NotBlank @field:Size(max = 200) val key: String,
)

data class ForecastDTO(
    val monthStart: LocalDate,
    val monthEnd: LocalDate,
    val today: LocalDate,
    val daysElapsed: Int,
    val daysLeft: Int,

    val spentSoFar: BigDecimal,
    val incomeSoFar: BigDecimal,
    /** Planned expenses still due before the end of the month. */
    val plannedExpensesRemaining: BigDecimal,
    val plannedIncomeRemaining: BigDecimal,
    /** Median everyday spend per day over the last three full months, planned items excluded. */
    val baselineDailyPace: BigDecimal,
    /** The same figure for this month so far. */
    val currentDailyPace: BigDecimal,

    val projectedSpend: BigDecimal,
    val projectedIncome: BigDecimal,
    val projectedNet: BigDecimal,

    val lastMonthSpend: BigDecimal,
    val sameMonthLastYearSpend: BigDecimal,
    /** Projected spend against the last-three-months average: under | on | over */
    val verdict: String,
)
