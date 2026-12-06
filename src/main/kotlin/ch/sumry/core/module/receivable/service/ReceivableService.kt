package ch.sumry.core.module.receivable.service

import ch.sumry.core.exception.RequestException
import ch.sumry.core.module.receivable.dto.*
import ch.sumry.core.module.receivable.model.Receivable
import ch.sumry.core.module.receivable.model.ReceivableAlias
import ch.sumry.core.module.receivable.model.normaliseAlias
import ch.sumry.core.module.receivable.model.payerFragment
import ch.sumry.core.module.receivable.model.ReceivableRule
import ch.sumry.core.module.receivable.model.ReceivableSettlement
import ch.sumry.core.module.receivable.model.personKey
import ch.sumry.core.module.receivable.repo.ReceivableAliasRepository
import ch.sumry.core.module.receivable.repo.ReceivableRepository
import ch.sumry.core.module.receivable.repo.ReceivableRuleRepository
import ch.sumry.core.module.receivable.repo.ReceivableSettlementRepository
import ch.sumry.core.module.rule.model.MatchType
import ch.sumry.core.module.transaction.dto.TransactionReceivableDTO
import ch.sumry.core.module.transaction.model.Transaction
import ch.sumry.core.module.transaction.repo.TransactionRepository
import ch.sumry.core.module.user.repo.UserRepository
import ch.sumry.core.types.TransactionKind
import ch.sumry.core.types.money
import ch.sumry.core.types.orZero
import ch.sumry.core.types.sumMoney
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.*

/**
 * Expected repayments: the part of an expense someone else pays back, and the incoming
 * money that settles it.
 *
 * The service is the only writer of `transactions.reimbursable` and `transactions.repayment`;
 * after every change it recomputes them from the receivables and settlements, so the own
 * amount every report sums can never drift from what is recorded here.
 *
 * Every public method takes the acting user's id and refuses anything that user does not own.
 * The import calls the `userId` methods directly ([ruleFor], [suggestionsForIncoming],
 * [create], [settle]).
 */
