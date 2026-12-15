package ch.sumry.core.module.insights.model

import ch.sumry.core.module.user.model.User
import jakarta.persistence.*
import java.util.*

/** A payee the user has marked "not a subscription"; detection skips its [payeeKey]. */
@Entity
@Table(name = "subscription_dismissals")
class SubscriptionDismissal(
    @Id
    @GeneratedValue
    val id: UUID? = null,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    var user: User? = null,

    /** The normalised payee, as returned in a subscription's `key`. */
    @Column(name = "payee_key", nullable = false, length = 100)
    var payeeKey: String = "",

    @Column(name = "created_at", nullable = false, updatable = false)
    var createdAt: Date = Date(),
)
