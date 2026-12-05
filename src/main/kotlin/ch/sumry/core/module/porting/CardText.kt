package ch.sumry.core.module.porting

import ch.sumry.core.types.Money
import java.math.BigDecimal

/**
 * Reads the extra details PostFinance prints in a card booking's text: the conversion of a
 * foreign-currency payment and its processing fee, and who is behind a payment processor.
 *
 *   KAUF/ONLINE-SHOPPING VOM 23.11.2026 USD 21.62 ZUM KURS VON 0.8532
 *   BETRAG IN KONTOWÄHRUNG 18.45 1.5% BEARBEITUNGSZUSCHLAG CHF 0.28
 *   KARTEN NR. XXXX1234 PAYPAL *FACEBOOK DUBLIN
 *
 * The booked amount (18.73) is the converted amount plus the fee.
 */
object CardText {

    data class Fx(val originalAmount: BigDecimal, val originalCurrency: String, val fee: BigDecimal?)

    private const val NUM = "([0-9]{1,3}(?:['’ ]?[0-9]{3})*[.,][0-9]{2})"
    private val conversion = Regex("\\b([A-Z]{3})\\s+$NUM\\s+ZUM\\s+KURS\\s+VON\\b", RegexOption.IGNORE_CASE)
    private val inAccountCurrency = Regex("\\bBETRAG\\s+IN\\s+KONTOW(?:Ä|AE)HRUNG\\s+$NUM", RegexOption.IGNORE_CASE)
    private val fee = Regex("%\\s+BEARBEITUNGSZUSCHLAG\\s+(?:CHF\\s+)?$NUM", RegexOption.IGNORE_CASE)

    /** null when the text has no conversion or fee. */
    fun fx(raw: String, accountCurrency: String = "CHF"): Fx? {
        val f = fee.find(raw)?.groupValues?.get(1)?.let { num(it) }
        conversion.find(raw)?.let { m ->
            val amount = num(m.groupValues[2]) ?: return@let
            return Fx(amount, m.groupValues[1].uppercase(), f)
        }
        val before = inAccountCurrency.find(raw)?.groupValues?.get(1)?.let { num(it) }
        if (before != null) return Fx(before, accountCurrency, f)
        return null
    }

    private fun num(t: String) = CsvParsers.number(t)?.let { Money.of(it) }

    /** Payment processors put the real merchant after a star: "PAYPAL *FACEBOOK", "SUMUP *KIOSK". */
    private val processor = Regex("\\b(?:PAYPAL|SUMUP|SQ|ZETTLE|STRIPE|GOOGLE|APPLE\\.COM)\\s*\\*\\s*([A-Z0-9][A-Z0-9 .&'-]*)", RegexOption.IGNORE_CASE)

    /** Descriptor fragments of merchants that bill under another name, upper case. */
    private val known = listOf(
        "FACEBK" to "Meta", "FACEBOOK" to "Meta", "META" to "Meta", "INSTAGRAM" to "Meta",
        "SHOPIFY" to "Shopify", "ALIPAY" to "AliExpress", "ALIEXPRESS" to "AliExpress",
        "GOOGLE" to "Google", "APPLE.COM" to "Apple", "SPOTIFY" to "Spotify", "NETFLIX" to "Netflix",
        "TEMU" to "Temu", "AMAZON" to "Amazon", "AMZN" to "Amazon", "OPENAI" to "OpenAI", "CHATGPT" to "OpenAI",
        "ANTHROPIC" to "Anthropic", "CLAUDE.AI" to "Anthropic", "STEAM" to "Steam", "EBAY" to "eBay",
    )

    /** A readable merchant name, or null when the text names nobody better than it already does. */
    fun merchant(text: String): String? {
        val behind = processor.find(text)?.groupValues?.get(1)?.trim() ?: return null
        val scope = behind.uppercase()
        known.firstOrNull { (k, _) -> scope.contains(k) }?.let { return it.second }
        // "PAYPAL *SOMESHOP EUR LUXEMBOURG": the first word after the star is the shop.
        val name = behind.split(' ').first().trim('.', '-', '\'')
        return if (name.length >= 2) name.lowercase().replaceFirstChar { it.titlecase() } else null
    }
}
