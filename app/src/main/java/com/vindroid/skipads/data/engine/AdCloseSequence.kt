package com.vindroid.skipads.data.engine

/**
 * Text patterns for the "close the ad" tap sequence run by the accessibility service:
 *
 *   1. tap the ad's overflow button            (MENU)
 *   2. tap "Ocultar anuncio" / "Hide ad" / ... (HIDE, first pattern that is on screen wins)
 *   3. tap the reason "No es relevante" / ...  (REASON, optional screen)
 *   4. tap a confirmation button if one shows  (CONFIRM, optional)
 *
 * HIDE / REASON are ordered by preference. All patterns are case-insensitive.
 */
object AdCloseSequence {
    private fun rx(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE)

    val MENU: Regex = rx(
        """^(más|mas|more|menú|menu|⋯|…|\.\.\.)$""" +
            """|(más|more)\s+(opciones|options|acciones|actions)""" +
            """|opciones\s+(del|de\s+la)\s+(anuncio|publicación)""" +
            """|(acciones|actions)\s+(para|for)""" +
            """|men[úu]\s+de\s+acci[óo]n|action\s+menu|ad\s+options|ajustes\s+del\s+anuncio|tres\s+puntos|three\s+dots"""
    )

    val HIDE: List<Regex> = listOf(
        rx("""ocultar\s+(este\s+|el\s+|la\s+|ese\s+)?(anuncio|publicidad)|hide\s+(this\s+|the\s+)?ad"""),
        rx("""no\s+quiero\s+ver\s+(este\s+|esta\s+|más\s+)?(anuncio|publicidad)|don'?t\s+want\s+to\s+see\s+this\s+ad|ver\s+menos\s+anuncios|see\s+fewer\s+ads"""),
        rx("""^(ocultar|hide)$"""),
        rx("""^(bloquear|block)(\s+anuncio|\s+anunciante|\s+ad)?$"""),
        rx("""^(no\s+me\s+interesa|not\s+interested)|dejar\s+de\s+ver|stop\s+seeing|ocultar\s+publicación|hide\s+post""")
    )

    val REASON: List<Regex> = listOf(
        rx("""^(no\s+es\s+relevante|irrelevante|not\s+relevant|isn'?t\s+relevant)"""),
        rx("""^(repetitivo|repetitive|ya\s+lo\s+vi|seen\s+this\s+ad)"""),
        rx("""^(no\s+me\s+interesa|not\s+interested)""")
    )

    val CONFIRM: List<Regex> = listOf(
        rx("""^(listo|hecho|done|aceptar|enviar|submit|cerrar|close)$""")
    )

    const val MENU_TIMEOUT_MS = 2_500L
    const val REASON_TIMEOUT_MS = 1_500L
    const val CONFIRM_TIMEOUT_MS = 700L
    const val MAX_ANCESTOR_LEVELS = 12
    const val MAX_NODES_PER_SEARCH = 1_500
}
