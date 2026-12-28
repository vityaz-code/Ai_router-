package com.aihub.designsandbox.ui

import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.graphics.compositeOver
import java.util.Locale

/** Всё, что крутит панель настройки. Значения по умолчанию - те, что сейчас в ai-hub. */
data class Tuning(
    val surface: Float = 0.8f,
    val rim: Float = 1f,
    val ambient: Float = 1f,
    val mergeMillis: Int = 140,
    val stiffness: Float = 380f,
    val haptic: Strength = Strength.MEDIUM,
    val lowRam: Boolean = false,
    val reducedMotion: Boolean = false,
) {
    /** Код на Compose для буфера обмена. Упрощения сюда не входят: они зависят от телефона, а не от дизайна. */
    fun code(): String {
        fun number(value: Float) = String.format(Locale.ROOT, "%.2ff", value)
        val haptics = when (haptic) {
            Strength.OFF -> "нет"
            Strength.SOFT -> "TEXT_HANDLE_MOVE, шкала SEGMENT_FREQUENT_TICK"
            Strength.MEDIUM -> "CLOCK_TICK, шкала SEGMENT_TICK"
            Strength.STRONG -> "LONG_PRESS, шкала CONTEXT_CLICK"
        }
        return """
            // ai-hub Glass Sandbox
            internal const val CARD_ALPHA = ${number(surface)}
            internal const val RIM_OPACITY = ${number(rim)}
            internal const val AMBIENT = ${number(ambient)}
            internal const val MERGE_MILLIS = $mergeMillis
            fun settle() = spring<Float>(dampingRatio = 0.78f, stiffness = ${number(stiffness).replace(".00f", "f")})
            // HapticFeedbackConstants: $haptics
        """.trimIndent()
    }

    /** Контраст серого текста на карточке над самым светлым местом фона. */
    fun mutedContrast(): Float {
        val behind = wash(WashTop, ambient)
        val card = SHEEN.compositeOver(HubColors.surfaceContainer.copy(alpha = surface).compositeOver(behind))
        return contrast(HubColors.onSurfaceVariant, card)
    }

    companion object {
        /** Настройки переживают поворот экрана. */
        val saver: Saver<Tuning, Any> = listSaver(
            { listOf(it.surface, it.rim, it.ambient, it.mergeMillis, it.stiffness, it.haptic.name, it.lowRam, it.reducedMotion) },
            {
                Tuning(
                    it[0] as Float, it[1] as Float, it[2] as Float, it[3] as Int, it[4] as Float,
                    Strength.valueOf(it[5] as String), it[6] as Boolean, it[7] as Boolean,
                )
            },
        )
    }
}
