package com.jadzumi.video

import android.animation.ValueAnimator
import android.content.SharedPreferences
import android.content.res.Configuration
import android.provider.Settings
import android.util.LruCache
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Jadzumi Fluidity 2.0 — Motion Core Specification Tokens */
object JadzumiMotion {
    val StandardEasing = CubicBezierEasing(0.2f, 0.0f, 0.0f, 1.0f)
    val EmphasizedEntranceEasing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1.0f)
    val ExitEasing = CubicBezierEasing(0.4f, 0.0f, 1.0f, 1.0f)
    val PhysicalGeometryEasing = EmphasizedEntranceEasing
    val FluidSpatialEasing = CubicBezierEasing(0.19f, 1.0f, 0.22f, 1.0f)
    /** C2/G2 quintic smootherstep: zero velocity and zero acceleration at endpoints. */
    val G2SmoothEasing = Easing { t ->
        val x = t.coerceIn(0f, 1f)
        x * x * x * (x * (x * 6f - 15f) + 10f)
    }
    /** Quintic decelerate curve for smooth G2 arrivals. */
    val G2DecelerateEasing = Easing { t ->
        val inv = (1f - t.coerceIn(0f, 1f))
        1f - inv * inv * inv * inv * inv
    }

    // Core Fluidity 2.0 duration hierarchy
    const val TouchFeedbackDurationMs = 110
    const val ButtonPressDurationMs = 140
    const val CardInteractionMs = 200
    const val SlidingSelectionMs = 250
    const val ScreenNavDurationMs = 320
    const val ArtworkCrossfadeMs = 380
    const val ThemeBloomDurationMs = 460
    const val ContentExpansionMs = 380

    // Specialized component durations
    const val PlayPauseMorphDurationMs = 220
    const val TabNavDurationMs = 320
    const val FilterSelectDurationMs = 240
    const val PanelDurationMs = 280
    const val ContainerExpansionMs = 380
    const val PosterMorphDurationMs = 420
    const val PlayerDismissDurationMs = 380
    const val EpisodeExpansionMs = 320
    const val InspectorRevealMs = 320
    const val AmbientBlendDurationMs = 460
    const val HudRevealDurationMs = 220
    const val HudHideDurationMs = 180
    const val IconMorphDurationMs = 200

    fun <T> springForPreset(preset: String): SpringSpec<T> {
        return when (preset) {
            "Subtle" -> spring(dampingRatio = 1.00f, stiffness = 600f)
            "Expressive" -> spring(dampingRatio = 0.70f, stiffness = 300f)
            else -> spring(dampingRatio = 0.85f, stiffness = 400f) // Balanced (Default)
        }
    }

    internal fun <T> fluidSpring(style: MotionStyle): FiniteAnimationSpec<T> =
        if (!style.enabled) snap() else springForPreset(style.preset)

    internal fun <T> snappySpring(style: MotionStyle): FiniteAnimationSpec<T> {
        if (!style.enabled) return snap()
        return when (style.preset) {
            "Subtle" -> spring(dampingRatio = 1.00f, stiffness = 750f)
            "Expressive" -> spring(dampingRatio = 0.74f, stiffness = 440f)
            else -> spring(dampingRatio = 0.84f, stiffness = 540f)
        }
    }

    internal fun <T> gentleSpring(style: MotionStyle): FiniteAnimationSpec<T> {
        if (!style.enabled) return snap()
        return when (style.preset) {
            "Subtle" -> spring(dampingRatio = 1.00f, stiffness = 480f)
            "Expressive" -> spring(dampingRatio = 0.76f, stiffness = 260f)
            else -> spring(dampingRatio = 0.88f, stiffness = 340f)
        }
    }

    internal fun <T> motionTween(
        durationMs: Int,
        easing: Easing = StandardEasing,
        style: MotionStyle
    ): FiniteAnimationSpec<T> =
        if (!style.enabled) snap() else tween(durationMillis = durationMs, easing = easing)
}

