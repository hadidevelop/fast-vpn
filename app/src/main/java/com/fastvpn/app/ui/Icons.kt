package com.fastvpn.app.ui

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.fastvpn.app.R
import java.util.Locale

// Material Symbols (Apache-2.0) as vector drawables.
object Ic {
    val power = R.drawable.ic_power_settings_new
    val settings = R.drawable.ic_settings
    val servers = R.drawable.ic_dns
    val language = R.drawable.ic_language
    val dark = R.drawable.ic_dark_mode
    val light = R.drawable.ic_light_mode
    val contrast = R.drawable.ic_contrast
    val shield = R.drawable.ic_shield
    val shieldLock = R.drawable.ic_shield_lock
    val vpnKey = R.drawable.ic_vpn_key
    val wifi = R.drawable.ic_wifi
    val hotspot = R.drawable.ic_wifi_tethering
    val share = R.drawable.ic_share
    val qr = R.drawable.ic_qr_code_2
    val apps = R.drawable.ic_apps
    val info = R.drawable.ic_info
    val back = R.drawable.ic_arrow_back
    val forward = R.drawable.ic_arrow_forward
    val chevron = R.drawable.ic_chevron_right
    val check = R.drawable.ic_check
    val checkCircle = R.drawable.ic_check_circle
    val close = R.drawable.ic_close
    val search = R.drawable.ic_search
    val refresh = R.drawable.ic_refresh
    val speed = R.drawable.ic_speed
    val down = R.drawable.ic_arrow_downward
    val up = R.drawable.ic_arrow_upward
    val timer = R.drawable.ic_timer
    val globe = R.drawable.ic_public
    val bolt = R.drawable.ic_bolt
    val account = R.drawable.ic_account_circle
    val mail = R.drawable.ic_mail
    val lock = R.drawable.ic_lock
    val visible = R.drawable.ic_visibility
    val hidden = R.drawable.ic_visibility_off
    val logout = R.drawable.ic_logout
    val delete = R.drawable.ic_delete
    val add = R.drawable.ic_add
    val sync = R.drawable.ic_sync
    val warning = R.drawable.ic_warning
    val open = R.drawable.ic_open_in_new
    val code = R.drawable.ic_code
    val copy = R.drawable.ic_content_copy
    val restart = R.drawable.ic_restart_alt
    val location = R.drawable.ic_location_on
    val signal = R.drawable.ic_signal_cellular_alt
    val key = R.drawable.ic_key
}

@Composable
fun Sym(@DrawableRes id: Int, modifier: Modifier = Modifier, tint: Color = Color.Unspecified, size: Dp = 24.dp, description: String? = null) {
    if (tint == Color.Unspecified) {
        Icon(painterResource(id), description, modifier.size(size))
    } else {
        Icon(painterResource(id), description, modifier.size(size), tint = tint)
    }
}

// circle-flags (MIT) for Mozilla's locations; a globe for anything else.
object Countries {
    private val flags = mapOf(
        "ar" to R.drawable.flag_ar, "at" to R.drawable.flag_at, "au" to R.drawable.flag_au,
        "be" to R.drawable.flag_be, "bg" to R.drawable.flag_bg, "br" to R.drawable.flag_br,
        "ca" to R.drawable.flag_ca, "cl" to R.drawable.flag_cl, "co" to R.drawable.flag_co,
        "de" to R.drawable.flag_de, "dk" to R.drawable.flag_dk, "es" to R.drawable.flag_es,
        "fi" to R.drawable.flag_fi, "fr" to R.drawable.flag_fr, "gb" to R.drawable.flag_gb,
        "gh" to R.drawable.flag_gh, "ie" to R.drawable.flag_ie, "it" to R.drawable.flag_it,
        "jp" to R.drawable.flag_jp, "kr" to R.drawable.flag_kr, "mx" to R.drawable.flag_mx,
        "my" to R.drawable.flag_my, "nl" to R.drawable.flag_nl, "no" to R.drawable.flag_no,
        "nz" to R.drawable.flag_nz, "pe" to R.drawable.flag_pe, "ph" to R.drawable.flag_ph,
        "pt" to R.drawable.flag_pt, "se" to R.drawable.flag_se, "sg" to R.drawable.flag_sg,
        "th" to R.drawable.flag_th, "us" to R.drawable.flag_us, "za" to R.drawable.flag_za,
    )

    private val names = mapOf(
        "ar" to R.string.country_ar, "at" to R.string.country_at, "au" to R.string.country_au,
        "be" to R.string.country_be, "bg" to R.string.country_bg, "br" to R.string.country_br,
        "ca" to R.string.country_ca, "cl" to R.string.country_cl, "co" to R.string.country_co,
        "de" to R.string.country_de, "dk" to R.string.country_dk, "es" to R.string.country_es,
        "fi" to R.string.country_fi, "fr" to R.string.country_fr, "gb" to R.string.country_gb,
        "gh" to R.string.country_gh, "ie" to R.string.country_ie, "it" to R.string.country_it,
        "jp" to R.string.country_jp, "kr" to R.string.country_kr, "mx" to R.string.country_mx,
        "my" to R.string.country_my, "nl" to R.string.country_nl, "no" to R.string.country_no,
        "nz" to R.string.country_nz, "pe" to R.string.country_pe, "ph" to R.string.country_ph,
        "pt" to R.string.country_pt, "se" to R.string.country_se, "sg" to R.string.country_sg,
        "th" to R.string.country_th, "us" to R.string.country_us, "za" to R.string.country_za,
    )

    fun normalize(code: String) = code.lowercase(Locale.US).let { if (it == "uk") "gb" else it }

    @DrawableRes
    fun flag(code: String): Int? = flags[normalize(code)]

    fun name(context: Context, code: String, fallback: String = ""): String =
        names[normalize(code)]?.let { context.getString(it) } ?: fallback.ifEmpty { code.uppercase(Locale.US) }

    // Any country's name in the app's language: ours for Mozilla's
    // locations, else the system's.
    fun anyName(context: Context, code: String): String {
        val c = normalize(code)
        names[c]?.let { return context.getString(it) }
        val locale = context.resources.configuration.locales[0] ?: Locale.getDefault()
        val region = c.uppercase(Locale.US)
        val name = runCatching { Locale.Builder().setRegion(region).build().getDisplayCountry(locale) }.getOrNull()
        return name?.takeIf { it.isNotBlank() && it != region } ?: region
    }

    // The flag as an emoji (two regional indicator letters); empty for
    // anything that is not two letters.
    fun emoji(code: String): String {
        val c = code.uppercase(Locale.US)
        if (c.length != 2 || c.any { it !in 'A'..'Z' }) return ""
        return String(Character.toChars(0x1F1E6 + (c[0] - 'A'))) + String(Character.toChars(0x1F1E6 + (c[1] - 'A')))
    }

    // "Belgium, Brussels": the city in English, and only when the server
    // list names one.
    fun label(context: Context, code: String, city: String, fallback: String = ""): String {
        val country = name(context, code, fallback)
        return if (city.isBlank()) country else context.getString(R.string.city_country, country, city.trim())
    }
}

@Composable
fun Flag(code: String, modifier: Modifier = Modifier, size: Dp = 28.dp) {
    val res = Countries.flag(code)
    if (res != null) {
        Image(painterResource(res), null, modifier.size(size))
    } else {
        Icon(painterResource(Ic.globe), null, modifier.size(size))
    }
}