@Service
class ReceivableService(
    private val receivables: ReceivableRepository,
    private val settlements: ReceivableSettlementRepository,
    private val rules: ReceivableRuleRepository,
    private val aliases: ReceivableAliasRepository,
    private val transactions: TransactionRepository,
    private val users: UserRepository,
) {
    private val zone: ZoneId = ZoneId.systemDefault()

    // ------------------------------------------------------------------ reading

    @Transactional(readOnly = true)
    fun list(userId: UUID, status: String?): ReceivableListDTO {
        val wanted = (status ?: "open").lowercase()
        if (wanted !in setOf("open", "settled", "all")) {
            throw RequestException(HttpStatus.BAD_REQUEST, "status must be open, settled or all")
        }
        val all = receivables.findByUser_IdOrderByCreatedAtDesc(userId)
        val paid = settlementsOf(all)
        val items = all.map { toDto(it, paid[it.id].orEmpty()) }
        val open = all.filter { openOf(it, paid[it.id].orEmpty()).signum() > 0 }
        fun openInBase(r: Receivable) = openOf(r, paid[r.id].orEmpty()).multiply(r.transaction!!.fxRate).money()
        val people = open.groupBy { it.personKey }.map { (_, rs) ->
            PersonOpenDTO(
                person = rs.minBy { it.createdAt }.person,
                open = rs.map { openInBase(it) }.sumMoney(),
                count = rs.size,
            )
        }.sortedByDescending { it.open }
        return ReceivableListDTO(
            totalOpen = open.map { openInBase(it) }.sumMoney(),
            people = people,
            items = items.filter {
                when (wanted) {
                    "open" -> it.status == OPEN
                    "settled" -> it.status == SETTLED
                    else -> true
                }
            },
        )
    }

    @Transactional(readOnly = true)
    fun get(userId: UUID, id: UUID): ReceivableDTO = toDto(ownedReceivable(id, userId))

    /** The receivables on each of [txs], for the transaction responses. Only queries for rows that have any. */
    @Transactional(readOnly = true)
    fun briefsFor(txs: Collection<Transaction>): Map<UUID, List<TransactionReceivableDTO>> {
        val ids = txs.filter { it.reimbursable.signum() > 0 }.mapNotNull { it.id }
        if (ids.isEmpty()) return emptyMap()
        val rs = receivables.findByTransaction_IdIn(ids)
        val paid = settlementsOf(rs)
        return rs.sortedBy { it.createdAt }.groupBy { it.transaction!!.id!! }.mapValues { (_, list) ->
            list.map { TransactionReceivableDTO(it.id!!, it.person, it.amount, openOf(it, paid[it.id].orEmpty())) }
        }
    }

    // ------------------------------------------------------------ receivables

    /** Marks part of an expense as owed by [person]: [amount], or [share] of the whole, or all that is unclaimed. */
    @Transactional
    fun create(
        userId: UUID,
        transactionId: UUID,
        person: String,
        amount: BigDecimal? = null,
        share: BigDecimal? = null,
        note: String? = null,
    ): ReceivableDTO {
        val tx = ownedTransaction(transactionId, userId)
        return toDto(createFor(userId, tx, person, amount, share, note), emptyList())
    }

    /** [create] for a transaction already loaded and checked by the caller (booking in the same DB transaction). */
    @Transactional
    fun createFor(
        userId: UUID,
        tx: Transaction,
        person: String,
        amount: BigDecimal?,
        share: BigDecimal?,
        note: String? = null,
    ): Receivable {
        if (tx.userAccount?.user?.id != userId) throw RequestException(HttpStatus.FORBIDDEN, "Access denied")
        if (tx.effectiveKind() != TransactionKind.EXPENSE) {
            throw RequestException(HttpStatus.BAD_REQUEST, "Only an expense can be paid back; this transaction is ${tx.effectiveKind()}")
        }
        val name = cleanPerson(person)
        val total = tx.amount.orZero().money()
        val unclaimed = (total - tx.reimbursable).money()
        val value = when {
            amount != null && share != null -> throw RequestException(HttpStatus.BAD_REQUEST, "Give amount or share, not both")
            amount != null -> amount.money()
            share != null -> total.multiply(validShare(share)).money()
            else -> unclaimed
        }
        if (unclaimed.signum() <= 0) {
            throw RequestException(HttpStatus.CONFLICT, "All ${fmt(total)} of this expense is already expected back")
        }
        if (value.signum() <= 0) throw RequestException(HttpStatus.BAD_REQUEST, "amount must be positive")
        if (value > unclaimed) {
            throw RequestException(
                HttpStatus.CONFLICT,
                "Only ${fmt(unclaimed)} of this ${fmt(total)} expense is still unclaimed; ${fmt(value)} is too much",
            )
        }
        val saved = receivables.save(
            Receivable(
                user = users.getReferenceById(userId),
                transaction = tx,
                person = displayName(userId, name),
                personKey = personKey(name),
                amount = value,
                note = note?.trim()?.takeIf { it.isNotEmpty() }?.take(500),
            )
        )
        syncReimbursable(tx)
        return saved
    }

    @Transactional
    fun update(userId: UUID, id: UUID, dto: ReceivableUpdateDTO): ReceivableDTO {
        val r = ownedReceivable(id, userId)
        val tx = r.transaction!!
        dto.person?.let {
            val name = cleanPerson(it)
            if (personKey(name) == r.personKey) {
                r.person = name
            } else {
                r.person = displayName(userId, name)
                r.personKey = personKey(name)
            }
        }
        dto.amount?.let {
            val value = it.money()
            val settled = settledOf(r)
            if (value.signum() <= 0) throw RequestException(HttpStatus.BAD_REQUEST, "amount must be positive")
            if (value < settled) {
                throw RequestException(HttpStatus.CONFLICT, "${fmt(settled)} is already paid back; the amount can't go below that")
            }
            val unclaimed = (tx.amount.orZero() - tx.reimbursable + r.amount).money()
            if (value > unclaimed) {
                throw RequestException(
                    HttpStatus.CONFLICT,
                    "Only ${fmt(unclaimed)} of this ${fmt(tx.amount.orZero())} expense can be expected back; ${fmt(value)} is too much",
                )
            }
            r.amount = value
        }
        dto.note?.let { r.note = it.trim().takeIf { n -> n.isNotEmpty() }?.take(500) }
        receivables.save(r)
        syncReimbursable(tx)
        return toDto(r)
    }

    /** Removes a receivable and its settlements; the incoming money they used counts as income again. */
    @Transactional
    fun delete(userId: UUID, id: UUID) = removeReceivables(listOf(ownedReceivable(id, userId)))

    // -------------------------------------------------------------- settling

    /**
     * Records paybacks. With [SettleDTO.transactionId] the money came in on that transaction
     * (income or a transfer in) and that part of it stops counting as income; without it the
     * receivable was settled outside Sumry (forgiven, cash) and nothing is booked.
     * A [SettleDTO.deposit] is booked by [ReceivableBookingService], never here.
     */
    @Transactional
    fun settle(userId: UUID, dto: SettleDTO): List<ReceivableDTO> {
        if (dto.deposit != null) throw RequestException(HttpStatus.BAD_REQUEST, "A deposit must be booked through the booking service")
        val planned = plan(userId, dto.allocations)
        val incoming = dto.transactionId?.let { ownedTransaction(it, userId) }
        if (incoming != null && incoming.effectiveKind() !in INCOMING) {
            throw RequestException(HttpStatus.BAD_REQUEST, "The paying transaction must be incoming (income or a transfer in), not ${incoming.effectiveKind()}")
        }
        if (incoming != null) {
            planned.forEach { p ->
                if (!incoming.currency.equals(p.currency, ignoreCase = true)) {
                    throw RequestException(
                        HttpStatus.BAD_REQUEST,
                        "The receivable is in ${p.currency} but the incoming transaction is in ${incoming.currency}",
                    )
                }
            }
            val available = (incoming.amount.orZero() - incoming.repayment).money()
            val asked = planned.map { it.amount }.sumMoney()
            if (asked > available) {
                throw RequestException(
                    HttpStatus.CONFLICT,
                    "The incoming ${fmt(incoming.amount.orZero())} has only ${fmt(available)} left to allocate; ${fmt(asked)} asked",
                )
            }
        }
        val date = incoming?.date?.let { localDate(it) } ?: dto.date ?: LocalDate.now()
        return record(userId, planned, incoming, date, dto.note, booked = false)
    }

    /** One allocation checked against what is still open. */
    class PlannedSettlement(val receivable: Receivable, val amount: BigDecimal) {
        val currency: String get() = receivable.transaction!!.currency
    }

    /** Checks [allocations] (owned, open, not over-paid, each receivable once) and fills in default amounts. */
    @Transactional(readOnly = true)
    fun plan(userId: UUID, allocations: List<SettleAllocationDTO>): List<PlannedSettlement> {
        if (allocations.isEmpty()) throw RequestException(HttpStatus.BAD_REQUEST, "allocations must not be empty")
        if (allocations.map { it.receivableId }.toSet().size != allocations.size) {
            throw RequestException(HttpStatus.BAD_REQUEST, "Each receivable may appear only once in allocations")
        }
        return allocations.map { a ->
            val r = ownedReceivable(a.receivableId, userId)
            val open = openOf(r)
            if (open.signum() <= 0) throw RequestException(HttpStatus.CONFLICT, "The receivable from ${r.person} is already settled")
            val value = a.amount?.money() ?: open
            if (value.signum() <= 0) throw RequestException(HttpStatus.BAD_REQUEST, "amount must be positive")
            if (value > open) {
                throw RequestException(HttpStatus.CONFLICT, "Only ${fmt(open)} is open from ${r.person}; ${fmt(value)} is too much")
            }
            PlannedSettlement(r, value)
        }
    }

    /**
     * Settles [planned] against [incomingId], an income transaction the caller has just booked
     * for exactly this money. The settlements are marked booked, and no payer alias is learnt
     * (the note is ours, not the bank's).
     */
    @Transactional
    fun settleBooked(userId: UUID, planned: List<PlannedSettlement>, incomingId: UUID, date: LocalDate, note: String?): List<ReceivableDTO> =
        record(userId, planned, ownedTransaction(incomingId, userId), date, note, booked = true)

    private fun record(
        userId: UUID,
        planned: List<PlannedSettlement>,
        incoming: Transaction?,
        date: LocalDate,
        note: String?,
        booked: Boolean,
    ): List<ReceivableDTO> {
        val text = note?.trim()?.takeIf { it.isNotEmpty() }?.take(500)
        planned.forEach { p ->
            settlements.save(ReceivableSettlement(receivable = p.receivable, transaction = incoming, amount = p.amount, date = date, note = text, booked = booked))
        }
        settlements.flush()
        incoming?.let {
            syncRepayment(it)
            val people = planned.map { p -> p.receivable.personKey }.toSet()
            if (!booked && people.size == 1) learnAlias(userId, people.single(), it.description)
        }
        return planned.map { toDto(it.receivable) }
    }

    /** The newest income transaction that paid a receivable back, for the default repayment category. */
    @Transactional(readOnly = true)
    fun lastRepaymentIncome(userId: UUID): Transaction? =
        settlements.findByReceivable_User_IdAndTransactionIsNotNull(userId)
            .filter { it.transaction!!.effectiveKind() == TransactionKind.INCOME }
            .maxWithOrNull(compareBy<ReceivableSettlement> { it.transaction!!.date }.thenBy { it.createdAt })
            ?.transaction

    /** [settle] with each receivable's whole open amount — the import's "settle these with that row". */
    @Transactional
    fun settleAll(userId: UUID, transactionId: UUID?, receivableIds: Collection<UUID>, note: String? = null): List<ReceivableDTO> =
        settle(userId, SettleDTO(transactionId, receivableIds.map { SettleAllocationDTO(it) }, note))

    // ------------------------------------------------------------------ people

    /** Every person the user has receivables, rules or aliases for, with their payer aliases. */
    @Transactional(readOnly = true)
    fun people(userId: UUID): List<PersonAliasesDTO> {
        val names = LinkedHashMap<String, String>()
        receivables.findByUser_IdOrderByCreatedAtDesc(userId).sortedBy { it.createdAt }.forEach { names.putIfAbsent(it.personKey, it.person) }
        rules.findByUser_IdOrderByCreatedAtAsc(userId).forEach { names.putIfAbsent(personKey(it.person), it.person) }
        val byPerson = aliases.findByUser_Id(userId).sortedBy { it.createdAt }.groupBy { it.personKey }
        byPerson.keys.forEach { names.putIfAbsent(it, it) }
        return names.map { (key, person) -> PersonAliasesDTO(person, byPerson[key].orEmpty().map { it.alias }) }
            .sortedBy { it.person.lowercase() }
    }

    /** Replaces the payer aliases of [person]. An alias already used by someone else is refused. */
    @Transactional
    fun setAliases(userId: UUID, person: String, wanted: List<String>): PersonAliasesDTO {
        val name = cleanPerson(person)
        val key = personKey(name)
        val clean = wanted.map { normaliseAlias(it) }.filter { it.isNotEmpty() }.distinct()
        clean.forEach {
            if (it.length < 3) throw RequestException(HttpStatus.BAD_REQUEST, "Alias '$it' is too short (at least 3 characters)")
            if (it.length > 100) throw RequestException(HttpStatus.BAD_REQUEST, "Alias is longer than 100 characters")
            val other = aliases.findByUser_IdAndAlias(userId, it)
            if (other != null && other.personKey != key) {
                throw RequestException(HttpStatus.CONFLICT, "Alias '$it' already belongs to ${displayName(userId, other.personKey)}")
            }
        }
        val current = aliases.findByUser_IdAndPersonKey(userId, key)
        aliases.deleteAll(current.filter { it.alias !in clean })
        aliases.flush()
        val kept = current.map { it.alias }.toSet()
        clean.filter { it !in kept }.forEach {
            aliases.save(ReceivableAlias(user = users.getReferenceById(userId), personKey = key, alias = it, source = "MANUAL"))
        }
        return PersonAliasesDTO(displayName(userId, name), clean)
    }

    /** Remembers who paid: the payer part of [description] now means [key]. Never steals another person's alias. */
    private fun learnAlias(userId: UUID, key: String, description: String?) {
        val fragment = payerFragment(description) ?: return
        if (aliases.findByUser_IdAndAlias(userId, fragment) != null) return
        aliases.save(ReceivableAlias(user = users.getReferenceById(userId), personKey = key, alias = fragment, source = "AUTO"))
    }

    /** What [deleteSettlement] undid. */
    data class UndoneSettlement(val transactionId: UUID?, val amount: BigDecimal, val booked: Boolean)

    /**
     * Undoes one settlement: the receivable is open again, the money counts as income again.
     * A booked settlement's money is taken back out by [ReceivableBookingService].
     */
    @Transactional
    fun deleteSettlement(userId: UUID, id: UUID): UndoneSettlement {
        val s = settlements.findById(id).orElseThrow { RequestException(HttpStatus.NOT_FOUND, "Settlement not found") }
        if (s.receivable?.user?.id != userId) throw RequestException(HttpStatus.FORBIDDEN, "Access denied")
        val tx = s.transaction
        val undone = UndoneSettlement(tx?.id, s.amount.money(), s.booked)
        settlements.delete(s)
        settlements.flush()
        tx?.let { syncRepayment(it) }
        return undone
    }

    // ----------------------------------------------------- transaction hooks

    /**
     * Called before [tx] is deleted: its receivables (with their settlements) go with it,
     * and settlements it paid are undone so those receivables are open again.
     */
    @Transactional
    fun detach(tx: Transaction) {
        val id = tx.id ?: return
        val own = receivables.findByTransaction_Id(id)
        if (own.isNotEmpty()) removeReceivables(own)
        val paid = settlements.findByTransaction_Id(id)
        if (paid.isNotEmpty()) {
            settlements.deleteAll(paid)
            settlements.flush()
            syncRepayment(tx)
        }
    }

    /**
     * Refuses an edit of [tx] that would leave its receivables or settlements meaningless:
     * an amount below what is claimed, a change of kind, or a move to another currency.
     */
    fun checkEdit(tx: Transaction, amount: BigDecimal, kind: TransactionKind, currency: String) {
        val claimed = tx.reimbursable
        val repaid = tx.repayment
        if (claimed.signum() > 0) {
            if (kind != TransactionKind.EXPENSE) {
                throw RequestException(HttpStatus.CONFLICT, "${fmt(claimed)} of this expense is expected back from others; remove those receivables before making it income")
            }
            if (amount < claimed) {
                throw RequestException(HttpStatus.CONFLICT, "${fmt(claimed)} of this expense is expected back; the amount can't go below that. Lower or remove the receivables first")
            }
        }
        if (repaid.signum() > 0) {
            if (kind != tx.effectiveKind()) {
                throw RequestException(HttpStatus.CONFLICT, "${fmt(repaid)} of this transaction settled receivables; undo those settlements before changing its kind")
            }
            if (amount < repaid) {
                throw RequestException(HttpStatus.CONFLICT, "${fmt(repaid)} of this transaction settled receivables; the amount can't go below that. Undo settlements first")
            }
        }
        if ((claimed.signum() > 0 || repaid.signum() > 0) && !currency.equals(tx.currency, ignoreCase = true)) {
            throw RequestException(HttpStatus.CONFLICT, "This transaction has receivables or settlements in ${tx.currency}; it can't move to a ${currency} account")
        }
    }

    /** Transfers are rewritten from scratch on edit, which would drop settlements on their legs. */
    fun checkTransferRewrite(legs: Collection<Transaction>) {
        if (legs.any { it.repayment.signum() > 0 || it.reimbursable.signum() > 0 }) {
            throw RequestException(HttpStatus.CONFLICT, "This transfer settled receivables; undo those settlements before editing it")
        }
    }

    // -------------------------------------------------------------------- rules

    @Transactional(readOnly = true)
    fun listRules(userId: UUID): List<ReceivableRuleDTO> = rules.findByUser_IdOrderByCreatedAtAsc(userId).map { toDto(it) }

    @Transactional
    fun createRule(userId: UUID, dto: ReceivableRuleCreateDTO): ReceivableRuleDTO {
        validatePattern(dto.pattern, dto.matchType)
        val name = cleanPerson(dto.person)
        val rule = ReceivableRule(
            user = users.getReferenceById(userId),
            pattern = dto.pattern.trim(),
            matchType = dto.matchType,
            person = displayName(userId, name),
            share = validShare(dto.share),
            isActive = dto.active,
        )
        return toDto(rules.save(rule))
    }

    @Transactional
    fun updateRule(userId: UUID, id: UUID, dto: ReceivableRuleUpdateDTO): ReceivableRuleDTO {
        val rule = ownedRule(id, userId)
        dto.matchType?.let { rule.matchType = it }
        dto.pattern?.let { rule.pattern = it.trim() }
        validatePattern(rule.pattern, rule.matchType)
        dto.person?.let { rule.person = displayName(userId, cleanPerson(it)) }
        dto.share?.let { rule.share = validShare(it) }
        dto.active?.let { rule.isActive = it }
        return toDto(rules.save(rule))
    }

    @Transactional
    fun deleteRule(userId: UUID, id: UUID) = rules.delete(ownedRule(id, userId))

    @Transactional(readOnly = true)
    fun testRule(userId: UUID, description: String?): ReceivableRuleTestDTO {
        val rule = firstRule(userId, description)
        return ReceivableRuleTestDTO(rule?.let { toDto(it) }, rule?.person, rule?.share)
    }

    /** The active rule for a note, without counting a hit — for previews (the import). */
    @Transactional(readOnly = true)
    fun ruleFor(userId: UUID, description: String?): RuleMatch? =
        firstRule(userId, description)?.let { RuleMatch(it.id!!, it.person, it.share) }

    /** [ruleFor] with the claimed amount worked out: [amount] × the rule's share, in cents. */
    @Transactional(readOnly = true)
    fun repayFor(userId: UUID, description: String?, amount: BigDecimal): RepayMatch? {
        val rule = ruleFor(userId, description) ?: return null
        return RepayMatch(rule.person, amount.abs().multiply(rule.share).money(), rule.ruleId)
    }

    /** Applies the first matching rule to a freshly booked expense and counts the hit. */
    @Transactional
    fun applyRules(userId: UUID, tx: Transaction): Receivable? {
        if (tx.effectiveKind() != TransactionKind.EXPENSE || tx.reimbursable.signum() > 0) return null
        val rule = firstRule(userId, tx.description) ?: return null
        val created = createFor(userId, tx, rule.person, amount = null, share = rule.share)
        rule.hits += 1
        rules.save(rule)
        return created
    }

    private fun firstRule(userId: UUID, description: String?): ReceivableRule? =
        rules.findByUser_IdOrderByCreatedAtAsc(userId).firstOrNull { it.matches(description) }

    // -------------------------------------------------------------- suggestions

    /**
     * Incoming transactions of the last [days] days that look like a repayment: their unused
     * amount equals one open receivable, all open receivables of one person, or up to three of
     * them. Older incoming money claims its match first, so two equal paybacks get two
     * different receivables.
     */
    @Transactional(readOnly = true)
    fun suggestions(userId: UUID, days: Int): List<ReceivableSuggestionDTO> {
        if (days !in 1..366) throw RequestException(HttpStatus.BAD_REQUEST, "days must be between 1 and 366")
        val pool = openItems(userId).toMutableList()
        if (pool.isEmpty()) return emptyList()
        val known = aliasMap(userId)
        val since = LocalDate.now().minusDays(days.toLong())
        val incoming = transactions.findByUserAccount_User_Id(userId)
            .filter { it.effectiveKind() in INCOMING && it.date != null && !localDate(it.date!!).isBefore(since) }
            .filter { (it.amount.orZero() - it.repayment).signum() > 0 }
            .sortedWith(compareBy<Transaction> { it.date }.thenBy { it.id })
        val out = ArrayList<ReceivableSuggestionDTO>()
        for (tx in incoming) {
            val remaining = (tx.amount.orZero() - tx.repayment).money()
            val found = match(pool, remaining, localDate(tx.date!!), tx.description, tx.currency, known) ?: continue
            pool.removeAll(found.items.toSet())
            out += suggestion(tx.id, localDate(tx.date!!), tx.description, remaining, found)
        }
        return out.sortedByDescending { it.date }
    }

    /** The import's question for one statement row: does this incoming amount repay something? */
    @Transactional(readOnly = true)
    fun suggestionsForIncoming(
        userId: UUID,
        amount: BigDecimal,
        date: LocalDate,
        description: String?,
        currency: String? = null,
        taken: Set<UUID> = emptySet(),
    ): ReceivableSuggestionDTO? {
        val value = amount.abs().money()
        if (value.signum() <= 0) return null
        val pool = openItems(userId).filter { it.receivable.id !in taken }
        val found = match(pool, value, date, description, currency, aliasMap(userId)) ?: return null
        return suggestion(null, date, description, value, found)
    }

    private data class OpenItem(
        val receivable: Receivable,
        val open: BigDecimal,
        val expenseDate: LocalDate,
        val currency: String,
        val label: String,
    )

    private data class Option(val items: List<OpenItem>, val nameHit: Boolean) {
        val total: BigDecimal get() = items.map { it.open }.sumMoney()
        val latest: LocalDate get() = items.maxOf { it.expenseDate }
    }

    private fun openItems(userId: UUID): List<OpenItem> {
        val all = receivables.findByUser_IdOrderByCreatedAtDesc(userId)
        val paid = settlementsOf(all)
        return all.mapNotNull { r ->
            val open = openOf(r, paid[r.id].orEmpty())
            val tx = r.transaction!!
            if (open.signum() <= 0 || tx.date == null) null
            else OpenItem(r, open, localDate(tx.date!!), tx.currency, tx.description ?: tx.category?.label ?: "expense")
        }
    }

    private fun aliasMap(userId: UUID): Map<String, List<String>> =
        aliases.findByUser_Id(userId).groupBy({ it.personKey }, { it.alias })

    private fun match(
        pool: List<OpenItem>,
        amount: BigDecimal,
        date: LocalDate,
        description: String?,
        currency: String?,
        known: Map<String, List<String>>,
    ): Option? {
        val candidates = pool.filter {
            !it.expenseDate.isAfter(date) && (currency == null || it.currency.equals(currency, ignoreCase = true))
        }
        if (candidates.isEmpty()) return null
        val text = normaliseAlias(description ?: "")
        fun named(key: String) = mentions(text, normaliseAlias(key)) || known[key].orEmpty().any { mentions(text, it) }
        fun option(items: List<OpenItem>) = Option(items, named(items.first().receivable.personKey))

        val options = ArrayList<Option>()
        candidates.filter { it.open.compareTo(amount) == 0 }.forEach { options += option(listOf(it)) }
        for ((_, items) in candidates.groupBy { it.receivable.personKey }) {
            if (items.size < 2) continue
            if (items.map { it.open }.sumMoney().compareTo(amount) == 0) options += option(items)
            val recent = items.sortedByDescending { it.expenseDate }.take(MAX_SUBSET_POOL)
            for (i in recent.indices) for (j in i + 1 until recent.size) {
                val two = recent[i].open + recent[j].open
                if (two.compareTo(amount) == 0) options += option(listOf(recent[i], recent[j]))
                if (two >= amount) continue
                for (k in j + 1 until recent.size) {
                    if ((two + recent[k].open).compareTo(amount) == 0) options += option(listOf(recent[i], recent[j], recent[k]))
                }
            }
        }
        // Best: the payer is named; then the fewest items; then the most recent expense.
        return options.maxWithOrNull(
            compareBy<Option> { it.nameHit }.thenByDescending { it.items.size }.thenBy { it.latest }
        )
    }

    private fun suggestion(transactionId: UUID?, date: LocalDate, description: String?, amount: BigDecimal, found: Option): ReceivableSuggestionDTO {
        val first = found.items.minBy { it.receivable.createdAt }
        val person = found.items.map { it.receivable }.minBy { it.createdAt }.person
        val label = if (found.items.size == 1) {
            "Repayment for ${first.label} ${first.expenseDate.format(LABEL_DATE)}?"
        } else {
            "Repayment for ${found.items.size} expenses from $person?"
        }
        return ReceivableSuggestionDTO(
            transactionId = transactionId,
            date = date,
            description = description,
            amount = amount,
            person = person,
            receivableIds = found.items.sortedBy { it.expenseDate }.map { it.receivable.id!! },
            total = found.total,
            label = label,
            confidence = if (found.nameHit) "high" else "medium",
        )
    }

    /** [needle] as whole words in the normalised note ("twint von mama ghazel" mentions "mama"). */
    private fun mentions(text: String, needle: String): Boolean =
        needle.isNotBlank() && " $text ".contains(" $needle ")

    // ----------------------------------------------------------------- helpers

    private fun removeReceivables(rs: List<Receivable>) {
        val paid = settlements.findByReceivable_IdIn(rs.mapNotNull { it.id })
        val incoming = paid.mapNotNull { it.transaction }.distinctBy { it.id }
        val expenses = rs.mapNotNull { it.transaction }.distinctBy { it.id }
        settlements.deleteAll(paid)
        settlements.flush()
        receivables.deleteAll(rs)
        receivables.flush()
        incoming.forEach { syncRepayment(it) }
        expenses.forEach { syncReimbursable(it) }
    }

    private fun syncReimbursable(tx: Transaction) {
        receivables.flush()
        tx.reimbursable = receivables.sumForTransaction(tx.id!!).money()
        transactions.save(tx)
    }

    private fun syncRepayment(tx: Transaction) {
        settlements.flush()
        tx.repayment = settlements.sumForTransaction(tx.id!!).money()
        transactions.save(tx)
    }

    private fun settlementsOf(rs: Collection<Receivable>): Map<UUID?, List<ReceivableSettlement>> {
        if (rs.isEmpty()) return emptyMap()
        return settlements.findByReceivable_IdIn(rs.mapNotNull { it.id }).groupBy { it.receivable?.id }
    }

    private fun settledOf(r: Receivable): BigDecimal = settlementsOf(listOf(r))[r.id].orEmpty().map { it.amount }.sumMoney()

    private fun openOf(r: Receivable): BigDecimal = (r.amount - settledOf(r)).money()

    private fun openOf(r: Receivable, paid: List<ReceivableSettlement>): BigDecimal =
        (r.amount - paid.map { it.amount }.sumMoney()).money()

    private fun ownedTransaction(id: UUID, userId: UUID): Transaction {
        val tx = transactions.findById(id).orElseThrow { RequestException(HttpStatus.NOT_FOUND, "Transaction not found") }
        if (tx.userAccount?.user?.id != userId) throw RequestException(HttpStatus.FORBIDDEN, "Access denied")
        return tx
    }

    private fun ownedReceivable(id: UUID, userId: UUID): Receivable {
        val r = receivables.findById(id).orElseThrow { RequestException(HttpStatus.NOT_FOUND, "Receivable not found") }
        if (r.user?.id != userId) throw RequestException(HttpStatus.FORBIDDEN, "Access denied")
        return r
    }

    private fun ownedRule(id: UUID, userId: UUID): ReceivableRule {
        val rule = rules.findById(id).orElseThrow { RequestException(HttpStatus.NOT_FOUND, "Rule not found") }
        if (rule.user?.id != userId) throw RequestException(HttpStatus.FORBIDDEN, "Access denied")
        return rule
    }

    /** The spelling this person was first written with, so "mama" joins "Mama". */
    private fun displayName(userId: UUID, name: String): String {
        val key = personKey(name)
        return receivables.findFirstByUser_IdAndPersonKeyOrderByCreatedAtAsc(userId, key)?.person
            ?: rules.findByUser_IdOrderByCreatedAtAsc(userId).firstOrNull { personKey(it.person) == key }?.person
            ?: name
    }

    private fun cleanPerson(person: String): String {
        val name = person.trim().replace(Regex("\\s+"), " ")
        if (name.isEmpty()) throw RequestException(HttpStatus.BAD_REQUEST, "person must not be blank")
        if (name.length > 100) throw RequestException(HttpStatus.BAD_REQUEST, "person must be at most 100 characters")
        return name
    }

    private fun validShare(share: BigDecimal): BigDecimal {
        if (share.signum() <= 0 || share > BigDecimal.ONE) throw RequestException(HttpStatus.BAD_REQUEST, "share must be above 0 and at most 1")
        if (share.stripTrailingZeros().scale() > 4) throw RequestException(HttpStatus.BAD_REQUEST, "share has at most 4 decimals")
        return share
    }

    private fun validatePattern(pattern: String, type: MatchType) {
        if (pattern.isBlank()) throw RequestException(HttpStatus.BAD_REQUEST, "pattern must not be blank")
        if (pattern.length > 255) throw RequestException(HttpStatus.BAD_REQUEST, "pattern must be at most 255 characters")
        if (type == MatchType.REGEX) {
            runCatching { Regex(pattern) }.onFailure {
                throw RequestException(HttpStatus.BAD_REQUEST, "Invalid regular expression: ${it.message}")
            }
        }
    }

    private fun localDate(d: Date): LocalDate = d.toInstant().atZone(zone).toLocalDate()

    private fun fmt(v: BigDecimal): String = v.money().toPlainString()

    private fun toDto(r: Receivable): ReceivableDTO = toDto(r, settlementsOf(listOf(r))[r.id].orEmpty())

    private fun toDto(r: Receivable, paid: List<ReceivableSettlement>): ReceivableDTO {
        val tx = r.transaction!!
        val settled = paid.map { it.amount }.sumMoney()
        val open = (r.amount - settled).money()
        return ReceivableDTO(
            id = r.id!!,
            transactionId = tx.id!!,
            person = r.person,
            amount = r.amount.money(),
            settled = settled,
            open = open,
            status = if (open.signum() > 0) OPEN else SETTLED,
            note = r.note,
            createdAt = r.createdAt,
            transaction = ReceivableTransactionDTO(
                id = tx.id!!,
                date = tx.date,
                description = tx.description,
                amount = tx.amount.orZero().money(),
                categoryLabel = tx.category?.label,
                accountId = tx.userAccount?.id,
                accountName = tx.userAccount?.accountName,
                currency = tx.currency,
            ),
            settlements = paid.sortedBy { it.createdAt }.map {
                val incoming = it.transaction
                SettlementDTO(
                    id = it.id!!,
                    transactionId = incoming?.id,
                    amount = it.amount.money(),
                    date = it.date,
                    note = it.note,
                    booked = it.booked,
                    accountName = incoming?.userAccount?.accountName,
                    categoryLabel = incoming?.category?.label,
                )
            },
        )
    }

    private fun toDto(r: ReceivableRule) = ReceivableRuleDTO(
        id = r.id!!,
        pattern = r.pattern,
        matchType = r.matchType,
        person = r.person,
        share = r.share.stripTrailingZeros().let { if (it.scale() < 0) it.setScale(0) else it },
        active = r.isActive,
        hits = r.hits,
    )

    companion object {
        const val OPEN = "OPEN"
        const val SETTLED = "SETTLED"
        private val INCOMING = setOf(TransactionKind.INCOME, TransactionKind.TRANSFER_IN)
        private const val MAX_SUBSET_POOL = 25
        private val LABEL_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
    }
}
