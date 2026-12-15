package ch.sumry.core.module.insights.service

import ch.sumry.core.exception.RequestException
import ch.sumry.core.module.fx.FxService
import ch.sumry.core.module.insights.dto.DismissedSubscriptionDTO
import ch.sumry.core.module.insights.dto.ForecastDTO
import ch.sumry.core.module.insights.dto.NextChargeDTO
import ch.sumry.core.module.insights.model.SubscriptionDismissal
import ch.sumry.core.module.insights.repo.SubscriptionDismissalRepository
import ch.sumry.core.module.insights.dto.SubscriptionDTO
import ch.sumry.core.module.insights.dto.SubscriptionsDTO
import ch.sumry.core.module.planned.repo.PlannedRepository
import ch.sumry.core.module.planned.service.PlannedService
import ch.sumry.core.module.transaction.model.Frequency
import ch.sumry.core.module.transaction.model.PlannedTransaction
import ch.sumry.core.module.transaction.model.Transaction
import ch.sumry.core.module.transaction.service.TransactionService
import ch.sumry.core.module.user.repo.UserRepository
import ch.sumry.core.module.transaction.repo.TransactionRepository
import ch.sumry.core.types.Money
import ch.sumry.core.types.TransactionKind
import ch.sumry.core.types.money
import ch.sumry.core.types.orZero
import ch.sumry.core.types.sumMoney
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.Principal
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.*
import kotlin.math.abs

