// Payment-card autofill (SPEC 6.24): card forms are filled only while a vault
// is unlocked, from that vault's card items, after biometrics (FillActivity).
// Locked, cards are never offered: the quick store has no whole card.
package com.vulti.app

import android.app.assist.AssistStructure
import android.os.Build
import android.service.autofill.Dataset
import android.service.autofill.Field
import android.service.autofill.Presentations
import android.view.View
import android.view.autofill.AutofillId
import android.view.autofill.AutofillValue
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.itemTitle
import java.util.Calendar
import com.vulti.engine.tr

/** A card form's fields; each list is empty when the form has none of that kind. */
class CardFields(
    val number: List<AssistStructure.ViewNode>,
    val expiry: List<AssistStructure.ViewNode>,
    val month: List<AssistStructure.ViewNode>,
    val year: List<AssistStructure.ViewNode>,
    val cvv: List<AssistStructure.ViewNode>,
    val holder: List<AssistStructure.ViewNode>,
) {
    /** A card form has a number field; without one nothing is offered. */
    val isCardForm get() = number.isNotEmpty()
    val ids: List<AutofillId> get() = (number + expiry + month + year + cvv + holder).mapNotNull { it.autofillId }
}

object CardForm {
    enum class Kind { NUMBER, EXPIRY, MONTH, YEAR, CVV, HOLDER }

    private fun hints(n: AssistStructure.ViewNode): List<String> {
        val out = ArrayList<String>()
        n.autofillHints?.forEach { out.add(it.lowercase()) }
        n.htmlInfo?.attributes?.forEach { a -> if (a.first.equals("autocomplete", true)) out.addAll(a.second.lowercase().split(' ')) }
        return out
    }

    private fun names(n: AssistStructure.ViewNode): List<String> {
        val out = ArrayList<String>()
        n.idEntry?.let { out.add(it.lowercase()) }
        n.htmlInfo?.attributes?.forEach { a ->
            if (a.first.equals("id", true) || a.first.equals("name", true)) out.add(a.second.lowercase())
        }
        return out
    }

    /**
     * Which card field [n] is: by the platform hints or the web autocomplete
     * tokens (cc-number, cc-exp, ...), else by an unmistakable id or name.
     */
    fun kind(n: AssistStructure.ViewNode): Kind? {
        val h = hints(n)
        fun has(vararg s: String) = h.any { it in s.map(String::lowercase) }
        when {
            has(View.AUTOFILL_HINT_CREDIT_CARD_NUMBER, "cc-number") -> return Kind.NUMBER
            has(View.AUTOFILL_HINT_CREDIT_CARD_SECURITY_CODE, "cc-csc") -> return Kind.CVV
            has(View.AUTOFILL_HINT_CREDIT_CARD_EXPIRATION_MONTH, "cc-exp-month") -> return Kind.MONTH
            has(View.AUTOFILL_HINT_CREDIT_CARD_EXPIRATION_YEAR, "cc-exp-year") -> return Kind.YEAR
            has(View.AUTOFILL_HINT_CREDIT_CARD_EXPIRATION_DATE, "cc-exp") -> return Kind.EXPIRY
            has("cc-name", "creditcardholdername") -> return Kind.HOLDER
        }
        return byName(names(n))
    }

    /**
     * Which card field a web field is by its id and name (lower case), when
     * nothing marks it: the browser extension's rules (extension/background.js
     * cardInPage). "cvn" is a bank's word for the CVV; "expiryDateMonth" and
     * "expiryDateYear" are its expiry lists.
     */
    fun byName(nm: List<String>): Kind? {
        fun named(r: Regex) = nm.any { r.containsMatchIn(it) }
        return when {
            named(Regex("card.?num|cc.?num|ccnumber|cardno")) -> Kind.NUMBER
            named(Regex("(^|[^a-z])(cvv|cvc|cvn|csc|cvv2|cid)([^a-z]|$)|card.?(security|verification)|card.?code|security.?code")) -> Kind.CVV
            named(Regex("(exp|expiry|expiration)[^a-z]?(date)?[^a-z]?(month|mm)|cc.?month|card.?month")) -> Kind.MONTH
            named(Regex("(exp|expiry|expiration)[^a-z]?(date)?[^a-z]?(year|yy)|cc.?year|card.?year")) -> Kind.YEAR
            named(Regex("cc.?exp|card.?exp|expiry.?date|expiration.?date|exp.?date")) -> Kind.EXPIRY
            named(Regex("card.?holder|name.?on.?card|cc.?name|holder.?name")) -> Kind.HOLDER
            else -> null
        }
    }

