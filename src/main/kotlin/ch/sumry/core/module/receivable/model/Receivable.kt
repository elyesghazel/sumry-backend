package ch.sumry.core.module.receivable.model

import ch.sumry.core.module.rule.model.MatchType
import ch.sumry.core.module.transaction.model.Transaction
import ch.sumry.core.module.user.model.User
import jakarta.persistence.*
import java.math.BigDecimal
import java.time.LocalDate
import java.util.*

/** Normalised person name: "  Mama " and "mama" are the same person. */
fun personKey(person: String): String = person.trim().lowercase()

/** Part of one expense that [person] will pay back, in the currency of the expense's account. */
@Entity
@Table(name = "receivables")
class Receivable(
    @Id
    @GeneratedValue
    val id: UUID? = null,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    var user: User? = null,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "transaction_id", nullable = false)
    var transaction: Transaction? = null,

    @Column(nullable = false, length = 100)
    var person: String = "",

    @Column(name = "person_key", nullable = false, length = 100)
    var personKey: String = "",

    @Column(precision = 14, scale = 2, nullable = false)
    var amount: BigDecimal = BigDecimal.ZERO,

    @Column(length = 500)
    var note: String? = null,

    @Column(name = "created_at", nullable = false, updatable = false)
    var createdAt: Date = Date(),
)

/** A payback of (part of) a receivable; [transaction] is the incoming money, null when settled outside Sumry. */
@Entity
@Table(name = "receivable_settlements")
class ReceivableSettlement(
    @Id
    @GeneratedValue
    val id: UUID? = null,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "receivable_id", nullable = false)
    var receivable: Receivable? = null,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "transaction_id")
    var transaction: Transaction? = null,

    @Column(precision = 14, scale = 2, nullable = false)
    var amount: BigDecimal = BigDecimal.ZERO,

    @Column(nullable = false)
    var date: LocalDate = LocalDate.now(),

    @Column(length = 500)
    var note: String? = null,

    /** [transaction] was booked by the settle itself (Mark paid with a deposit account). */
    @Column(nullable = false)
    var booked: Boolean = false,

    @Column(name = "created_at", nullable = false, updatable = false)
    var createdAt: Date = Date(),
)

/** "ALAA ISMAIL is for Mama": marks [share] of a matching new expense as owed by [person]. */
@Entity
@Table(name = "receivable_rules")
class ReceivableRule(
    @Id
    @GeneratedValue
    val id: UUID? = null,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    var user: User? = null,

    @Column(nullable = false)
    var pattern: String = "",

    @Enumerated(EnumType.STRING)
    @Column(name = "match_type", nullable = false, length = 16)
    var matchType: MatchType = MatchType.CONTAINS,

    @Column(nullable = false, length = 100)
    var person: String = "",

    @Column(precision = 5, scale = 4, nullable = false)
    var share: BigDecimal = BigDecimal.ONE,

    @Column(name = "is_active", nullable = false)
    var isActive: Boolean = true,

    @Column(nullable = false)
    var hits: Int = 0,

    @Column(name = "created_at", nullable = false, updatable = false)
    var createdAt: Date = Date(),
) {
    fun matches(description: String?): Boolean =
        isActive && !description.isNullOrBlank() && matchType.matches(pattern, description.trim())
}

/** A normalised payer fragment ("bargellesi claudia") that means [personKey] in incoming notes. */
@Entity
@Table(name = "receivable_aliases")
class ReceivableAlias(
    @Id
    @GeneratedValue
    val id: UUID? = null,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    var user: User? = null,

    @Column(name = "person_key", nullable = false, length = 100)
    var personKey: String = "",

    @Column(nullable = false, length = 100)
    var alias: String = "",

    /** AUTO (learnt from a settlement) or MANUAL. */
    @Column(nullable = false, length = 8)
    var source: String = "AUTO",

    @Column(name = "created_at", nullable = false, updatable = false)
    var createdAt: Date = Date(),
)

private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
private val TWINT_PAYER = Regex("twint\\s+von\\s+telefon[- ]?nr\\.?[\\s+\\d•*x]*(.+)", RegexOption.IGNORE_CASE)
private val NOISE_WORDS = setOf(
    "twint", "von", "an", "telefon", "nr", "gutschrift", "überweisung", "ueberweisung", "zahlung",
    "auftrag", "eingang", "credit", "transfer", "from", "payment", "sender", "mitteilung", "bank",
)

/** Lower case, letters and digits only, single spaces. */
fun normaliseAlias(text: String): String = text.lowercase().replace(NON_WORD, " ").trim().replace(Regex("\\s+"), " ")

/**
 * The payer part of an incoming note: the name after the phone number for TWINT
 * ("TWINT VON TELEFON-NR. +41 79 ... BARGELLESI, CLAUDIA" → "bargellesi claudia"), else the
 * note without digits and bank words. Null when nothing distinctive is left.
 */
fun payerFragment(description: String?): String? {
    if (description.isNullOrBlank()) return null
    val twint = TWINT_PAYER.find(description)?.groupValues?.get(1)
    val raw = twint ?: description
    val words = normaliseAlias(raw).split(' ').filter { it.isNotEmpty() && !it.all(Char::isDigit) && it !in NOISE_WORDS }
    val fragment = words.joinToString(" ").take(100).trim()
    return fragment.takeIf { it.length >= 3 }
}
