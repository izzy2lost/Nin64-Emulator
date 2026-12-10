package com.izzy2lost.nin64

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

class TouchControlsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    var layout: TouchLayout = TouchLayout.default()
        set(value) {
            field = value
            if (selectedControlId != null && value.controls.none { it.id == selectedControlId }) {
                selectedControlId = null
            }
            invalidate()
        }

    var editorMode: Boolean = false
        set(value) {
            field = value
            clearPlayTouchState()
            invalidate()
        }

    var selectedControlId: String? = null
        private set

    var onTouchStateChanged: ((buttonMask: Int, stickX: Int, stickY: Int) -> Unit)? = null
    var onLayoutEdited: ((TouchLayout) -> Unit)? = null
    var onSelectionChanged: ((TouchControl) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
    }
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        pathEffect = DashPathEffect(floatArrayOf(7f * density, 5f * density), 0f)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }
    private val textBounds = Rect()
    private val arcBounds = RectF()
    private val glyphPath = Path()
    /** Gradients are built around (0, 0), so one per look and size serves every control. */
    private val shaderCache = HashMap<Long, Shader>()
    private val activeControlIds = mutableSetOf<String>()

    private var editPointerId = MotionEvent.INVALID_POINTER_ID
    private var editControlId: String? = null
    private var activeStickPointerId = MotionEvent.INVALID_POINTER_ID
    private var activeStickControlId: String? = null
    private var activeStickX = 0
    private var activeStickY = 0

    /*
     * The view spans the whole screen, but controls are laid out in the safe area inside it:
     * clear of the camera cutout and the system bars, as edge-to-edge asks of anything the
     * user has to touch. Layout positions are fractions of this area, in the game and in
     * the layout editor alike.
     */
    private var safeLeft = 0
    private var safeTop = 0
    private var safeRight = 0
    private var safeBottom = 0
    private val areaWidth get() = (width - safeLeft - safeRight).coerceAtLeast(1)
    private val areaHeight get() = (height - safeTop - safeBottom).coerceAtLeast(1)

    init {
        isFocusable = true
        isClickable = true
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            if (safe.left != safeLeft || safe.top != safeTop || safe.right != safeRight || safe.bottom != safeBottom) {
                safeLeft = safe.left
                safeTop = safe.top
                safeRight = safe.right
                safeBottom = safe.bottom
                invalidate()
            }
            insets
        }
    }

    private fun centerXOf(control: TouchControl) = safeLeft + control.x * areaWidth
    private fun centerYOf(control: TouchControl) = safeTop + control.y * areaHeight

    fun selectControl(id: String) {
        val control = layout.controls.firstOrNull { it.id == id } ?: return
        selectedControlId = control.id
        onSelectionChanged?.invoke(control)
        invalidate()
    }

    fun replaceSelectedControl(transform: (TouchControl) -> TouchControl) {
        val selectedId = selectedControlId ?: return
        val updatedControls = layout.controls.map { control ->
            if (control.id == selectedId) transform(control) else control
        }
        layout = TouchLayout(updatedControls)
        updatedControls.firstOrNull { it.id == selectedId }?.let { onLayoutEdited?.invoke(layout) }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val minDimension = min(areaWidth, areaHeight).toFloat()
        layout.controls.forEach { control ->
            if (control.visible || editorMode) {
                drawControl(canvas, control, minDimension)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        return if (editorMode) {
            handleEditorTouch(event)
        } else {
            handlePlayTouch(event)
        }
    }

    private fun handleEditorTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val control = findControlAt(event.x, event.y, includeInvisible = true)
                    ?: layout.controls.firstOrNull { it.id == selectedControlId }
                    ?: return true
                editPointerId = event.getPointerId(0)
                editControlId = control.id
                selectedControlId = control.id
                onSelectionChanged?.invoke(control)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val pointerIndex = event.findPointerIndex(editPointerId)
                val controlId = editControlId
                if (pointerIndex >= 0 && controlId != null && width > 0 && height > 0) {
                    updateControlPosition(
                        controlId = controlId,
                        x = ((event.getX(pointerIndex) - safeLeft) / areaWidth.toFloat()).coerceIn(0f, 1f),
                        y = ((event.getY(pointerIndex) - safeTop) / areaHeight.toFloat()).coerceIn(0f, 1f),
                    )
                }
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                editPointerId = MotionEvent.INVALID_POINTER_ID
                editControlId = null
            }
        }
        return true
    }

    private fun handlePlayTouch(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            clearPlayTouchState()
            invalidate()
            return true
        }

        val liftedPointerIndex = when (event.actionMasked) {
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_POINTER_UP -> event.actionIndex
            else -> -1
        }
        val liftedPointerId = if (liftedPointerIndex >= 0) {
            event.getPointerId(liftedPointerIndex)
        } else {
            MotionEvent.INVALID_POINTER_ID
        }

        if (liftedPointerId == activeStickPointerId) {
            activeStickPointerId = MotionEvent.INVALID_POINTER_ID
            activeStickControlId = null
        }

        if (event.actionMasked == MotionEvent.ACTION_DOWN ||
            event.actionMasked == MotionEvent.ACTION_POINTER_DOWN
        ) {
            val pointerIndex = event.actionIndex
            val control = findControlAt(event.getX(pointerIndex), event.getY(pointerIndex), includeInvisible = false)
            if (control?.target == N64Target.ANALOG_STICK &&
                activeStickPointerId == MotionEvent.INVALID_POINTER_ID
            ) {
                activeStickPointerId = event.getPointerId(pointerIndex)
                activeStickControlId = control.id
            }
        }

        var buttonMask = 0
        var stickX = 0
        var stickY = 0
        val touchedControls = mutableSetOf<String>()

        val stickPointerIndex = event.findPointerIndex(activeStickPointerId)
        val stickControl = activeStickControl()
        if (stickPointerIndex >= 0 && stickControl != null) {
            touchedControls += stickControl.id
            val (capturedStickX, capturedStickY) = calculateStickState(
                stickControl,
                event.getX(stickPointerIndex),
                event.getY(stickPointerIndex),
            )
            stickX = capturedStickX
            stickY = capturedStickY
        } else {
            activeStickPointerId = MotionEvent.INVALID_POINTER_ID
            activeStickControlId = null
        }

        for (index in 0 until event.pointerCount) {
            if (index == liftedPointerIndex) continue
            if (event.getPointerId(index) == activeStickPointerId) continue
            val control = findControlAt(event.getX(index), event.getY(index), includeInvisible = false) ?: continue
            touchedControls += control.id
            if (control.target == N64Target.ANALOG_STICK) {
                if (activeStickPointerId == MotionEvent.INVALID_POINTER_ID) {
                    activeStickPointerId = event.getPointerId(index)
                    activeStickControlId = control.id
                    val (capturedStickX, capturedStickY) = calculateStickState(
                        control,
                        event.getX(index),
                        event.getY(index),
                    )
                    stickX = capturedStickX
                    stickY = capturedStickY
                }
            } else {
                buttonMask = buttonMask or control.target.buttonMask
            }
        }

        activeControlIds.clear()
        activeControlIds.addAll(touchedControls)
        activeStickX = stickX
        activeStickY = stickY
        notifyTouchState(buttonMask, stickX, stickY)
        invalidate()
        return true
    }

    private fun clearPlayTouchState() {
        activeControlIds.clear()
        activeStickPointerId = MotionEvent.INVALID_POINTER_ID
        activeStickControlId = null
        activeStickX = 0
        activeStickY = 0
        notifyTouchState(0, 0, 0)
    }

    private fun activeStickControl(): TouchControl? {
        val stickControlId = activeStickControlId ?: return null
        return layout.controls.firstOrNull {
            it.id == stickControlId && it.visible && it.target == N64Target.ANALOG_STICK
        }
    }

    private fun calculateStickState(control: TouchControl, x: Float, y: Float): Pair<Int, Int> {
        val centerX = centerXOf(control)
        val centerY = centerYOf(control)
        val radius = controlRadius(control).coerceAtLeast(1f)
        val rawX = ((x - centerX) / radius).coerceIn(-1f, 1f)
        val rawY = ((centerY - y) / radius).coerceIn(-1f, 1f)
        return (rawX * STICK_MAX).roundToInt().coerceIn(-STICK_MAX, STICK_MAX) to
            (rawY * STICK_MAX).roundToInt().coerceIn(-STICK_MAX, STICK_MAX)
    }

    /*
     * Looks only: every control is still the circle of controlRadius() at its layout
     * position, which is what touches and the layout editor go by.
     */
    private fun drawControl(canvas: Canvas, control: TouchControl, minDimension: Float) {
        val centerX = centerXOf(control)
        val centerY = centerYOf(control)
        val radius = (control.size * minDimension) / 2f
        val alpha = ((if (control.visible) control.opacity else 0.22f) * 255).roundToInt().coerceIn(35, 255)
        val active = control.id in activeControlIds
        val selected = editorMode && control.id == selectedControlId
        val bodyAlpha = if (active || selected) 235 else alpha

        canvas.save()
        canvas.translate(centerX, centerY)
        if (control.target == N64Target.ANALOG_STICK) {
            drawStick(canvas, radius, bodyAlpha, active)
        } else {
            drawButton(canvas, control.target, radius, bodyAlpha, active, control.visible)
        }
        if (selected) {
            outlinePaint.color = SELECTION_COLOR
            canvas.drawCircle(0f, 0f, radius + 5f * density, outlinePaint)
        } else if (editorMode && !control.visible) {
            outlinePaint.color = Color.argb(150, 255, 255, 255)
            canvas.drawCircle(0f, 0f, radius, outlinePaint)
        }
        canvas.restore()
    }

    private fun drawButton(canvas: Canvas, target: N64Target, radius: Float, bodyAlpha: Int, active: Boolean, visible: Boolean) {
        val base = colorFor(target)
        // Pressed, the button sinks: smaller, darker, its shadow tucked under it.
        val r = if (active) radius * 0.93f else radius

        shadowPaint.alpha = (bodyAlpha * 0.35f).roundToInt()
        canvas.drawCircle(0f, radius * if (active) 0.03f else 0.08f, r, shadowPaint)

        bodyPaint.shader = bodyShader(base, r, active)
        bodyPaint.alpha = bodyAlpha
        canvas.drawCircle(0f, 0f, r, bodyPaint)
        bodyPaint.shader = null

        rimPaint.strokeWidth = (r * 0.05f).coerceIn(1.5f * density, 3f * density)
        rimPaint.alpha = (bodyAlpha * 0.5f).roundToInt()
        canvas.drawCircle(0f, 0f, r - rimPaint.strokeWidth / 2f, rimPaint)

        // A soft highlight along the top edge.
        if (!active) {
            val inset = r * 0.16f
            arcBounds.set(-r + inset, -r + inset, r - inset, r - inset)
            rimPaint.alpha = (bodyAlpha * 0.28f).roundToInt()
            canvas.drawArc(arcBounds, 205f, 130f, false, rimPaint)
        }

        val onYellow = target.isCButton()
        val glyphColor = if (onYellow) Color.rgb(58, 46, 6) else Color.WHITE
        val glyphAlpha = if (visible) 255 else 120
        val arrowAngle = arrowAngleFor(target)
        if (arrowAngle != null) {
            drawArrow(canvas, r * 0.42f, arrowAngle, glyphColor, glyphAlpha)
            return
        }

        val label = shortLabel(target)
        textPaint.color = glyphColor
        textPaint.alpha = glyphAlpha
        textPaint.textSize = (radius * if (label.length > 2) 0.34f else 0.5f).coerceIn(12f, 34f)
        textPaint.getTextBounds(label, 0, label.length, textBounds)
        val textY = -textBounds.exactCenterY()
        textPaint.setShadowLayer(2f * density, 0f, 1f * density, Color.argb(110, 0, 0, 0))
        canvas.drawText(label, 0f, textY, textPaint)
        textPaint.clearShadowLayer()
    }

    private fun drawStick(canvas: Canvas, radius: Float, bodyAlpha: Int, active: Boolean) {
        val base = colorFor(N64Target.ANALOG_STICK)

        shadowPaint.alpha = (bodyAlpha * 0.3f).roundToInt()
        canvas.drawCircle(0f, radius * 0.06f, radius, shadowPaint)

        // The base reads as a well: darkest in the middle, lighter at the lip.
        bodyPaint.shader = cachedShader(base, radius, KIND_STICK_WELL) {
            RadialGradient(
                0f, 0f, radius,
                intArrayOf(shade(base, -0.38f), shade(base, -0.12f), shade(base, 0.12f)),
                floatArrayOf(0f, 0.78f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        bodyPaint.alpha = bodyAlpha
        canvas.drawCircle(0f, 0f, radius, bodyPaint)
        bodyPaint.shader = null

        rimPaint.strokeWidth = (radius * 0.04f).coerceIn(1.5f * density, 3f * density)
        rimPaint.alpha = (bodyAlpha * 0.45f).roundToInt()
        canvas.drawCircle(0f, 0f, radius - rimPaint.strokeWidth / 2f, rimPaint)

        // The N64's octagonal gate.
        glyphPath.reset()
        val gate = radius * 0.8f
        for (i in 0 until 8) {
            val angle = Math.toRadians(22.5 + i * 45.0)
            val x = (gate * kotlin.math.cos(angle)).toFloat()
            val y = (gate * kotlin.math.sin(angle)).toFloat()
            if (i == 0) glyphPath.moveTo(x, y) else glyphPath.lineTo(x, y)
        }
        glyphPath.close()
        rimPaint.strokeWidth = (radius * 0.025f).coerceAtLeast(1f * density)
        rimPaint.alpha = (bodyAlpha * 0.22f).roundToInt()
        canvas.drawPath(glyphPath, rimPaint)

        val knobRadius = radius * 0.36f
        val knobX = (activeStickX / STICK_MAX.toFloat()) * radius * 0.55f
        val knobY = -(activeStickY / STICK_MAX.toFloat()) * radius * 0.55f

        shadowPaint.alpha = (bodyAlpha * 0.45f).roundToInt()
        canvas.drawCircle(knobX, knobY + knobRadius * 0.14f, knobRadius, shadowPaint)

        canvas.save()
        canvas.translate(knobX, knobY)
        bodyPaint.shader = cachedShader(KNOB_COLOR, knobRadius, KIND_KNOB) {
            RadialGradient(
                -knobRadius * 0.3f, -knobRadius * 0.35f, knobRadius * 1.35f,
                intArrayOf(Color.rgb(250, 250, 253), KNOB_COLOR, Color.rgb(140, 143, 156)),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        bodyPaint.alpha = bodyAlpha
        canvas.drawCircle(0f, 0f, knobRadius, bodyPaint)
        bodyPaint.shader = null
        // Grip ring on the cap; blue while held.
        rimPaint.strokeWidth = (knobRadius * 0.07f).coerceAtLeast(1f * density)
        rimPaint.color = if (active) SELECTION_COLOR else Color.rgb(120, 123, 136)
        rimPaint.alpha = if (active) bodyAlpha else (bodyAlpha * 0.6f).roundToInt()
        canvas.drawCircle(0f, 0f, knobRadius * 0.62f, rimPaint)
        rimPaint.color = Color.WHITE
        canvas.restore()

        if (editorMode) {
            textPaint.color = Color.WHITE
            textPaint.alpha = 220
            textPaint.textSize = (radius * 0.2f).coerceIn(11f, 26f)
            textPaint.getTextBounds("STICK", 0, 5, textBounds)
            canvas.drawText("STICK", 0f, radius * 0.72f - textBounds.exactCenterY(), textPaint)
        }
    }

    /** A rounded triangle pointing up, turned to [angle] degrees. */
    private fun drawArrow(canvas: Canvas, size: Float, angle: Float, color: Int, alpha: Int) {
        glyphPath.reset()
        glyphPath.moveTo(0f, -size * 0.62f)
        glyphPath.lineTo(size * 0.6f, size * 0.42f)
        glyphPath.lineTo(-size * 0.6f, size * 0.42f)
        glyphPath.close()
        glyphPaint.style = Paint.Style.FILL_AND_STROKE
        glyphPaint.strokeJoin = Paint.Join.ROUND
        glyphPaint.strokeWidth = size * 0.18f
        glyphPaint.color = color
        glyphPaint.alpha = alpha
        canvas.save()
        canvas.rotate(angle)
        canvas.drawPath(glyphPath, glyphPaint)
        canvas.restore()
    }

    private fun bodyShader(base: Int, radius: Float, pressed: Boolean): Shader =
        cachedShader(base, radius, if (pressed) KIND_PRESSED else KIND_BUTTON) {
            val colors = if (pressed) {
                intArrayOf(shade(base, -0.05f), shade(base, -0.2f), shade(base, -0.38f))
            } else {
                intArrayOf(shade(base, 0.32f), base, shade(base, -0.28f))
            }
            RadialGradient(
                -radius * 0.3f, -radius * 0.38f, radius * 1.4f,
                colors,
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP,
            )
        }

    private inline fun cachedShader(color: Int, radius: Float, kind: Int, build: () -> Shader): Shader {
        val key = (color.toLong() shl 32) or (radius.roundToInt().toLong() shl 4) or kind.toLong()
        shaderCache[key]?.let { return it }
        if (shaderCache.size > 96) shaderCache.clear()
        return build().also { shaderCache[key] = it }
    }

    /** [color] moved toward white (amount > 0) or black (amount < 0). */
    private fun shade(color: Int, amount: Float): Int {
        val target = if (amount > 0) 255 else 0
        val t = kotlin.math.abs(amount)
        fun mix(channel: Int) = (channel + (target - channel) * t).roundToInt().coerceIn(0, 255)
        return Color.rgb(mix(Color.red(color)), mix(Color.green(color)), mix(Color.blue(color)))
    }

    private fun N64Target.isCButton() =
        this == N64Target.C_UP || this == N64Target.C_DOWN || this == N64Target.C_LEFT || this == N64Target.C_RIGHT

    private fun arrowAngleFor(target: N64Target): Float? = when (target) {
        N64Target.C_UP, N64Target.DPAD_UP -> 0f
        N64Target.C_RIGHT, N64Target.DPAD_RIGHT -> 90f
        N64Target.C_DOWN, N64Target.DPAD_DOWN -> 180f
        N64Target.C_LEFT, N64Target.DPAD_LEFT -> 270f
        else -> null
    }

    private fun findControlAt(x: Float, y: Float, includeInvisible: Boolean): TouchControl? {
        var best: TouchControl? = null
        var bestDistance = Float.MAX_VALUE
        layout.controls.asReversed().forEach { control ->
            if (!includeInvisible && !control.visible) return@forEach
            val centerX = centerXOf(control)
            val centerY = centerYOf(control)
            val radius = controlRadius(control)
            val distance = hypot(x - centerX, y - centerY)
            if (distance <= radius && distance < bestDistance) {
                best = control
                bestDistance = distance
            }
        }
        return best
    }

    private fun updateControlPosition(controlId: String, x: Float, y: Float) {
        val updated = layout.controls.map { control ->
            if (control.id == controlId) control.copy(x = x, y = y) else control
        }
        layout = TouchLayout(updated)
        updated.firstOrNull { it.id == controlId }?.let { onSelectionChanged?.invoke(it) }
        onLayoutEdited?.invoke(layout)
    }

    private fun controlRadius(control: TouchControl): Float =
        (control.size * min(areaWidth, areaHeight).toFloat()) / 2f

    private fun notifyTouchState(buttonMask: Int, stickX: Int, stickY: Int) {
        onTouchStateChanged?.invoke(buttonMask, stickX, stickY)
    }

    private fun colorFor(target: N64Target): Int = when (target) {
        N64Target.A_BUTTON -> Color.rgb(0, 86, 234)
        N64Target.B_BUTTON -> Color.rgb(0, 192, 99)
        N64Target.START -> Color.rgb(217, 49, 49)
        N64Target.C_UP,
        N64Target.C_DOWN,
        N64Target.C_LEFT,
        N64Target.C_RIGHT -> Color.rgb(254, 223, 90)
        N64Target.L_TRIGGER,
        N64Target.R_TRIGGER -> Color.rgb(92, 98, 112)
        N64Target.Z_TRIGGER -> Color.rgb(96, 78, 160)
        N64Target.ANALOG_STICK -> Color.rgb(86, 92, 110)
        else -> Color.rgb(50, 54, 64)
    }

    private fun shortLabel(target: N64Target): String = when (target) {
        N64Target.ANALOG_STICK -> "STICK"
        N64Target.DPAD_UP -> "UP"
        N64Target.DPAD_DOWN -> "DN"
        N64Target.DPAD_LEFT -> "LT"
        N64Target.DPAD_RIGHT -> "RT"
        N64Target.START -> "START"
        N64Target.A_BUTTON -> "A"
        N64Target.B_BUTTON -> "B"
        N64Target.L_TRIGGER -> "L"
        N64Target.R_TRIGGER -> "R"
        N64Target.Z_TRIGGER -> "Z"
        N64Target.C_UP -> "C-UP"
        N64Target.C_DOWN -> "C-DN"
        N64Target.C_LEFT -> "C-LT"
        N64Target.C_RIGHT -> "C-RT"
    }

    companion object {
        private const val STICK_MAX = 80
        private val SELECTION_COLOR = Color.rgb(64, 156, 255)
        private val KNOB_COLOR = Color.rgb(212, 214, 222)
        private const val KIND_BUTTON = 0
        private const val KIND_PRESSED = 1
        private const val KIND_STICK_WELL = 2
        private const val KIND_KNOB = 3
    }
}