    /** Month and two-digit year from "MM/YY", "MM/YYYY", "MM-YY" or "MMYY". */
    fun monthYear(expiry: String): Pair<Int, Int>? {
        val m = Regex("""^\s*(\d{1,2})\s*[/\-. ]?\s*(\d{2}|\d{4})\s*$""").find(expiry) ?: return null
        val month = m.groupValues[1].toInt()
        val year = m.groupValues[2].toInt() % 100
        return if (month in 1..12) month to year else null
    }

    /** The card items of an unlocked vault that have a number. */
    fun cards(entries: List<Entry>): List<Entry> =
        entries.filter { e -> !e.deleted && e.item?.kind == "card" && digits(e.item?.fields?.get("number")).isNotEmpty() }

    private fun digits(s: String?) = s.orEmpty().filter(Char::isDigit)

    /** The value for one field: text, a list option, or a date. */
    private fun value(n: AssistStructure.ViewNode, text: String, month: Int? = null, year: Int? = null): AutofillValue? {
        when (n.autofillType) {
            View.AUTOFILL_TYPE_TEXT -> return AutofillValue.forText(text)
            View.AUTOFILL_TYPE_LIST -> {
                val opts = n.autofillOptions?.map { it.toString().trim() } ?: return null
                val i = opts.indexOfFirst { o ->
                    o == text || (month != null && o.toIntOrNull() == month) || (year != null && o.toIntOrNull()?.rem(100) == year && o.length in setOf(2, 4)) ||
                        (month != null && o.startsWith(String.format("%02d", month)))
                }
                return if (i >= 0) AutofillValue.forList(i) else null
            }
            View.AUTOFILL_TYPE_DATE -> {
                if (month == null || year == null) return null
                val c = Calendar.getInstance().apply { clear(); set(2000 + year, month - 1, 1) }
                return AutofillValue.forDate(c.timeInMillis)
            }
            else -> return null
        }
    }

    /** The card's name: its own ("ANZ Visa •• 1234"), or an older given title and the last four digits,
     *  of a number of eight or more: of a shorter one that would be most of it, or all. */
    fun label(e: Entry): String {
        val i = e.item!!
        if (i.title.isBlank()) return itemTitle(i)
        val last = com.vulti.engine.Items.lastFour(i.fields["number"].orEmpty())
        return if (last.isEmpty()) i.title.trim() else tr("{0} ending {1}", i.title.trim(), last)
    }

    /** One dataset per card: number, expiry (whole, month, year), CVV and cardholder. */
    fun dataset(packageName: String, f: CardFields, e: Entry): Dataset? {
        val i = e.item ?: return null
        val fields = i.fields
        val values = ArrayList<Pair<AutofillId, AutofillValue>>()
        fun put(nodes: List<AssistStructure.ViewNode>, text: String, month: Int? = null, year: Int? = null) {
            if (text.isEmpty()) return
            nodes.forEach { n -> val id = n.autofillId ?: return@forEach; value(n, text, month, year)?.let { values.add(id to it) } }
        }
        put(f.number, digits(fields["number"]))
        fields["expiry"]?.let(::monthYear)?.let { (m, y) ->
            put(f.expiry, String.format("%02d/%02d", m, y), m, y)
            put(f.month, String.format("%02d", m), month = m)
            f.year.forEach { n ->
                val max = n.htmlInfo?.attributes?.firstOrNull { it.first.equals("maxlength", true) }?.second?.toIntOrNull() ?: n.maxTextLength
                val four = max !in 1..3
                put(listOf(n), if (four) "${2000 + y}" else String.format("%02d", y), year = y)
            }
        }
        put(f.cvv, fields["cvv"].orEmpty().trim())
        put(f.holder, fields["cardholder"].orEmpty().trim())
        if (values.isEmpty()) return null
        val rv = FormParser.presentation(packageName, label(e))
        return if (Build.VERSION.SDK_INT >= 33) {
            val b = Dataset.Builder(Presentations.Builder().setMenuPresentation(rv).build())
            values.forEach { (id, v) -> b.setField(id, Field.Builder().setValue(v).build()) }
            b.build()
        } else {
            @Suppress("DEPRECATION")
            val b = Dataset.Builder(rv)
            @Suppress("DEPRECATION")
            values.forEach { (id, v) -> b.setValue(id, v) }
            b.build()
        }
    }
}