/**
 * Shared-Axis X Spring Motion Specification
 * Delivers silky 6% horizontal displacement with interruption-safe spring and cubic bezier crossfade.
 */
fun sharedAxisTransition(
    isForward: Boolean,
    dampingRatio: Float = 0.85f,
    offsetFraction: Float = 0.06f,
    stiffness: Float = 380f
): ContentTransform {
    val entranceEasing = JadzumiMotion.FluidSpatialEasing
    val exitEasing = FastOutLinearInEasing
    val springSpec = spring<IntOffset>(dampingRatio = dampingRatio, stiffness = stiffness)

    return (slideInHorizontally(animationSpec = springSpec) { fullWidth ->
        if (isForward) (fullWidth * offsetFraction).toInt() else (-fullWidth * offsetFraction).toInt()
    } + fadeIn(animationSpec = tween(JadzumiMotion.ScreenNavDurationMs, easing = entranceEasing)))
        .togetherWith(
            slideOutHorizontally(animationSpec = springSpec) { fullWidth ->
                if (isForward) (-fullWidth * offsetFraction).toInt() else (fullWidth * offsetFraction).toInt()
            } + fadeOut(animationSpec = tween(220, easing = exitEasing))
        )
}

internal data class MotionStyle(
    val enabled: Boolean = false,
    val preset: String = "Balanced",
    val light: Boolean = true
) {
    val expressive: Boolean get() = preset == "Expressive"
    val damping: Float get() = when (preset) {
        "Subtle" -> 1.00f
        "Expressive" -> 0.70f
        else -> 0.85f
    }
    val stiffness: Float get() = when (preset) {
        "Subtle" -> 600f
        "Expressive" -> 300f
        else -> 400f
    }
}
internal val LocalMotionStyle = staticCompositionLocalOf { MotionStyle() }

@OptIn(ExperimentalSharedTransitionApi::class)
internal val LocalSharedTransitionScope = staticCompositionLocalOf<SharedTransitionScope?> { null }
internal val LocalAnimatedVisibilityScope = staticCompositionLocalOf<AnimatedVisibilityScope?> { null }

/**
 * Clean Form-Factor Architecture (PhoneLayout vs TabletLayout)
 * Aligned with WindowSizeClass (<600dp vs >=600dp) so phones stay ergonomic even in landscape,
 * and tablets/unfolded foldables keep panoramic multi-column layouts.
 */
internal data class JadzumiFormFactor(
    val isPhoneDevice: Boolean,
    val isLandscape: Boolean,
    val isTablet: Boolean,
    val isCompactWidth: Boolean,
    val showMobileBottomBar: Boolean,
    val useMobileHeader: Boolean,
    val contentWidth: Dp
)

@Composable
internal fun rememberFormFactor(contentWidth: Dp): JadzumiFormFactor {
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val isPhoneDevice = configuration.smallestScreenWidthDp < 600
    val isCompactWidth = contentWidth < 600.dp || configuration.screenWidthDp.dp < 600.dp
    val isTablet = !isPhoneDevice && (contentWidth >= 600.dp || configuration.smallestScreenWidthDp >= 600)
    val showMobileBottomBar = isPhoneDevice && !isLandscape
    val useMobileHeader = isPhoneDevice || contentWidth < 720.dp || !isLandscape
    return remember(isPhoneDevice, isLandscape, isTablet, isCompactWidth, showMobileBottomBar, useMobileHeader, contentWidth) {
        JadzumiFormFactor(
            isPhoneDevice = isPhoneDevice,
            isLandscape = isLandscape,
            isTablet = isTablet,
            isCompactWidth = isCompactWidth,
            showMobileBottomBar = showMobileBottomBar,
            useMobileHeader = useMobileHeader,
            contentWidth = contentWidth
        )
    }
}

