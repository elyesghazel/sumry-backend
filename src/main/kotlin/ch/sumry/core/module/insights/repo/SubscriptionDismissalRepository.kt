package ch.sumry.core.module.insights.repo

import ch.sumry.core.module.insights.model.SubscriptionDismissal
import org.springframework.data.jpa.repository.JpaRepository
import java.util.*

interface SubscriptionDismissalRepository : JpaRepository<SubscriptionDismissal, UUID> {
    fun findByUser_IdOrderByCreatedAtDesc(userId: UUID): List<SubscriptionDismissal>
    fun findByUser_IdAndPayeeKey(userId: UUID, payeeKey: String): SubscriptionDismissal?
    fun countByUser_Id(userId: UUID): Long
}
