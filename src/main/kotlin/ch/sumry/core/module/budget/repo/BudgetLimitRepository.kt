package ch.sumry.core.module.budget.repo

import ch.sumry.core.module.budget.model.BudgetLimit
import org.springframework.data.jpa.repository.JpaRepository
import java.time.LocalDate
import java.util.*

interface BudgetLimitRepository : JpaRepository<BudgetLimit, UUID> {
    fun findByBudget_IdOrderByValidFromAsc(budgetId: UUID): List<BudgetLimit>
    fun findByBudget_IdAndValidFrom(budgetId: UUID, validFrom: LocalDate): BudgetLimit?
}
