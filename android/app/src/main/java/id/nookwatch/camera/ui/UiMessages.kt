package id.nookwatch.camera.ui

import android.content.Context
import id.nookwatch.camera.R
import id.nookwatch.camera.core.ThermalError
import id.nookwatch.camera.core.ValidationCode
import id.nookwatch.camera.core.ValidationIssue
import id.nookwatch.camera.net.ApiException

/** Maps pure-JVM validation issues to localised Android string resources. */
fun Context.formatValidation(issue: ValidationIssue?): String? {
    if (issue == null) return null
    val arg = issue.arg.orEmpty()
    val schemes by lazy { getString(R.string.err_scheme_list) }
    return when (issue.code) {
        ValidationCode.ICE_EMPTY -> getString(R.string.err_ice_empty)
        ValidationCode.ICE_TOO_LONG -> getString(R.string.err_ice_too_long)
        ValidationCode.ICE_SPACE -> getString(R.string.err_ice_space, arg)
        ValidationCode.ICE_UNSUPPORTED_CHARS -> getString(R.string.err_ice_unsupported_chars, arg)
        ValidationCode.ICE_NO_SCHEME -> getString(R.string.err_ice_no_scheme, arg, schemes)
        ValidationCode.ICE_BAD_SCHEME -> getString(R.string.err_ice_bad_scheme, arg, schemes)
        ValidationCode.ICE_MULTI_QUERY -> getString(R.string.err_ice_multi_query, arg)
        ValidationCode.ICE_STUN_PARAMS -> getString(R.string.err_ice_stun_params, arg)
        ValidationCode.ICE_BAD_TRANSPORT -> getString(R.string.err_ice_bad_transport)
        ValidationCode.ICE_HOST_EMPTY -> getString(R.string.err_ice_host_empty, arg)
        ValidationCode.ICE_BAD_HOST_CHARS -> getString(R.string.err_ice_bad_host_chars, arg)
        ValidationCode.ICE_IPV6_UNCLOSED -> getString(R.string.err_ice_ipv6_unclosed)
        ValidationCode.ICE_IPV6_INVALID -> getString(R.string.err_ice_ipv6_invalid)
        ValidationCode.ICE_IPV6_BAD_PORT -> getString(R.string.err_ice_ipv6_bad_port)
        ValidationCode.ICE_PORT_EMPTY -> getString(R.string.err_ice_port_empty)
        ValidationCode.ICE_BAD_HOST -> getString(R.string.err_ice_bad_host, arg)
        ValidationCode.ICE_BAD_PORT -> getString(R.string.err_ice_bad_port)
        ValidationCode.TURN_URLS_REQUIRED -> getString(R.string.err_turn_urls_required)
        ValidationCode.TURN_USER_REQUIRED -> getString(R.string.err_turn_user_required)
        ValidationCode.TURN_USER_TOO_LONG -> getString(R.string.err_turn_user_too_long)
        ValidationCode.TURN_CRED_REQUIRED -> getString(R.string.err_turn_cred_required)
        ValidationCode.TURN_CRED_TOO_LONG -> getString(R.string.err_turn_cred_too_long)
        ValidationCode.SIG_REQUIRED -> getString(R.string.err_sig_required)
        ValidationCode.SIG_SPACE -> getString(R.string.err_sig_space)
        ValidationCode.SIG_INVALID -> getString(R.string.err_sig_invalid)
        ValidationCode.SIG_WS_PLAIN -> getString(R.string.err_sig_ws_plain)
        ValidationCode.SIG_HTTP_PLAIN -> getString(R.string.err_sig_http_plain)
        ValidationCode.SIG_BAD_SCHEME -> getString(R.string.err_sig_bad_scheme)
        ValidationCode.SIG_EXTRA_PARTS -> getString(R.string.err_sig_extra_parts)
        ValidationCode.NAME_REQUIRED -> getString(R.string.err_name_required, arg)
        ValidationCode.NAME_TOO_LONG -> getString(R.string.err_name_too_long, arg)
        ValidationCode.NAME_UNSUPPORTED_CHARS -> getString(R.string.err_name_unsupported, arg)
        ValidationCode.ENROLL_TOO_SHORT -> getString(R.string.err_enroll_too_short)
        ValidationCode.ENROLL_TOO_LONG -> getString(R.string.err_enroll_too_long)
        ValidationCode.ENROLL_UNSUPPORTED_CHARS -> getString(R.string.err_enroll_unsupported)
    }
}

fun Context.formatThermalError(error: ThermalError?): String? = when (error) {
    null -> null
    ThermalError.NOT_A_NUMBER -> getString(R.string.err_thermal_nan)
    ThermalError.OUT_OF_RANGE -> getString(R.string.err_thermal_range)
    ThermalError.CUTOFF_TOO_CLOSE -> getString(R.string.err_thermal_gap)
    ThermalError.BAD_HYSTERESIS -> getString(R.string.err_thermal_hysteresis)
}

fun Context.describeApiError(e: Throwable): String = when {
    e !is ApiException -> getString(R.string.err_api_generic)
    e.status == 0 -> getString(R.string.err_api_network)
    e.code == "enroll_token_required" -> getString(R.string.err_api_enroll)
    e.code == "session_revoked" -> getString(R.string.err_api_revoked)
    e.code == "unauthorized" -> getString(R.string.err_api_unauthorized)
    e.code == "rate_limited" -> getString(R.string.err_api_rate_limited)
    e.code == "bad_name" -> getString(R.string.err_api_bad_name)
    e.code == "origin_not_allowed" -> getString(R.string.err_api_origin)
    e.code == "ice_unavailable" -> getString(R.string.err_api_ice_unavailable)
    e.status >= 500 -> getString(R.string.err_api_server, e.status)
    else -> getString(R.string.err_api_rejected, "${e.status}${e.code?.let { " $it" } ?: ""}")
}
