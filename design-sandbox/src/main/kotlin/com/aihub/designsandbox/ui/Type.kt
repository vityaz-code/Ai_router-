@file:OptIn(ExperimentalTextApi::class)

package com.aihub.designsandbox.ui

import androidx.compose.material3.Typography
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.aihub.designsandbox.R

/** Commissioner. Ось FLAR расширяет концы штрихов: 0 в тексте, 100 в заголовке экрана. */
private fun commissioner(weight: Int, flare: Float) = Font(
    R.font.commissioner, FontWeight(weight),
    variationSettings = FontVariation.Settings(FontVariation.weight(weight), FontVariation.Setting("FLAR", flare)),
)

private val Sans = FontFamily(commissioner(400, 0f), commissioner(600, 0f))
private val Flared = FontFamily(commissioner(780, 100f))
val Mono = FontFamily(Font(R.font.jetbrains_mono))

/** Цифры одной ширины: счётчики, квоты и сроки не дёргаются, когда меняются. */
private const val TABULAR = "tnum"

// В приложении ровно три размера. Подзаголовок отличается от текста весом, а не размером.
private val Title = TextStyle(fontFamily = Flared, fontWeight = FontWeight(780), fontSize = 32.sp, lineHeight = 36.sp)
private val Body = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Normal, fontSize = 17.sp, lineHeight = 25.sp, fontFeatureSettings = TABULAR)
private val Strong = Body.copy(fontWeight = FontWeight.SemiBold)
private val Small = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.sp, fontFeatureSettings = TABULAR)

val HubType = Typography(
    displayLarge = Title, displayMedium = Title, displaySmall = Title,
    headlineLarge = Title, headlineMedium = Title, headlineSmall = Title,
    titleLarge = Strong, titleMedium = Strong, titleSmall = Strong,
    bodyLarge = Body, bodyMedium = Small, bodySmall = Small,
    labelLarge = Strong, labelMedium = Small, labelSmall = Small,
)