@Composable internal fun rememberMotionStyle(reduced: Boolean, lively: Boolean): MotionStyle {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("appearance", 0) }
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> revision++ }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return remember(revision, reduced, lively) {
        val motionPreset = prefs.getString("motionPreset", "Balanced") ?: "Balanced"
        val animatorScale = runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        }.getOrDefault(1f)
        MotionStyle(
            enabled = !reduced && lively && ValueAnimator.areAnimatorsEnabled() && animatorScale > 0f,
            preset = motionPreset,
            light = prefs.getBoolean("touchLight", true)
        )
    }
}

/** Observes touch press smoothly without hijacking or fighting scroll gestures. */
internal fun Modifier.touchMotion(pressedScale: Float = 0.965f): Modifier = composed {
    val style = LocalMotionStyle.current
    if (!style.enabled) return@composed this
    var pressed by remember { mutableStateOf(false) }

    val scale by animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1.0f,
        animationSpec = if (pressed) {
            tween(durationMillis = JadzumiMotion.TouchFeedbackDurationMs, easing = JadzumiMotion.StandardEasing)
        } else {
            JadzumiMotion.snappySpring(style)
        },
        label = "touch feedback scale"
    )
    val highlightAlpha by animateFloatAsState(
        targetValue = if (pressed && style.light) 0.08f else 0f,
        animationSpec = tween(durationMillis = JadzumiMotion.TouchFeedbackDurationMs),
        label = "touch highlight alpha"
    )

    this.pointerInput(Unit) {
        detectTapGestures(
            onPress = {
                pressed = true
                tryAwaitRelease()
                pressed = false
            }
        )
    }.graphicsLayer {
        if (scale != 1.0f) {
            scaleX = scale
            scaleY = scale
        }
    }.drawWithContent {
        drawContent()
        if (highlightAlpha > 0.001f) {
            drawRect(Color(0xFFB79AF7).copy(alpha = highlightAlpha))
        }
    }
}

/** Smooth container size transition for expandable inspector, details, and adaptive reflow panels. */
internal fun Modifier.adaptiveContainerMotion(): Modifier = composed {
    val style = LocalMotionStyle.current
    if (!style.enabled) return@composed this
    this.animateContentSize(
        animationSpec = JadzumiMotion.gentleSpring<IntSize>(style)
    )
}

/** Shared poster element modifier that gracefully no-ops when reduced motion is active. */
@OptIn(ExperimentalSharedTransitionApi::class)
internal fun Modifier.sharedPosterElement(key: String): Modifier = composed {
    val style = LocalMotionStyle.current
    val sharedScope = LocalSharedTransitionScope.current
    val animScope = LocalAnimatedVisibilityScope.current
    if (!style.enabled || sharedScope == null || animScope == null) {
        this
    } else {
        with(sharedScope) {
            this@composed.sharedElement(
                sharedContentState = rememberSharedContentState(key = key),
                animatedVisibilityScope = animScope,
                boundsTransform = { _, _ -> JadzumiMotion.fluidSpring(style) }
            )
        }
    }
}

@Composable
internal fun rememberAmbientColor(
    targetColor: Color,
    durationMs: Int = JadzumiMotion.ArtworkCrossfadeMs,
    label: String = "ambientColor"
): Color {
    val style = LocalMotionStyle.current
    val animated by animateColorAsState(
        targetValue = targetColor,
        animationSpec = JadzumiMotion.motionTween(durationMs, JadzumiMotion.StandardEasing, style),
        label = label
    )
    return animated
}

/** Delegated cleanly to Android native high-refresh rate edge overscroll physics. */
internal fun Modifier.elasticEdge(): Modifier = this

private data class SquircleOutlineKey(
    val widthPx: Int,
    val heightPx: Int,
    val radiusPx: Int,
    val smoothing: Int
)

private object SquircleOutlineCache {
    val cache = LruCache<SquircleOutlineKey, Outline.Generic>(64)
}

