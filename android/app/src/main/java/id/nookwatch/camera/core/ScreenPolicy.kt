package id.nookwatch.camera.core

/** Top-level screens hosted by MainActivity. */
enum class UnitScreen {
    SETUP,
    CAMERA,
    SETTINGS,
}

/**
 * Screens that can display or accept secrets (enrollment token on SETUP,
 * BYO-TURN credentials on SETTINGS) must set FLAG_SECURE so Android does not
 * capture them in screenshots, screen recordings, or Recents thumbnails.
 */
fun UnitScreen.requiresSecureWindow(): Boolean = this == UnitScreen.SETUP || this == UnitScreen.SETTINGS
