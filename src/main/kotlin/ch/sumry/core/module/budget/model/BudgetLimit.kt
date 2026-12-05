package ch.sumry.core.module.budget.model

import jakarta.persistence.*
import java.math.BigDecimal
import java.time.LocalDate
import java.util.*

/** A budget's limit from [validFrom] on, so past periods keep the limit they had. */
@Entity
@Table(name = "budget_limits")
class BudgetLimit(
    @Id
    @GeneratedValue
    val id: UUID? = null,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "budget_id", nullable = false)
    var budget: Budget? = null,

    @Column(precision = 14, scale = 2, nullable = false)
    var amount: BigDecimal = BigDecimal.ZERO,

    @Column(name = "valid_from", nullable = false)
    var validFrom: LocalDate = LocalDate.now(),
)
