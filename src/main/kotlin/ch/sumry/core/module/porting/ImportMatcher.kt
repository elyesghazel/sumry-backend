package ch.sumry.core.module.porting

import ch.sumry.core.types.TransactionKind
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.*
import kotlin.math.abs

/**
 * Lines statement rows up with entries that were already logged by hand.
 *
 * Hand-logged entries rarely share the bank's wording ("Kebab" vs "APPLE PAY KAUF ... RPS GMBH")
 * and are often dated a day or two before the bank books them, so text and exact day are not
 * used. A row matches an entry with the same amount, a compatible direction (a transfer out is
 * money leaving like an expense) and a date within [WINDOW_DAYS] of the row's purchase or booking
 * day. Every entry is used at most once, closest date first. Rows still open afterwards may be
 * two or three entries added up (a Revolut top-up plus its fee), which a second pass looks for.
 */
object ImportMatcher {

    const val WINDOW_DAYS = 3L
    /** The split search tries combinations of at most this many nearby candidates. */
    private const val SPLIT_POOL = 14

    data class Entry(
        val id: UUID,
        val date: LocalDate,
        val amount: BigDecimal,
        val kind: TransactionKind,
        val label: String,
    )

    enum class Kind(val status: String) {
        SAME_DAY("logged"), NEAR("logged"), SPLIT("logged"),
        /** Same entry, amount off by a currency fee or rounding. */
        FX("probable"),
        /** Several rows that the user logged as one summed entry (a day of ad charges). */
        SUM("probable"),
        /** An incoming and an outgoing row the user logged as their difference (+150 / -149 as +1). */
        NETTED("probable"),
    }

    /**
     * [diff] is bank minus logged, in the row's direction, for matches whose amounts differ;
     * [group] ties together the rows of one SUM or NETTED match; [reason] says why it is only probable.
     */
    data class Match(
        val ids: List<UUID>,
        val kind: Kind,
        val note: String,
        val reason: String? = null,
        val diff: BigDecimal? = null,
        val group: String? = null,
    )

    /** Largest share a hand-logged amount may differ from a foreign-currency booking (fee, rate of the day). */
    private val FX_SHARE = BigDecimal("0.03")
    private val CENT = BigDecimal("0.01")
    private const val SUM_WINDOW_DAYS = 4L
    private const val SUM_POOL = 12
    private const val SUM_MAX_ROWS = 6

