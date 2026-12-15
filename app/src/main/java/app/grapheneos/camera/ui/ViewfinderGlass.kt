package app.grapheneos.camera.ui

import android.R.attr.state_pressed
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.View
import android.widget.ImageView
import androidx.annotation.RequiresApi
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.createBitmap
import app.grapheneos.camera.R
import app.grapheneos.camera.ui.activities.MainActivity
import com.google.android.material.color.MaterialColors

/**
 * The "Liquid Glass" look: the settings chevron, the flip button and the quick settings panel turn
 * into glass that bends the live viewfinder behind it.
 *
 * The camera draws into a surface of its own below the window, out of reach of every effect the
 * window could apply. So while some of the glass is on the screen, a small copy of that surface is
 * taken over and over, and each [Pane] looks up in it what lies behind.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class ViewfinderGlass(private val activity: MainActivity) {

    private val handler = Handler(Looper.getMainLooper())
    private val density = activity.resources.displayMetrics.density

    private val panes = ArrayList<Pane>()

    // One on the screen, one the renderer may still be reading, one being written
    private var copies = emptyList<Bitmap>()
    private var nextCopy = 0

    private var backdrop = shaderOf(createBitmap(1, 1))
    private val backdropToScreen = Matrix()

    private var isRunning = false
    private var isCopying = false
    private var loggedCopyTime = false

    private val copyTask = Runnable { copyViewfinder() }

    private val flipButton: ImageView = activity.findViewById(R.id.flip_camera_icon)

    init {
        val chevron = activity.settingsIcon
        val arrow = AppCompatResources.getDrawable(activity, R.drawable.dropdown)
        // As large as the pill it replaces, so the button keeps its size
        chevron.setImageDrawable(InsetDrawable(arrow, dp(14), dp(2), dp(14), dp(2)))
        chevron.background = Pane(
            chevron, corner = 18f, bevel = 12f, bend = 14f, blur = 3f,
            tint = BUTTON_TINT, insetX = 16f, insetY = 6f,
        )

        flipButton.setImageDrawable(
            Pane(flipButton, corner = 20f, bevel = 16f, bend = 20f, blur = 4f, tint = BUTTON_TINT)
        )

        val dialog = activity.settingsDialog
        val surface = MaterialColors.getColor(
            dialog.panel, com.google.android.material.R.attr.colorSurfaceContainer
        )
        dialog.setGlass(
            Pane(
                dialog.panel, corner = 28f, bevel = 24f, bend = 32f, blur = 18f,
                tint = ColorUtils.setAlphaComponent(surface, PANEL_TINT_ALPHA),
            )
        )
    }

    fun start() {
        if (isRunning) return
        isRunning = true
        if (!isCopying) copyViewfinder()
    }

    fun stop() {
        isRunning = false
        handler.removeCallbacks(copyTask)
    }

    /** Gives every view the look of its layout back. */
    fun remove() {
        stop()
        activity.settingsIcon.background = null
        activity.settingsIcon.setImageResource(R.drawable.settings_icon)
        flipButton.setImageResource(R.drawable.side_button_fill)
        activity.settingsDialog.setGlass(null)
    }

    private fun copyViewfinder() {
        if (!isRunning) return

        val surfaceView = activity.viewfinderSurface()
        if (surfaceView == null || surfaceView.width < COPY_SCALE || surfaceView.height < COPY_SCALE ||
            !surfaceView.holder.surface.isValid || panes.none { it.isOnScreen }
        ) {
            handler.postDelayed(copyTask, IDLE_INTERVAL_MS)
            return
        }

        val width = surfaceView.width / COPY_SCALE
        val height = surfaceView.height / COPY_SCALE
        if (copies.isEmpty() || copies[0].width != width || copies[0].height != height) {
            copies = List(3) { createBitmap(width, height) }
        }
        val copy = copies[nextCopy]
        nextCopy = (nextCopy + 1) % copies.size
        // The copy itself does not mark the bitmap as changed, and the renderer would go on
        // drawing the texture it has already made of it
        copy.eraseColor(Color.BLACK)

        val startedAt = SystemClock.uptimeMillis()
        isCopying = true
        try {
            PixelCopy.request(surfaceView, copy, { result ->
                isCopying = false
                if (!isRunning) return@request

                // The surface has no frame to give right after a mode switch: the glass keeps the
                // one it has
                if (result == PixelCopy.SUCCESS) {
                    backdrop = shaderOf(copy)
                    backdropToScreen.setScale(COPY_SCALE.toFloat(), COPY_SCALE.toFloat())
                    val toScreen = Matrix()
                    surfaceView.transformMatrixToGlobal(toScreen)
                    backdropToScreen.postConcat(toScreen)
                    panes.forEach { it.invalidateSelf() }
                }

                val elapsed = SystemClock.uptimeMillis() - startedAt
                if (!loggedCopyTime) {
                    loggedCopyTime = true
                    Log.i(TAG, "viewfinder copy ${width}x$height, result $result, $elapsed ms")
                }
                val interval =
                    if (activity.videoCapturer.isRecording) RECORDING_INTERVAL_MS else INTERVAL_MS
                handler.postDelayed(copyTask, (interval - elapsed).coerceAtLeast(1))
            }, handler)
        } catch (_: IllegalArgumentException) {
            // The surface went away in the meantime
            isCopying = false
            handler.postDelayed(copyTask, IDLE_INTERVAL_MS)
        }
    }

    private fun dp(value: Int) = (value * density).toInt()

    private fun shaderOf(bitmap: Bitmap) =
        // Nothing but the black of the window lies outside the viewfinder
        BitmapShader(bitmap, Shader.TileMode.DECAL, Shader.TileMode.DECAL).apply {
            filterMode = BitmapShader.FILTER_MODE_LINEAR
        }

    /** A piece of glass filling the bounds it is given in [host], less the insets. All sizes in dp. */
    private inner class Pane(
        private val host: View,
        private val corner: Float,
        bevel: Float,
        bend: Float,
        blur: Float,
        tint: Int,
        private val insetX: Float = 0f,
        private val insetY: Float = 0f,
    ) : Drawable() {

        private val shader = RuntimeShader(GLASS_AGSL).apply {
            setFloatUniform("corner", corner * density)
            setFloatUniform("bevel", bevel * density)
            setFloatUniform("bend", bend * density)
            setFloatUniform("blur", blur * density)
            setFloatUniform("dp", density)
            setColorUniform("tint", tint)
        }
        private val paint = Paint()
        private val hostToScreen = Matrix()
        private val screenToHost = Matrix()
        private val backdropToHost = Matrix()
        private var isPressed = false

        val isOnScreen get() = host.isShown

        init {
            panes.add(this)
        }

        override fun draw(canvas: Canvas) {
            // Runtime shaders exist on the GPU only
            if (!canvas.isHardwareAccelerated) return

            hostToScreen.reset()
            host.transformMatrixToGlobal(hostToScreen)
            if (!hostToScreen.invert(screenToHost)) return
            backdropToHost.setConcat(screenToHost, backdropToScreen)
            backdrop.setLocalMatrix(backdropToHost)

            val left = bounds.left + insetX * density
            val top = bounds.top + insetY * density
            val right = bounds.right - insetX * density
            val bottom = bounds.bottom - insetY * density
            shader.setInputShader("backdrop", backdrop)
            shader.setFloatUniform("box", left, top, right, bottom)
            shader.setFloatUniform("press", if (isPressed) 1f else 0f)
            paint.shader = shader
            canvas.drawRect(left, top, right, bottom, paint)
        }

        // What the panel clips its rows to
        override fun getOutline(outline: Outline) {
            outline.setRoundRect(bounds, corner * density)
        }

        override fun isStateful() = true

        override fun onStateChange(state: IntArray): Boolean {
            val pressed = state_pressed in state
            if (pressed == isPressed) return false
            isPressed = pressed
            invalidateSelf()
            return true
        }

        override fun setAlpha(alpha: Int) {}

        override fun setColorFilter(colorFilter: ColorFilter?) {}

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    private companion object {
        const val TAG = "ViewfinderGlass"

        // The copy is this many times smaller than the viewfinder. The glass blurs it anyway.
        const val COPY_SCALE = 6

        const val INTERVAL_MS = 33L
        const val RECORDING_INTERVAL_MS = 100L
        const val IDLE_INTERVAL_MS = 200L

        const val BUTTON_TINT = 0x24FFFFFF

        // White text on the panel stays above 4.5:1 even over a white scene
        const val PANEL_TINT_ALPHA = 166

        /**
         * The glass is flat with a rounded rim. The rim bends what is behind it toward the middle
         * of the pane and splits its colors a little; light from the top left runs along the edge.
         */
        const val GLASS_AGSL = """
            uniform shader backdrop;
            uniform float4 box;
            uniform float corner;
            uniform float bevel;
            uniform float bend;
            uniform float blur;
            uniform float dp;
            uniform float press;
            layout(color) uniform half4 tint;

            float edge(float2 p) {
                float2 middle = (box.zw - box.xy) * 0.5;
                float2 q = abs(p - box.xy - middle) - middle + corner;
                return min(max(q.x, q.y), 0.0) + length(max(q, float2(0.0))) - corner;
            }

            half4 main(float2 p) {
                float depth = -edge(p);
                float2 normal = float2(
                    edge(p + float2(1.0, 0.0)) - edge(p - float2(1.0, 0.0)),
                    edge(p + float2(0.0, 1.0)) - edge(p - float2(0.0, 1.0)));
                normal /= max(length(normal), 0.001);

                float rim = clamp(1.0 - depth / bevel, 0.0, 1.0);
                float2 shift = normal * bend * (1.0 - sqrt(1.0 - rim * rim));
                float2 q = p - shift;

                float3 soft = float3(0.0);
                for (int i = 0; i < 24; i++) {
                    float r = sqrt((float(i) + 0.5) / 24.0) * blur;
                    float a = float(i) * 2.39996;
                    soft += backdrop.eval(q + r * float2(cos(a), sin(a))).rgb;
                }
                soft /= 24.0;
                float3 sharp = float3(
                    backdrop.eval(q - shift * 0.1).r,
                    backdrop.eval(q).g,
                    backdrop.eval(q + shift * 0.1).b);
                float3 c = mix(soft, sharp, rim * 0.6);

                float luma = dot(c, float3(0.2126, 0.7152, 0.0722));
                c = mix(float3(luma), c, 1.25);
                c = mix(c, float3(tint.rgb), float(tint.a));

                float light = dot(normal, float2(-0.6, -0.8));
                float line = 1.0 - smoothstep(0.0, 1.4 * dp, abs(depth - 0.7 * dp));
                c += line * (0.16 + 0.5 * light * light);
                c += rim * rim * max(light, 0.0) * 0.12;
                c += press * 0.14;

                float cover = clamp(depth + 0.5, 0.0, 1.0);
                return half4(half3(clamp(c, 0.0, 1.0)) * half(cover), half(cover));
            }
        """
    }
}
