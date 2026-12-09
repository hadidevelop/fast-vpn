package com.fastvpn.app

// The network an address belongs to, as Home names it next to the country.
//
// Geolocation of Iranian addresses names the wrong city far too often (a
// phone in Tehran shows up in Qom or Karaj), so for Iran Home shows only
// "Iran · <operator>", the operator in the phone's language. Elsewhere the
// network's own name is shown, tidied. No city anywhere.
//
// Plain Kotlin with no Android classes, so the JVM tests cover it.
object Operators {
    enum class Iran(val res: Int) {
        MCI(R.string.op_mci),
        IRANCELL(R.string.op_irancell),
        TCI(R.string.op_tci),
        RIGHTEL(R.string.op_rightel),
        SHATEL(R.string.op_shatel),
        PARSONLINE(R.string.op_parsonline),
        ASIATECH(R.string.op_asiatech),
        PISHGAMAN(R.string.op_pishgaman),
        HIWEB(R.string.op_hiweb),
        MOBINNET(R.string.op_mobinnet),
        AFRANET(R.string.op_afranet),
        RESPINA(R.string.op_respina),
        FANAVA(R.string.op_fanava),
        ARVAN(R.string.op_arvan),
        INFRA(R.string.op_infra),
    }

    // Autonomous system numbers of the Iranian networks named above.
    private val BY_ASN = mapOf(
        197207 to Iran.MCI,
        44244 to Iran.IRANCELL,
        58224 to Iran.TCI,
        57218 to Iran.RIGHTEL,
        31549 to Iran.SHATEL,
        16322 to Iran.PARSONLINE,
        43754 to Iran.ASIATECH,
        49100 to Iran.PISHGAMAN,
        56402 to Iran.HIWEB,
        50810 to Iran.MOBINNET,
        25184 to Iran.AFRANET,
        42337 to Iran.RESPINA,
        24631 to Iran.FANAVA,
        202468 to Iran.ARVAN,
        12880 to Iran.INFRA,
        48159 to Iran.INFRA,
    )

    // Pieces of the network names the lookup services give, lower case.
    private val BY_NAME = listOf(
        "mobile communication company of iran" to Iran.MCI,
        "mcci" to Iran.MCI,
        "hamrah" to Iran.MCI,
        "iran cell" to Iran.IRANCELL,
        "irancell" to Iran.IRANCELL,
        "mtn irancell" to Iran.IRANCELL,
        "rightel" to Iran.RIGHTEL,
        "righ tel" to Iran.RIGHTEL,
        "telecommunication company of iran" to Iran.TCI,
        "iran telecommunication" to Iran.TCI,
        "mokhaberat" to Iran.TCI,
        "shatel" to Iran.SHATEL,
        "pars online" to Iran.PARSONLINE,
        "parsonline" to Iran.PARSONLINE,
        "asiatech" to Iran.ASIATECH,
        "asia tech" to Iran.ASIATECH,
        "pishgaman" to Iran.PISHGAMAN,
        "hiweb" to Iran.HIWEB,
        "dadeh gostar asr novin" to Iran.HIWEB,
        "mobin net" to Iran.MOBINNET,
        "mobinnet" to Iran.MOBINNET,
        "afranet" to Iran.AFRANET,
        "respina" to Iran.RESPINA,
        "fanava" to Iran.FANAVA,
        "arvan" to Iran.ARVAN,
        "information technology company" to Iran.INFRA,
        "telecommunication infrastructure" to Iran.INFRA,
    )

    fun iranian(asn: Int, org: String): Iran? {
        BY_ASN[asn]?.let { return it }
        val o = org.lowercase()
        if (o.isBlank()) return null
        // "TCI" alone, as a word.
        if (Regex("\\btci\\b").containsMatchIn(o)) return Iran.TCI
        return BY_NAME.firstOrNull { o.contains(it.first) }?.second
    }

    // Whether the address is in Iran: by its country, or, when the source
    // named none, by a network that only serves Iran.
    fun isIran(country: String, asn: Int, org: String): Boolean =
        country.equals("IR", ignoreCase = true) || (country.isEmpty() && iranian(asn, org) != null)

    // What Home shows for a network: the Iranian operator's resource, or
    // the network's own name tidied (no legal suffix), else nothing.
    sealed interface Name {
        data class Known(val op: Iran) : Name
        data class Raw(val text: String) : Name
        data object None : Name
    }

    fun name(country: String, asn: Int, org: String): Name {
        if (isIran(country, asn, org)) {
            iranian(asn, org)?.let { return Name.Known(it) }
        }
        val t = tidy(org)
        return if (t.isEmpty()) Name.None else Name.Raw(t)
    }

    private val SUFFIX = Regex(
        "[,\\s]+(inc\\.?|llc|l\\.l\\.c\\.|ltd\\.?|limited|gmbh|s\\.?a\\.?|b\\.?v\\.?|co\\.?|corp\\.?|corporation|company|plc|pjsc|pjs|p\\.j\\.s\\.?|jsc|ag|sas|srl|oy|ab|as)\\s*$",
        RegexOption.IGNORE_CASE,
    )

    // "Hetzner Online GmbH" -> "Hetzner Online"; at most 40 characters,
    // cut at a word (the chip wraps, never shows "…").
    fun tidy(org: String): String {
        var s = org.trim().replace(Regex("\\s+"), " ")
        s = s.replace(Regex("^AS\\d+\\s+", RegexOption.IGNORE_CASE), "")
        repeat(3) { s = s.replace(SUFFIX, "").trim().trimEnd(',', '.', '-').trim() }
        if (s.length > 40) {
            val cut = s.substring(0, 40)
            s = cut.substringBeforeLast(' ', cut).trimEnd(',', '.', '-', ' ')
        }
        return s
    }
}
