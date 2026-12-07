package com.hark.vpn

/** Arman core failure codes (DASHBOARD.md, "Failure codes" / state codes / sign-in error codes) -> Persian messages. */
object ArmanErrors {
    fun messageFor(code: String): Int = when (code) {
        "no_network" -> R.string.moz_err_no_network
        "unreachable" -> R.string.moz_err_unreachable
        "inside_vpn" -> R.string.moz_err_inside_vpn
        "refused" -> R.string.moz_err_refused
        "location_refused" -> R.string.moz_err_location_refused
        "sign_in" -> R.string.moz_err_sign_in
        "quota" -> R.string.moz_err_quota
        "not_entitled" -> R.string.moz_err_not_entitled
        "region" -> R.string.moz_err_region
        "server" -> R.string.moz_err_server
        "no_account", "no_accounts", "no_usable_account" -> R.string.err_no_account
        "waiting_for_network" -> R.string.moz_err_no_network
        else -> R.string.moz_err_other
    }

    fun signInMessage(code: String): Int = when (code) {
        "no_account" -> R.string.si_err_no_account
        "wrong_password" -> R.string.si_err_wrong_password
        "no_password" -> R.string.si_err_no_password
        "too_many_attempts" -> R.string.si_err_too_many
        "unblock_code_rejected", "wrong_code", "wrong_totp" -> R.string.si_err_wrong_code
        "too_many_codes" -> R.string.si_err_too_many_codes
        "timed_out" -> R.string.si_err_timed_out
        "network" -> R.string.si_err_network
        "blocked", "token_blocked" -> R.string.si_err_blocked
        else -> 0
    }
}
