package ch.sumry.core.module.porting

import ch.sumry.core.module.transaction.dto.TransactionResponseDTO
import ch.sumry.core.types.TransactionKind
import java.math.BigDecimal
import java.time.LocalDate
import java.util.*

data class ImportPreviewRequest(
    val accountId: UUID,
    /** auto | postfinance | revolut | generic | postfinance-pdf | camt053 */
    val format: String? = "auto",
    /** Pasted CSV text, the original shape. Optional when [fileBase64] is sent. */
    val csv: String? = "",
    /** An uploaded statement file (PDF, camt.053/052/054 XML or CSV), base64, at most 10 MB. */
    val fileBase64: String? = null,
    /** The file's name; only used as a hint when the content does not say what it is. */
    val fileName: String? = null,
    /** The bank balance today, as the user read it in the banking app; compared with Sumry's. */
    val currentBalance: BigDecimal? = null,
)

data class MoneyAmount(val amount: BigDecimal, val currency: String)

/** A receivable a rule suggests for a new expense row. */
data class RepaySuggestion(val person: String, val amount: BigDecimal, val ruleId: UUID? = null)

/** Open receivables an incoming row probably pays back. */
data class SettleSuggestion(val receivableIds: List<UUID>, val person: String, val total: BigDecimal, val label: String)

data class UnreadRowDTO(val line: Int, val reason: String, val text: String)

data class BalanceCheckDTO(
    val opening: BigDecimal,
    val credits: BigDecimal,
    val debits: BigDecimal,
    val computedClosing: BigDecimal,
    val closing: BigDecimal?,
    /** computedClosing - closing; 0 when the rows add up. */
    val diff: BigDecimal?,
    val ok: Boolean?,
)

data class CurrentBalanceDTO(
    val bankBalance: BigDecimal,
    val sumryBalance: BigDecimal,
    /** bankBalance - sumryBalance */
    val gap: BigDecimal,
    /** Net of the rows that are not logged yet. */
    val newRowsNet: BigDecimal,
    /** gap - newRowsNet: what is still missing after this statement (newer bookings, cash, typos). */
    val unexplained: BigDecimal,
)

data class ImportCountsDTO(val logged: Int, val probable: Int, val new: Int, val unread: Int)

data class ImportRowDTO(
    val line: Int,
    val date: LocalDate,
    val description: String,
    val rawDescription: String,
    val amount: BigDecimal,
    val kind: TransactionKind,
    val currency: String?,
    /** What the rules suggest, or null. */
    val categoryLabel: String?,
    val duplicate: Boolean,
    val duplicateOfId: UUID?,
    /** True when the statement currency disagrees with the account's. */
    val currencyMismatch: Boolean,
    /** The entries this row was matched to (one, or several for a split); empty when new. */
    val matchIds: List<UUID> = emptyList(),
    /** same-day | near | split, null when unmatched. */
    val matchKind: String? = null,
    /** What it matched, for the user: "Kebab · 9 Oct" or "Transfer 100 + Revolut fee 0.35 · 2 Oct". */
    val matchNote: String? = null,
    /** The bank's booking day when [date] is the earlier purchase day from the text. */
    val bookingDate: LocalDate? = null,
    /** logged (green) | probable (yellow, confirm) | new (red) */
    val status: String = "new",
    /** Why a match is only probable, or what looks wrong with the row. */
    val reason: String? = null,
    /** Rows of one summed or netted match share this id. */
    val group: String? = null,
    /** Bank minus logged amount for a probable match whose amounts differ. */
    val diff: BigDecimal? = null,
    val original: MoneyAmount? = null,
    val fee: BigDecimal? = null,
    val merchant: String? = null,
    val warning: String? = null,
    val repay: RepaySuggestion? = null,
    val settle: SettleSuggestion? = null,
)

data class ImportPreviewDTO(
    val format: String,
    val accountId: UUID,
    val accountCurrency: String,
    val rows: List<ImportRowDTO>,
    val newCount: Int,
    val duplicateCount: Int,
    val uncategorisedCount: Int,
    val warnings: List<String>,
    /** The statement's closing balance when it had one; compare with the account after import. */
    val statementClosingBalance: BigDecimal?,
    /** The period the statement covers (stated in the file, else its first and last booking). */
    val statementFrom: LocalDate? = null,
    val statementTo: LocalDate? = null,
    val statementOpeningBalance: BigDecimal? = null,
    /** Opening balance plus every parsed row; equal to the closing balance when nothing was misread. */
    val computedClosingBalance: BigDecimal? = null,
    /** True when opening + rows = closing, false when they differ, null when the file has no balances. */
    val balanceOk: Boolean? = null,
    /** Whether POST /api/import/check (Claude) is configured on this server and allowed for this user. */
    val aiCheckAvailable: Boolean = false,
    val unread: List<UnreadRowDTO> = emptyList(),
    val balance: BalanceCheckDTO? = null,
    val current: CurrentBalanceDTO? = null,
    val counts: ImportCountsDTO? = null,
)

data class ImportCommitRow(
    val line: Int,
    val date: LocalDate,
    val description: String?,
    val amount: BigDecimal,
    val kind: TransactionKind,
    val categoryLabel: String?,
    /** Appended to the description ("USD 21.62 + fee 0.28"). */
    val note: String? = null,
    /** Someone pays (part of) this expense back. */
    val repay: RepayRequest? = null,
    /** This incoming row pays these receivables back. */
    val settle: SettleRequest? = null,
)

data class RepayRequest(val person: String, val amount: BigDecimal? = null)
data class SettleRequest(val receivableIds: List<UUID>)

/** A confirmed probable match: set the logged entry to the amount the bank booked. */
data class ImportAdjust(val entryId: UUID, val amount: BigDecimal)

data class ImportCommitRequest(
    val accountId: UUID,
    val rows: List<ImportCommitRow>,
    /** Used for rows that arrive without a category. */
    val defaultExpenseCategory: String? = null,
    val defaultIncomeCategory: String? = null,
    val adjust: List<ImportAdjust> = emptyList(),
)

data class ImportSkipped(val line: Int, val reason: String)

data class ImportCommitDTO(
    val booked: Int,
    val skipped: List<ImportSkipped>,
    val transactions: List<TransactionResponseDTO>,
    /** Logged entries set to the bank's amount (confirmed probable matches). */
    val adjusted: Int = 0,
)

data class ImportCheckRow(
    val line: Int,
    val date: LocalDate,
    val bookingDate: LocalDate? = null,
    val description: String,
    val amount: BigDecimal,
    val kind: TransactionKind,
)

data class ImportCheckRequest(
    val accountId: UUID,
    /** The rows still unmatched after the preview, as shown (IBANs already masked). */
    val rows: List<ImportCheckRow>,
    /** Entries the preview already matched; they are not offered to Claude again. */
    val matchedIds: List<UUID> = emptyList(),
    val statementFrom: LocalDate? = null,
    val statementTo: LocalDate? = null,
)

data class ImportCheckSuggestion(
    val line: Int,
    /** logged | new | suspicious */
    val verdict: String,
    val matchIds: List<UUID> = emptyList(),
    val categoryLabel: String? = null,
    val reason: String,
)

data class ImportCheckAdjustment(val id: UUID, val note: String)

data class ImportCheckDTO(
    val suggestions: List<ImportCheckSuggestion>,
    /** Hand-made reconcile adjustments that the new rows would count a second time. */
    val adjustments: List<ImportCheckAdjustment>,
    val summary: String,
)