/**
 * G2 Continuous-Curvature Squircle Shape (60% corner smoothing by default).
 * Caches generated outlines by pixel dimensions so 120 FPS list scrolling incurs zero path allocation.
 */
class SquircleShape(
    private val cornerRadius: Dp,
    private val smoothing: Float = 0.60f
) : CornerBasedShape(
    topStart = CornerSize(cornerRadius),
    topEnd = CornerSize(cornerRadius),
    bottomEnd = CornerSize(cornerRadius),
    bottomStart = CornerSize(cornerRadius)
) {
    override fun copy(
        topStart: CornerSize,
        topEnd: CornerSize,
        bottomEnd: CornerSize,
        bottomStart: CornerSize
    ): CornerBasedShape = SquircleShape(cornerRadius, smoothing)

    override fun createOutline(
        size: Size,
        topStart: Float,
        topEnd: Float,
        bottomEnd: Float,
        bottomStart: Float,
        layoutDirection: LayoutDirection
    ): Outline {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return Outline.Rectangle(androidx.compose.ui.geometry.Rect.Zero)

        val maxR = minOf(w, h) * 0.5f
        val r = maxOf(topStart, topEnd, bottomEnd, bottomStart).coerceIn(0f, maxR)
        if (r <= 0.5f) return Outline.Rectangle(androidx.compose.ui.geometry.Rect(0f, 0f, w, h))

        val s = smoothing.coerceIn(0f, 1f)
        val key = SquircleOutlineKey(w.toInt(), h.toInt(), r.toInt(), (s * 100).toInt())
        SquircleOutlineCache.cache.get(key)?.let { return it }

        // Corner extent along straight edge before curving; transitions curvature gradually from 0
        val ext = (r * (1f + s * 0.45f)).coerceAtMost(maxR)
        val handle = ext * (0.44f - s * 0.08f)
        val arcHandle = r * 0.55228475f * (1f - s * 0.12f)

        val path = Path().apply {
            // Top-left to top-right
            moveTo(ext, 0f)
            lineTo(w - ext, 0f)
            // Top-right G2 corner
            cubicTo(w - ext + handle, 0f, w - r + arcHandle, 0f, w - r * 0.293f, r * 0.293f)
            cubicTo(w, r - arcHandle, w, ext - handle, w, ext)
            // Right edge
            lineTo(w, h - ext)
            // Bottom-right G2 corner
            cubicTo(w, h - ext + handle, w, h - r + arcHandle, w - r * 0.293f, h - r * 0.293f)
            cubicTo(w - r + arcHandle, h, w - ext + handle, h, w - ext, h)
            // Bottom edge
            lineTo(ext, h)
            // Bottom-left G2 corner
            cubicTo(ext - handle, h, r - arcHandle, h, r * 0.293f, h - r * 0.293f)
            cubicTo(0f, h - r + arcHandle, 0f, h - ext + handle, 0f, h - ext)
            // Left edge
            lineTo(0f, ext)
            // Top-left G2 corner
            cubicTo(0f, ext - handle, 0f, r - arcHandle, r * 0.293f, r * 0.293f)
            cubicTo(r - arcHandle, 0f, ext - handle, 0f, ext, 0f)
            close()
        }
        val outline = Outline.Generic(path)
        SquircleOutlineCache.cache.put(key, outline)
        return outline
    }
}

/** Returns a concentric G2 SquircleShape whose inner radius aligns with the outer container + padding. */
fun concentricSquircle(outerRadius: Dp, insetPadding: Dp, smoothing: Float = 0.60f): SquircleShape {
    val inner = (outerRadius - insetPadding).coerceAtLeast(4.dp)
    return SquircleShape(inner, smoothing)
}

/**
 * Material 3 Expressive 10-lobe Scallop Shape for organic HDR / 4K / DV badges.
 */