@Service
class InsightsService(
    private val transactions: TransactionRepository,
    private val planned: PlannedRepository,
    private val plannedService: PlannedService,
    private val dismissalRepo: SubscriptionDismissalRepository,
    private val users: UserRepository,
    private val transactionService: TransactionService,
    private val fx: FxService,
) {
    private val zone: ZoneId = ZoneId.systemDefault()

    // ---------------------------------------------------------- subscriptions

    /**
     * Finds things that get paid again and again at a steady interval for a steady amount,
     * and adds the planned transactions that look like subscriptions.
     *
     * Notes are normalised (case, digits, punctuation) so "Swisscom 09/2026" and
     * "Swisscom 10/2026" group together. A group qualifies when its gaps cluster around a
     * known interval and its amounts cluster around their median. Payees the user dismissed
     * are skipped and listed in `dismissed` instead.
     *
     * A monthly or yearly expense plan (not a transfer, not income, not rent or savings) is
     * listed as PLANNED; when its normalised name or note matches a detected payee, the two
     * become one item carrying the plan's amount and the history's dates.
     */
    @Transactional(readOnly = true)
    fun subscriptions(principal: Principal): SubscriptionsDTO {
        val userId = UUID.fromString(principal.name)
        val today = LocalDate.now()
        val since = today.minusMonths(15)
        val rows = transactions.findByUserAccount_User_Id(userId)
            .filter { it.effectiveKind() == TransactionKind.EXPENSE && it.date != null && localDate(it).isAfter(since) }
            // Paid in full for someone else: not the user's own spending, not their subscription.
            .filter { it.ownBaseAmount().signum() > 0 }
        val activePlans = planned.findByUser_IdAndIsActiveTrueOrderByStartDateAsc(userId)
        val plannedNames = activePlans.mapNotNull { it.name?.let { n -> normalise(n) } }.toSet()
        val dismissals = dismissalRepo.findByUser_IdOrderByCreatedAtDesc(userId)
        val dismissedKeys = dismissals.map { it.payeeKey }.toSet()

        val groups = rows.groupBy { normalise(it.description ?: "") }.filterKeys { it.isNotBlank() }
        val detected = ArrayList<SubscriptionDTO>()
        for ((key, txs) in groups) {
            if (key in dismissedKeys) continue
            detect(key, txs, today, key in plannedNames)?.let { detected += it }
        }

        // Subscription-like plans, merged into the detected item of the same payee.
        val base = transactionService.baseCurrency(userId)
        val byKey = detected.associateBy { it.key }.toMutableMap()
        val fromPlans = ArrayList<SubscriptionDTO>()
        val subscriptionPlans = activePlans.filter { isSubscriptionLike(it) }
        for (p in subscriptionPlans) {
            val keys = listOfNotNull(p.name, p.description).map { normalise(it) }.filter { it.isNotBlank() }.distinct()
            if (keys.isEmpty()) continue
            // Only a still unmerged detected item: a second plan for the same payee stays its own row.
            val match = keys.firstNotNullOfOrNull { k -> byKey[k]?.takeIf { it.source == "DETECTED" } }
            val item = fromPlan(p, match, keys.first(), today, base)
            if (match != null) byKey[match.key] = item else fromPlans += item
        }
        val planById = subscriptionPlans.associateBy { it.id }
        val list = (byKey.values + fromPlans)
            .sortedWith(compareByDescending<SubscriptionDTO> { it.active }.thenByDescending { it.monthlyEquivalent }.thenBy { it.name })
        val active = list.filter { it.active }
        val monthly = active.map { it.monthlyEquivalent }.sumMoney()

        // Charges in the next 30 days: plans from their schedule, detected ones stepped from the next expected date.
        val horizon = today.plusDays(30)
        val charges = active.flatMap { item ->
            val plan = item.plannedId?.let { planById[it] }
            val dates = if (plan != null) plan.occurrencesBetween(today.minusDays(1), horizon)
            else stepDates(maxOf(item.nextExpected, today), item.interval, horizon)
            dates.map { NextChargeDTO(item.key, item.name, it, item.amount) }
        }.sortedWith(compareBy<NextChargeDTO> { it.date }.thenByDescending { it.amount })

        val names = groups.mapValues { (key, txs) -> displayName(key, txs) }
        return SubscriptionsDTO(
            subscriptions = list,
            activeCount = active.size,
            monthlyTotal = monthly,
            yearlyTotal = monthly.multiply(BigDecimal(12)).money(),
            dismissed = dismissals.map { DismissedSubscriptionDTO(it.payeeKey, names[it.payeeKey] ?: it.payeeKey, it.createdAt) },
            next30Days = charges.map { it.amount }.sumMoney(),
            nextCharge = charges.firstOrNull(),
        )
    }

    /** One payee's history as a subscription, or null when it does not look like one. */
    private fun detect(key: String, txs: List<Transaction>, today: LocalDate, planned: Boolean): SubscriptionDTO? {
        val sorted = txs.sortedBy { it.date }
        if (sorted.size < 2) return null
        val dates = sorted.map { localDate(it) }
        val gaps = dates.zipWithNext { a, b -> ChronoUnit.DAYS.between(a, b).toInt() }.filter { it > 0 }
        if (gaps.isEmpty()) return null
        val medianGap = median(gaps.map { it.toDouble() })
        val interval = intervalFor(medianGap) ?: return null
        val amounts = sorted.map { it.ownBaseAmount().toDouble() }
        // Two payments a year apart are only a yearly subscription when they cost the same:
        // two coffees at the same shop twelve months apart are not.
        val twoYearly = interval == "YEARLY" && sorted.size == 2
        if (twoYearly) {
            if (abs(amounts[0] - amounts[1]) > maxOf(amounts[0], amounts[1]) * YEARLY_PAIR_TOLERANCE) return null
        } else if (sorted.size < 3) {
            return null
        }

        // Steadiness: most gaps close to the median, most amounts close to theirs.
        val tolerance = maxOf(4.0, medianGap * 0.2)
        val steadyGaps = gaps.count { abs(it - medianGap) <= tolerance }.toDouble() / gaps.size
        if (steadyGaps < 0.6) return null
        val medianAmount = median(amounts)
        val steadyAmounts = amounts.count { abs(it - medianAmount) <= medianAmount * 0.15 + 0.5 }.toDouble() / amounts.size
        if (steadyAmounts < 0.6) return null

        val last = dates.last()
        val next = last.plusDays(medianGap.toLong())
        val perMonth = when (interval) { "WEEKLY" -> 4.348; "MONTHLY" -> 1.0; "QUARTERLY" -> 1.0 / 3; else -> 1.0 / 12 }
        val category = sorted.mapNotNull { it.category }.groupingBy { it.id }.eachCount().maxByOrNull { it.value }?.key
            ?.let { id -> sorted.first { it.category?.id == id }.category }
        val account = sorted.last().userAccount
        val active = ChronoUnit.DAYS.between(last, today) <= medianGap * 1.5 + 3
        val (confidence, reason) = when {
            twoYearly -> "LOW" to "Only two payments - often a coincidence"
            sorted.size == 3 -> "MEDIUM" to "Seen 3 times so far"
            else -> "HIGH" to "Paid ${sorted.size} times at a steady interval"
        }
        val monthly = Money.of(medianAmount * perMonth)
        return SubscriptionDTO(
            name = displayName(key, sorted),
            interval = interval,
            medianAmount = Money.of(medianAmount),
            monthlyEquivalent = monthly,
            occurrences = sorted.size,
            firstDate = dates.first(),
            lastDate = last,
            nextExpected = next,
            active = active,
            categoryLabel = category?.label,
            categoryColor = category?.color,
            accountId = account?.id,
            accountName = account?.accountName,
            paidLast12Months = sorted.filter { localDate(it).isAfter(today.minusYears(1)) }.map { it.ownBaseAmount() }.sumMoney(),
            planned = planned,
            key = key,
            source = "DETECTED",
            status = if (active) "DETECTED" else "ENDED",
            perMonth = monthly,
            amount = Money.of(medianAmount),
            confidence = confidence,
            reason = reason,
        )
    }

    /** A plan as a subscription; with [match], merged with what the history shows for it. */
    private fun fromPlan(p: PlannedTransaction, match: SubscriptionDTO?, planKey: String, today: LocalDate, base: String): SubscriptionDTO {
        val frequency = p.frequency!!
        val account = p.userAccount
        val amount = fx.convert(p.amount.orZero(), account?.currency ?: base, base)
        val monthly = BigDecimal.valueOf(frequency.perMonth).multiply(amount).money()
        val ended = p.endDate?.isBefore(today) == true
        val start = p.startDate ?: today
        val next = p.nextOccurrence(today.minusDays(1)) ?: p.endDate ?: start
        return SubscriptionDTO(
            name = p.name?.trim()?.ifBlank { null } ?: match?.name ?: planKey,
            interval = frequency.name,
            medianAmount = amount,
            monthlyEquivalent = monthly,
            occurrences = match?.occurrences ?: 0,
            firstDate = match?.firstDate ?: start,
            lastDate = match?.lastDate ?: p.lastBookedOn ?: start,
            nextExpected = next,
            active = !ended,
            categoryLabel = p.category?.label ?: match?.categoryLabel,
            categoryColor = p.category?.color ?: match?.categoryColor,
            accountId = account?.id ?: match?.accountId,
            accountName = account?.accountName ?: match?.accountName,
            paidLast12Months = match?.paidLast12Months ?: BigDecimal.ZERO.money(),
            planned = true,
            key = match?.key ?: planKey,
            source = "PLANNED",
            status = if (ended) "ENDED" else "PLANNED",
            perMonth = monthly,
            amount = amount,
            confidence = "HIGH",
            reason = if (match != null) "Planned, and seen ${match.occurrences} times" else "Planned",
            plannedId = p.id,
        )
    }

    /**
     * A plan that reads as a subscription: a monthly or yearly expense. Transfers (savings),
     * income and rent are commitments too, but not what anyone means by a subscription.
     */
    private fun isSubscriptionLike(p: PlannedTransaction): Boolean {
        if (p.isTransfer || p.kind() != TransactionKind.EXPENSE) return false
        if (p.frequency != Frequency.MONTHLY && p.frequency != Frequency.YEARLY) return false
        if (p.amount.orZero().signum() <= 0) return false
        val text = listOfNotNull(p.name, p.category?.label).joinToString(" ")
        return !NOT_A_SUBSCRIPTION.containsMatchIn(text)
    }

    private fun stepDates(from: LocalDate, interval: String, until: LocalDate): List<LocalDate> {
        val out = ArrayList<LocalDate>()
        var d = from
        while (!d.isAfter(until) && out.size < 60) {
            out += d
            d = when (interval) {
                "WEEKLY" -> d.plusWeeks(1)
                "MONTHLY" -> d.plusMonths(1)
                "QUARTERLY" -> d.plusMonths(3)
                else -> d.plusYears(1)
            }
        }
        return out
    }

    /** The most common note; a tie goes to the earliest, so the list and Dismissed name a payee alike. */
    private fun displayName(key: String, txs: List<Transaction>): String =
        txs.sortedBy { it.date }.groupingBy { it.description?.trim() ?: key }.eachCount().maxByOrNull { it.value }?.key ?: key

    private fun intervalFor(gap: Double): String? = when (gap) {
        in 6.0..8.0 -> "WEEKLY"
        in 26.0..35.0 -> "MONTHLY"
        in 84.0..100.0 -> "QUARTERLY"
        in 350.0..380.0 -> "YEARLY"
        else -> null
    }

    /** "Not a subscription": the payee normalised to the detection key. Idempotent. */
    @Transactional
    fun dismiss(userId: UUID, rawKey: String): Pair<DismissedSubscriptionDTO, Boolean> {
        val key = dismissalKey(rawKey)
        dismissalRepo.findByUser_IdAndPayeeKey(userId, key)?.let { return DismissedSubscriptionDTO(it.payeeKey, it.payeeKey, it.createdAt) to false }
        if (dismissalRepo.countByUser_Id(userId) >= MAX_DISMISSALS) {
            throw RequestException(HttpStatus.CONFLICT, "Too many dismissed payees; undo some first")
        }
        val saved = dismissalRepo.save(SubscriptionDismissal(user = users.getReferenceById(userId), payeeKey = key))
        return DismissedSubscriptionDTO(saved.payeeKey, saved.payeeKey, saved.createdAt) to true
    }

    /** Undo: the payee is detected again. 404 when this user has not dismissed it. */
    @Transactional
    fun undismiss(userId: UUID, rawKey: String) {
        val key = dismissalKey(rawKey)
        val row = dismissalRepo.findByUser_IdAndPayeeKey(userId, key)
            ?: throw RequestException(HttpStatus.NOT_FOUND, "Not dismissed")
        dismissalRepo.delete(row)
    }

    private fun dismissalKey(raw: String): String {
        val key = normalise(raw)
        if (key.isBlank()) throw RequestException(HttpStatus.BAD_REQUEST, "key must contain letters")
        if (key.length > 100) throw RequestException(HttpStatus.BAD_REQUEST, "key is too long")
        return key
    }

    // ---------------------------------------------------------------- forecast

    /**
     * Where this month is heading: what has gone out, what is still committed, and the
     * everyday spend that will happen on top at the recent pace.
     */
    fun forecast(principal: Principal, at: LocalDate?): ForecastDTO {
        val userId = UUID.fromString(principal.name)
        val today = at ?: LocalDate.now()
        val month = YearMonth.from(today)
        val start = month.atDay(1)
        val end = month.atEndOfMonth()
        val all = transactions.findByUserAccount_User_Id(userId).filter { it.date != null && !it.effectiveKind().isTransfer }
        val plannedNames = planned.findByUser_IdOrderByStartDateAsc(userId)
            .flatMap { listOfNotNull(it.name, it.description) }.map { normalise(it) }.filter { it.isNotBlank() }.toSet()

        fun inMonth(m: YearMonth) = all.filter { YearMonth.from(localDate(it)) == m }
        fun spent(txs: List<Transaction>) = txs.filter { it.effectiveKind() == TransactionKind.EXPENSE }.map { it.ownBaseAmount() }.sumMoney()
        fun everyday(txs: List<Transaction>) = txs.filter {
            it.effectiveKind() == TransactionKind.EXPENSE && normalise(it.description ?: "") !in plannedNames
        }.map { it.ownBaseAmount() }.sumMoney()

        val thisMonth = inMonth(month).filter { !localDate(it).isAfter(today) }
        val spentSoFar = spent(thisMonth)
        val incomeSoFar = thisMonth.filter { it.effectiveKind() == TransactionKind.INCOME }.map { it.ownBaseAmount() }.sumMoney()
        val daysElapsed = today.dayOfMonth
        val daysLeft = month.lengthOfMonth() - daysElapsed

        // Baseline pace: median of the last three full months' everyday spend per day.
        val paces = (1..3).map { i ->
            val m = month.minusMonths(i.toLong())
            everyday(inMonth(m)).toDouble() / m.lengthOfMonth()
        }
        val baseline = Money.of(median(paces))
        val currentPace = everyday(thisMonth).divide(BigDecimal(daysElapsed), 2, RoundingMode.HALF_UP)

        val upcoming = plannedService.upcoming(principal, ChronoUnit.DAYS.between(today, end).toInt().coerceAtLeast(1), null)
            .filter { !it.date.isAfter(end) && !it.overdue }
        val plannedExpenses = upcoming.filter { it.kind == TransactionKind.EXPENSE }.map { it.amount }.sumMoney()
        val plannedIncome = upcoming.filter { it.kind == TransactionKind.INCOME }.map { it.amount }.sumMoney()

        val projectedSpend = (spentSoFar + plannedExpenses + baseline.multiply(BigDecimal(daysLeft))).money()
        val projectedIncome = (incomeSoFar + plannedIncome).money()
        val lastMonth = spent(inMonth(month.minusMonths(1)))
        val lastYear = spent(inMonth(month.minusYears(1)))
        val recentAverage = (1..3).map { spent(inMonth(month.minusMonths(it.toLong()))) }.sumMoney()
            .divide(BigDecimal(3), 2, RoundingMode.HALF_UP)
        val verdict = when {
            recentAverage.signum() == 0 -> "on"
            projectedSpend > recentAverage.multiply(BigDecimal("1.10")) -> "over"
            projectedSpend < recentAverage.multiply(BigDecimal("0.90")) -> "under"
            else -> "on"
        }
        return ForecastDTO(
            monthStart = start,
            monthEnd = end,
            today = today,
            daysElapsed = daysElapsed,
            daysLeft = daysLeft,
            spentSoFar = spentSoFar,
            incomeSoFar = incomeSoFar,
            plannedExpensesRemaining = plannedExpenses,
            plannedIncomeRemaining = plannedIncome,
            baselineDailyPace = baseline,
            currentDailyPace = currentPace,
            projectedSpend = projectedSpend,
            projectedIncome = projectedIncome,
            projectedNet = (projectedIncome - projectedSpend).money(),
            lastMonthSpend = lastMonth,
            sameMonthLastYearSpend = lastYear,
            verdict = verdict,
        )
    }

    // ----------------------------------------------------------------- helpers

    private fun localDate(t: Transaction): LocalDate = t.date!!.toInstant().atZone(zone).toLocalDate()

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val s = values.sorted()
        val mid = s.size / 2
        return if (s.size % 2 == 0) (s[mid - 1] + s[mid]) / 2 else s[mid]
    }

    companion object {
        private val NOISE = Regex("[\\d\\p{Punct}]+")
        private val SPACES = Regex("\\s+")

        /** A yearly payee seen only twice must cost the same both times, within this share. */
        private const val YEARLY_PAIR_TOLERANCE = 0.05
        private const val MAX_DISMISSALS = 1000

        /** Plans that are commitments but not subscriptions: rent and savings. */
        private val NOT_A_SUBSCRIPTION = Regex("\\b(rent|miete|mietzins|housing|wohnen|wohnung|savings|sparen|sparkonto)\\b", RegexOption.IGNORE_CASE)

        /** Lowercase, digits and punctuation stripped, first three words — the identity of a payee. */
        fun normalise(text: String): String =
            text.lowercase().replace(NOISE, " ").replace(SPACES, " ").trim().split(' ').take(3).joinToString(" ")
    }
}
