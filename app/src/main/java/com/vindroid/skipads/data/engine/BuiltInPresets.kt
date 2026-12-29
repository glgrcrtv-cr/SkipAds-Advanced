package com.vindroid.skipads.data.engine

import com.vindroid.skipads.data.model.AppPreset
import com.vindroid.skipads.data.model.SkipAction

object BuiltInPresets {
    const val ID_FACEBOOK = "facebook"
    const val ID_INSTAGRAM = "instagram"
    const val ID_YOUTUBE = "youtube"
    const val ID_GOOGLE_DISCOVER = "google_discover"

    val defaultPresets: List<AppPreset> = listOf(
        AppPreset(
            id = ID_YOUTUBE,
            displayName = "YouTube",
            packageNames = setOf("com.google.android.youtube"),
            description = "Pulsa al instante Saltar anuncio / Skip Ad y cierra banners patrocinados.",
            defaultAction = SkipAction.CLICK,
            keywords = listOf("Saltar anuncio", "Omitir anuncio", "Skip Ad", "Skip Ads", "Saltar", "Omitir", "跳过"),
            regexPatterns = listOf(
                """^(saltar|omitir|skip)(\s+ad(s)?|\s+anuncio)?$""",
                """^cerrar\s+anuncio$"""
            ),
            enabled = true
        ),
        AppPreset(
            id = ID_INSTAGRAM,
            displayName = "Instagram",
            packageNames = setOf("com.instagram.android"),
            description = "Detecta publicaciones y Reels patrocinados y los cierra con la secuencia de toques (menú, Ocultar anuncio, motivo); si falla, desliza.",
            defaultAction = SkipAction.CLOSE_AD,
            keywords = listOf("Publicidad", "Patrocinado", "Sponsored", "Promoción"),
            regexPatterns = listOf(
                """^(publicidad|patrocinado|sponsored)$""",
                """^publicación\s+sugerida$"""
            ),
            enabled = true
        ),
        AppPreset(
            id = ID_FACEBOOK,
            displayName = "Facebook",
            packageNames = setOf("com.facebook.katana", "com.facebook.lite"),
            description = "Cierra tarjetas de Publicidad / Sponsored con la secuencia de toques (menú, Ocultar anuncio, motivo); si falla, desliza.",
            defaultAction = SkipAction.CLOSE_AD,
            keywords = listOf("Publicidad", "Patrocinado", "Sponsored", "Ocultar anuncio", "Hide ad"),
            regexPatterns = listOf(
                """^(publicidad|patrocinado|sponsored)$""",
                """^(sugerencia\s+para\s+ti|suggested\s+for\s+you)$"""
            ),
            enabled = true
        ),
        AppPreset(
            id = ID_GOOGLE_DISCOVER,
            displayName = "Google Discover",
            packageNames = setOf("com.google.android.googlequicksearchbox"),
            description = "Identifica tarjetas de anuncio/patrocinadas en el feed de Discover y avanza al contenido.",
            defaultAction = SkipAction.CLOSE_AD,
            keywords = listOf("Patrocinado", "Sponsored", "Anuncio", "Promoted"),
            regexPatterns = listOf(
                """^(anuncio|patrocinado|sponsored|promoted)$"""
            ),
            enabled = true
        )
    )
}