object ScallopBadgeShape : Shape {
    private val cache = LruCache<Int, Outline.Generic>(16)

    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return Outline.Rectangle(androidx.compose.ui.geometry.Rect.Zero)
        val dim = minOf(w, h).toInt()
        cache.get(dim)?.let { return it }

        val cx = w / 2f
        val cy = h / 2f
        val baseR = minOf(w, h) * 0.44f
        val amp = minOf(w, h) * 0.06f
        val lobes = 10
        val steps = 120
        val path = Path()
        for (i in 0..steps) {
            val theta = (2.0 * Math.PI * i) / steps
            val r = baseR + amp * kotlin.math.cos(lobes * theta).toFloat()
            val x = cx + r * kotlin.math.cos(theta).toFloat()
            val y = cy + r * kotlin.math.sin(theta).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        val outline = Outline.Generic(path)
        cache.put(dim, outline)
        return outline
    }
}

/**
 * Material 3 Expressive Wavy Progress Bar.
 * Draws a sinusoidal active track followed by a clean straight remaining track.
 */
@Composable
fun WavyExpressiveProgressBar(
    progress: Float,
    activeColor: Color,
    trackColor: Color,
    modifier: Modifier = Modifier,
    waveAmplitudeDp: Dp = 2.2.dp,
    strokeWidthDp: Dp = 3.2.dp
) {
    val wavePath = remember { Path() }
    Canvas(modifier = modifier.height(14.dp)) {
        val clamped = progress.coerceIn(0f, 1f)
        val yCenter = size.height / 2f
        val amp = waveAmplitudeDp.toPx()
        val stroke = strokeWidthDp.toPx()
        val activeW = size.width * clamped

        // Remaining straight track
        if (activeW < size.width) {
            drawLine(
                color = trackColor,
                start = Offset((activeW + stroke).coerceAtMost(size.width), yCenter),
                end = Offset(size.width, yCenter),
                strokeWidth = stroke * 0.85f,
                cap = StrokeCap.Round
            )
        }

        // Active wavy track
        if (activeW > 1f) {
            wavePath.reset()
            val wavelength = 14.dp.toPx().coerceAtLeast(8f)
            val twoPiOverLambda = (2.0 * Math.PI / wavelength).toFloat()
            val step = 3f
            var x = 0f
            wavePath.moveTo(0f, yCenter)
            while (x <= activeW) {
                val y = yCenter + amp * kotlin.math.sin(x * twoPiOverLambda)
                wavePath.lineTo(x, y)
                x += step
            }
            val endY = yCenter + amp * kotlin.math.sin(activeW * twoPiOverLambda)
            wavePath.lineTo(activeW, endY)
            drawPath(
                path = wavePath,
                color = activeColor,
                style = Stroke(width = stroke, cap = StrokeCap.Round)
            )
        }
    }
}

@Composable internal fun MotionCustomization() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("appearance", 0) }
    var preset by remember { mutableStateOf(prefs.getString("motionPreset", "Balanced") ?: "Balanced") }
    var lighting by remember { mutableStateOf(prefs.getBoolean("touchLight", true)) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                "Living Motion Physics",
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                "Subtle (1.00/600 damping/stiffness), Balanced (0.85/400 natural elasticity), Expressive (0.70/300 dynamic bounce)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf("Subtle", "Balanced", "Expressive").forEach { opt ->
                    val selected = opt == preset
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable {
                                preset = opt
                                prefs.edit().putString("motionPreset", opt).apply()
                            },
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        border = BorderStroke(1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Box(Modifier.padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                            Text(
                                opt,
                                fontSize = 12.5.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(Modifier.weight(1f).padding(end = 16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "Touch Lighting & Ripple",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    "Subtle ambient luminous highlights on pressed cards and navigation buttons",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = lighting,
                onCheckedChange = {
                    lighting = it
                    prefs.edit().putBoolean("touchLight", it).apply()
                }
            )
        }
    }
}
