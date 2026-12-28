package com.aihub.designsandbox.ui

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Всё, от чего зависит, можно ли тратить GPU на стекло. */
data class DeviceTraits(
    val sdk: Int,
    val lowRam: Boolean,
    val hardwareCanvas: Boolean,
    val softwareGpu: Boolean,
    val powerSave: Boolean,
    val reducedMotion: Boolean,
)

/**
 * Что разрешено рисовать. По умолчанию ничего. depth - объём: фон с мягким светом, градиенты, блики на кромках.
 * Он почти бесплатный и не зависит от GPU. merge - живое стекло:
 * слияние слоёв кнопки, прозрачные под пальцем линза и бегунки, с Android 12. blur и refraction включаются, только когда устройство их потянет.
 */
data class Effects(
    val motion: Boolean = false, val depth: Boolean = false, val merge: Boolean = false, val blur: Boolean = false, val refraction: Boolean = false,
    val surface: Float = 0.8f, val rim: Float = 1f, val ambient: Float = 1f, val mergeMillis: Int = 140, val stiffness: Float = 380f,
    val haptic: Strength = Strength.MEDIUM,
) {
    /** Возврат линзы и бегунка на место: с лёгким перелётом или сразу. */
    fun settle(): AnimationSpec<Float> = if (motion) spring(dampingRatio = 0.78f, stiffness = stiffness) else snap()

    companion object {
        fun of(device: DeviceTraits): Effects {
            val glass = !device.reducedMotion && !device.lowRam && !device.powerSave &&
                device.hardwareCanvas && !device.softwareGpu
            return Effects(
                motion = !device.reducedMotion,
                depth = !device.reducedMotion && !device.lowRam,
                merge = !device.reducedMotion && !device.lowRam && device.sdk >= Build.VERSION_CODES.S,
                blur = glass && device.sdk >= Build.VERSION_CODES.S, // RenderEffect
                refraction = glass && device.sdk >= Build.VERSION_CODES.TIRAMISU, // RuntimeShader
            )
        }
    }
}

val LocalEffects = staticCompositionLocalOf { Effects() }

/** Следит за системными настройками: "Удалить анимации" и энергосбережение действуют сразу. */
@Composable
fun rememberEffects(tuning: Tuning): Effects {
    val view = LocalView.current
    val context = view.context.applicationContext
    var reduced by remember { mutableStateOf(reducedMotion(context)) }
    var saving by remember { mutableStateOf(powerSave(context)) }
    var hardware by remember { mutableStateOf(false) }
    var softwareGpu by remember { mutableStateOf(true) }
    DisposableEffect(context) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                reduced = reducedMotion(context)
            }
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                saving = powerSave(context)
            }
        }
        val setting = Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE)
        context.contentResolver.registerContentObserver(setting, false, observer)
        context.registerReceiver(receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        onDispose {
            context.contentResolver.unregisterContentObserver(observer)
            context.unregisterReceiver(receiver)
        }
    }
    LaunchedEffect(view) {
        hardware = view.isHardwareAccelerated
        softwareGpu = withContext(Dispatchers.Default) { SoftwareGpu.detected }
    }
    return remember(reduced, saving, hardware, softwareGpu, tuning) {
        val lowRam = context.getSystemService(ActivityManager::class.java).isLowRamDevice || tuning.lowRam
        Effects.of(DeviceTraits(Build.VERSION.SDK_INT, lowRam, hardware, softwareGpu, saving, reduced || tuning.reducedMotion)).copy(
            surface = tuning.surface, rim = tuning.rim, ambient = tuning.ambient,
            mergeMillis = tuning.mergeMillis, stiffness = tuning.stiffness, haptic = tuning.haptic,
        )
    }
}

/** Пункт "Удалить анимации" в специальных возможностях обнуляет этот множитель. */
private fun reducedMotion(context: Context) =
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

private fun powerSave(context: Context) = context.getSystemService(PowerManager::class.java).isPowerSaveMode

/**
 * Холст может называться аппаратным, хотя рисует процессор: так бывает в эмуляторах и на
 * устройствах без драйвера. Это видно только по имени GPU. Не удалось узнать - считаем, что рисует процессор.
 */
private object SoftwareGpu {
    val detected: Boolean by lazy { isSoftware(runCatching { renderer() }.getOrNull()) }

    private fun renderer(): String? {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return null
        val configs = arrayOfNulls<EGLConfig>(1)
        val attributes = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE,
        )
        if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, IntArray(1), 0)) return null
        val context = EGL14.eglCreateContext(
            display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
        )
        val surface = EGL14.eglCreatePbufferSurface(
            display, configs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
        )
        try {
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return null
            return GLES20.glGetString(GLES20.GL_RENDERER)
        } finally {
            // Сам display не закрывается: он общий с отрисовкой приложения.
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
        }
    }
}

fun isSoftware(renderer: String?): Boolean =
    renderer.isNullOrBlank() || listOf("swiftshader", "llvmpipe", "softpipe", "software").any { it in renderer.lowercase() }

/** Сила отклика: разные системные щелчки. Насколько они отличаются, решает телефон. */
enum class Strength(val label: String, val tick: Int, val select: Int) {
    OFF("Нет", 0, 0),
    SOFT("Мягко", if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_FREQUENT_TICK else FAINT, FAINT),
    MEDIUM("Средне", if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK else HapticFeedbackConstants.CLOCK_TICK, HapticFeedbackConstants.CLOCK_TICK),
    STRONG("Сильно", HapticFeedbackConstants.CONTEXT_CLICK, HapticFeedbackConstants.LONG_PRESS),
}

private val FAINT get() = if (Build.VERSION.SDK_INT >= 27) HapticFeedbackConstants.TEXT_HANDLE_MOVE else HapticFeedbackConstants.CLOCK_TICK

/**
 * Отклик через View: система сама промолчит, если пользователь выключил вибрацию от касаний.
 * Без анимаций остаются только события (выбор, порог, подтверждение), частые щелчки при ведении убраны.
 */
class Haptics(private val view: View, private val motion: Boolean, private val strength: Strength) {
    /** Бегунок прошёл деление. */
    fun tick() {
        if (motion) perform(strength.tick)
    }

    fun select() = perform(strength.select)

    /** Дальше отпускать - значит подтвердить. */
    fun threshold() = perform(
        if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE else HapticFeedbackConstants.CONTEXT_CLICK,
    )

    fun confirm() = perform(if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.LONG_PRESS)

    private fun perform(constant: Int) {
        if (strength != Strength.OFF) view.performHapticFeedback(constant)
    }
}

@Composable
fun rememberHaptics(): Haptics {
    val view = LocalView.current
    val effects = LocalEffects.current
    return remember(view, effects.motion, effects.haptic) { Haptics(view, effects.motion, effects.haptic) }
}
