package ch.sumry.core.module.receivable.repo

import ch.sumry.core.module.receivable.model.Receivable
import ch.sumry.core.module.receivable.model.ReceivableRule
import ch.sumry.core.module.receivable.model.ReceivableSettlement
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import java.math.BigDecimal
import java.util.*

interface ReceivableRepository : JpaRepository<Receivable, UUID> {
    fun findByUser_IdOrderByCreatedAtDesc(userId: UUID): List<Receivable>
    fun findByTransaction_Id(transactionId: UUID): List<Receivable>
    fun findByTransaction_IdIn(transactionIds: Collection<UUID>): List<Receivable>
    fun findFirstByUser_IdAndPersonKeyOrderByCreatedAtAsc(userId: UUID, personKey: String): Receivable?

    @Query("SELECT COALESCE(SUM(r.amount), 0) FROM Receivable r WHERE r.transaction.id = :transactionId")
    fun sumForTransaction(transactionId: UUID): BigDecimal
}

interface ReceivableSettlementRepository : JpaRepository<ReceivableSettlement, UUID> {
    fun findByReceivable_IdIn(receivableIds: Collection<UUID>): List<ReceivableSettlement>
    fun findByTransaction_Id(transactionId: UUID): List<ReceivableSettlement>
    fun findByReceivable_User_IdAndTransactionIsNotNull(userId: UUID): List<ReceivableSettlement>

    @Query("SELECT COALESCE(SUM(s.amount), 0) FROM ReceivableSettlement s WHERE s.transaction.id = :transactionId")
    fun sumForTransaction(transactionId: UUID): BigDecimal
}

interface ReceivableRuleRepository : JpaRepository<ReceivableRule, UUID> {
    fun findByUser_IdOrderByCreatedAtAsc(userId: UUID): List<ReceivableRule>
    fun findFirstByUser_IdAndPersonIgnoreCase(userId: UUID, person: String): ReceivableRule?
}

interface ReceivableAliasRepository : JpaRepository<ch.sumry.core.module.receivable.model.ReceivableAlias, UUID> {
    fun findByUser_Id(userId: UUID): List<ch.sumry.core.module.receivable.model.ReceivableAlias>
    fun findByUser_IdAndPersonKey(userId: UUID, personKey: String): List<ch.sumry.core.module.receivable.model.ReceivableAlias>
    fun findByUser_IdAndAlias(userId: UUID, alias: String): ch.sumry.core.module.receivable.model.ReceivableAlias?
}