    private val day = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)

    fun compatible(row: TransactionKind, entry: TransactionKind): Boolean = when (row) {
        TransactionKind.EXPENSE, TransactionKind.TRANSFER_OUT -> entry == TransactionKind.EXPENSE || entry == TransactionKind.TRANSFER_OUT
        TransactionKind.INCOME, TransactionKind.TRANSFER_IN -> entry == TransactionKind.INCOME || entry == TransactionKind.TRANSFER_IN
    }

    private fun incoming(k: TransactionKind) = k == TransactionKind.INCOME || k == TransactionKind.TRANSFER_IN
    private fun signed(amount: BigDecimal, k: TransactionKind) = if (incoming(k)) amount else amount.negate()

    private fun distance(row: ParsedRow, d: LocalDate): Long {
        val a = abs(ChronoUnit.DAYS.between(row.date, d))
        val b = row.bookingDate?.let { abs(ChronoUnit.DAYS.between(it, d)) } ?: a
        return minOf(a, b)
    }

    private fun isFx(r: ParsedRow) = r.fee != null || r.originalAmount != null

    /** How far a logged amount may be from [r]'s and still be the same payment. */
    private fun fxTolerance(amount: BigDecimal, fees: BigDecimal): BigDecimal =
        maxOf(fees, amount.multiply(FX_SHARE).setScale(2, RoundingMode.HALF_UP), BigDecimal("0.10")) + CENT

    private fun describe(e: Entry) = "${e.label} · ${e.date.format(day)}"
    private fun money(v: BigDecimal) = v.setScale(2, RoundingMode.HALF_UP).toPlainString()

    /** Matches by row index. Rows without a match are absent. */
    fun match(rows: List<ParsedRow>, entries: List<Entry>): Map<Int, Match> {
        val result = HashMap<Int, Match>()
        val used = HashSet<UUID>()

        // Pass 1: one row, one entry, same amount.
        data class Pair(val row: Int, val entry: Entry, val dist: Long, val sameKind: Boolean)
        val pairs = ArrayList<Pair>()
        for ((i, r) in rows.withIndex()) for (e in entries) {
            if (e.amount.compareTo(r.amount) != 0 || !compatible(r.kind, e.kind)) continue
            val d = distance(r, e.date)
            if (d <= WINDOW_DAYS) pairs += Pair(i, e, d, e.kind == r.kind)
        }
        pairs.sortWith(compareBy<Pair> { it.dist }.thenBy { if (it.sameKind) 0 else 1 }.thenBy { it.row })
        for (p in pairs) {
            if (p.row in result || p.entry.id in used) continue
            used += p.entry.id
            result[p.row] = Match(listOf(p.entry.id), if (p.dist == 0L) Kind.SAME_DAY else Kind.NEAR, describe(p.entry))
        }

        // Pass 2: one row that is two or three entries added up, largest rows first.
        val open = rows.indices.filter { it !in result }.sortedByDescending { rows[it].amount }
        for (i in open) {
            val r = rows[i]
            val pool = entries.asSequence()
                .filter { it.id !in used && compatible(r.kind, it.kind) && it.amount.signum() > 0 && it.amount < r.amount }
                .map { it to distance(r, it.date) }
                .filter { it.second <= WINDOW_DAYS }
                .sortedBy { it.second }
                .take(SPLIT_POOL)
                .toList()
            var best: List<kotlin.Pair<Entry, Long>>? = null
            fun consider(combo: List<kotlin.Pair<Entry, Long>>) {
                if (combo.fold(BigDecimal.ZERO) { s, c -> s + c.first.amount }.compareTo(r.amount) != 0) return
                val cur = best
                if (cur == null || combo.size < cur.size || (combo.size == cur.size && combo.sumOf { it.second } < cur.sumOf { it.second })) best = combo
            }
            for (a in pool.indices) for (b in a + 1 until pool.size) {
                consider(listOf(pool[a], pool[b]))
                for (c in b + 1 until pool.size) consider(listOf(pool[a], pool[b], pool[c]))
            }
            val combo = best ?: continue
            combo.forEach { used += it.first.id }
            result[i] = Match(
                combo.map { it.first.id },
                Kind.SPLIT,
                combo.joinToString(" + ") { "${it.first.label} ${it.first.amount.toPlainString()}" } +
                    " · " + combo.first().first.date.format(day),
            )
        }

        // Pass 3: a foreign-currency row whose logged amount is off by the fee or the day's rate
        // (33.75 logged, 33.80 booked; 109.83 logged before the 1.65 fee, 111.48 booked).
        data class Near(val row: Int, val entry: Entry, val diff: BigDecimal, val dist: Long)
        val near = ArrayList<Near>()
        for ((i, r) in rows.withIndex()) {
            if (i in result || !isFx(r)) continue
            val tol = fxTolerance(r.amount, r.fee ?: BigDecimal.ZERO)
            for (e in entries) {
                if (e.id in used || !compatible(r.kind, e.kind)) continue
                val diff = r.amount - e.amount
                if (diff.abs() > tol) continue
                val d = distance(r, e.date)
                if (d <= WINDOW_DAYS) near += Near(i, e, diff, d)
            }
        }
        near.sortWith(compareBy<Near> { it.diff.abs() }.thenBy { it.dist })
        for (n in near) {
            if (n.row in result || n.entry.id in used) continue
            used += n.entry.id
            val r = rows[n.row]
            val why = if (r.fee != null && n.diff.compareTo(r.fee) == 0) "logged before the ${money(r.fee)} card fee"
            else "amount differs by ${money(n.diff.abs())} (currency fee or rate)"
            result[n.row] = Match(listOf(n.entry.id), Kind.FX, describe(n.entry), why, n.diff)
        }

        // Pass 4: several rows logged as one summed entry, e.g. a day of small ad charges.
        var groupNo = 0
        for (e in entries.sortedByDescending { it.amount }) {
            if (e.id in used) continue
            val candidates = rows.indices.filter { i ->
                i !in result && compatible(rows[i].kind, e.kind) && rows[i].amount < e.amount + BigDecimal.ONE &&
                    distance(rows[i], e.date) <= SUM_WINDOW_DAYS
            }
            if (candidates.size < 2) continue
            // Same shop first ("PAYPAL *FACEBOOK" x 4), then everything nearby.
            val byShop = candidates.groupBy { shopKey(rows[it]) }.values.filter { it.size >= 2 }
            val pools = (byShop.map { it.sortedBy { i -> distance(rows[i], e.date) }.take(SUM_POOL) } +
                listOf(candidates.sortedBy { distance(rows[it], e.date) }.take(SUM_POOL))).distinct()
            var best: List<Int>? = null
            var bestDiff: BigDecimal? = null
            for (pool in pools) {
                val n = pool.size
                for (mask in 1 until (1 shl n)) {
                    val size = Integer.bitCount(mask)
                    if (size < 2 || size > SUM_MAX_ROWS) continue
                    val picked = (0 until n).filter { mask and (1 shl it) != 0 }.map { pool[it] }
                    val sum = picked.fold(BigDecimal.ZERO) { s, i -> s + rows[i].amount }
                    val diff = sum - e.amount
                    val allFx = picked.all { isFx(rows[it]) }
                    val tol = if (allFx) fxTolerance(e.amount, picked.fold(BigDecimal.ZERO) { s, i -> s + (rows[i].fee ?: BigDecimal.ZERO) }) else BigDecimal.ZERO
                    if (diff.abs() > tol) continue
                    // Without a card fee to explain them, only rows from one shop count as one entry.
                    if (!allFx && picked.map { shopKey(rows[it]) }.distinct().size > 1) continue
                    val cur = bestDiff
                    if (cur == null || diff.abs() < cur.abs() || (diff.abs().compareTo(cur.abs()) == 0 && size > (best?.size ?: 0))) {
                        best = picked; bestDiff = diff
                    }
                }
                if (best != null && bestDiff!!.signum() == 0) break
            }
            val picked = best ?: continue
            used += e.id
            val group = "g${++groupNo}"
            val why = "${picked.size} rows add up to ${money(e.amount + bestDiff!!)}" +
                if (bestDiff!!.signum() != 0) ", ${money(bestDiff!!.abs())} off your entry" else ""
            for (i in picked) result[i] = Match(listOf(e.id), Kind.SUM, describe(e) + " " + money(e.amount), why, bestDiff, group)
        }

        // Pass 5: an incoming and an outgoing row logged as their difference (+150 Mama, -149 Digitec = +1).
        for (e in entries) {
            if (e.id in used) continue
            val target = signed(e.amount, e.kind)
            var found: kotlin.Pair<Int, Int>? = null
            loop@ for (a in rows.indices) {
                if (a in result || !incoming(rows[a].kind) || distance(rows[a], e.date) > WINDOW_DAYS) continue
                for (b in rows.indices) {
                    if (b in result || incoming(rows[b].kind) || distance(rows[b], e.date) > WINDOW_DAYS) continue
                    if (abs(ChronoUnit.DAYS.between(rows[a].date, rows[b].date)) > WINDOW_DAYS) continue
                    val net = rows[a].amount - rows[b].amount
                    if (net.compareTo(target) == 0) { found = a to b; break@loop }
                }
            }
            val (a, b) = found ?: continue
            used += e.id
            val group = "g${++groupNo}"
            val why = "+${money(rows[a].amount)} and -${money(rows[b].amount)} logged as their difference"
            result[a] = Match(listOf(e.id), Kind.NETTED, describe(e) + " " + money(target), why, null, group)
            result[b] = Match(listOf(e.id), Kind.NETTED, describe(e) + " " + money(target), why, null, group)
        }
        return result
    }

    private fun shopKey(r: ParsedRow): String =
        (r.merchant ?: r.description).uppercase().split(' ').firstOrNull { it.length > 2 } ?: r.description.uppercase()

    /** Opening balance plus every row, signed; null without an opening balance. */
    fun computedClosing(opening: BigDecimal?, rows: List<ParsedRow>): BigDecimal? = opening?.let { o ->
        rows.fold(o) { s, r ->
            if (r.kind == TransactionKind.INCOME || r.kind == TransactionKind.TRANSFER_IN) s + r.amount else s - r.amount
        }
    }
}
