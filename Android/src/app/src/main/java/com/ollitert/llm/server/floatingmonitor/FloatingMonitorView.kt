/*
 * Copyright 2025-2026 @NightMean (https://github.com/NightMean)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.ollitert.llm.server.floatingmonitor

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.service.thermal.ThermalSnapshot
import com.ollitert.llm.server.ui.common.StatusPill
import com.ollitert.llm.server.ui.common.statusPillState
import com.ollitert.llm.server.ui.server.StatusCapabilityChips
import com.ollitert.llm.server.ui.theme.OlliteRTTheme
import kotlin.math.abs
import kotlinx.coroutines.flow.StateFlow

internal class FloatingMonitorView(
  context: Context,
  thermalState: StateFlow<ThermalSnapshot?>,
  private val onPlacementChanged: (Int, Int) -> Unit,
  private val onPositionChanged: (Int, Int) -> Unit,
  private val onSizeChanged: () -> Unit,
  private val onDisplayChanged: () -> Unit,
  private val onOpenApp: () -> Unit,
) : FrameLayout(context), LifecycleOwner {
  private val density = resources.displayMetrics.density
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
  private val modelIcons = ModelType.entries.associateWith { modelIcon(it.iconResId) }
  private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
  private val overlayViewTreeOwner = OverlayViewTreeOwner()
  private var snapshot = FloatingMonitorSnapshot()
  private var headerSnapshot by mutableStateOf(snapshot)
  private var nowElapsedMs = 0L
  private var expanded = false

  /** Only used if the box is too small to open all models. */
  private var openType: ModelType? = null
  private var modelSection = layoutModelSection(monitorModels(snapshot), expanded)
  private var downRawX = 0f
  private var downRawY = 0f
  private var startWindowX = 0
  private var startWindowY = 0
  private var dragging = false

  val desiredWidthPx = dp(248)
  val desiredHeightPx get() = dp(modelSection.monitorHeight)

  /** The place on the screen is saved for this height, because the real one changes with the models and details. */
  val closedHeightPx = dp(layoutModelSection(monitorModels(FloatingMonitorSnapshot()), expanded = false).monitorHeight)

  init {
    setLayerType(LAYER_TYPE_SOFTWARE, null)
    setWillNotDraw(false)
    setViewTreeLifecycleOwner(overlayViewTreeOwner)
    setViewTreeSavedStateRegistryOwner(overlayViewTreeOwner)
    addView(
      ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent {
          OlliteRTTheme {
            val thermal by thermalState.collectAsStateWithLifecycle()
            FloatingMonitorHeader(headerSnapshot, thermal)
          }
        }
      },
      LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)),
    )
  }

  override val lifecycle: Lifecycle get() = overlayViewTreeOwner.lifecycle

  fun render(snapshot: FloatingMonitorSnapshot, nowElapsedMs: Long) {
    this.snapshot = snapshot
    headerSnapshot = snapshot
    this.nowElapsedMs = nowElapsedMs
    updateModelSection()
    invalidate()
  }

  /** The number of models and their details can change, and so can the height. */
  private fun updateModelSection() {
    val previousHeightPx = desiredHeightPx
    modelSection = layoutModelSection(monitorModels(snapshot), expanded, openType)
    if (desiredHeightPx != previousHeightPx) {
      requestLayout()
      onSizeChanged()
    }
  }

  private fun modelIcon(@DrawableRes id: Int) =
    ContextCompat.getDrawable(context, id)?.mutate()?.apply { setTint(ACCENT_COLOR) }

  override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
    super.onMeasure(
      MeasureSpec.makeMeasureSpec(desiredWidthPx, MeasureSpec.EXACTLY),
      MeasureSpec.makeMeasureSpec(desiredHeightPx, MeasureSpec.EXACTLY),
    )
    setMeasuredDimension(desiredWidthPx, desiredHeightPx)
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    overlayViewTreeOwner.resume()
  }

  override fun onDetachedFromWindow() {
    overlayViewTreeOwner.destroy()
    super.onDetachedFromWindow()
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val width = width.toFloat()
    val height = height.toFloat()
    paint.color = Color.rgb(28, 27, 28)
    paint.setShadowLayer(dp(12).toFloat(), 0f, dp(5).toFloat(), 0x55000000)
    canvas.drawRoundRect(RectF(0f, 0f, width, height), dp(22).toFloat(), dp(22).toFloat(), paint)
    paint.clearShadowLayer()
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = dp(1).toFloat()
    paint.color = OUTLINE_COLOR
    canvas.drawRoundRect(RectF(.5f, .5f, width - .5f, height - .5f), dp(22).toFloat(), dp(22).toFloat(), paint)
    paint.style = Paint.Style.FILL

    drawMetrics(canvas)
    drawModelSection(canvas)
  }

  private fun drawMetrics(canvas: Canvas) {
    val gap = dp(6)
    val left = dp(12)
    val top = dp(48)
    val cellWidth = (width - left * 2 - gap * 2) / 3f
    val cellHeight = dp(52).toFloat()
    val speed = monitorSpeed(snapshot)
    metric(canvas, left.toFloat(), top.toFloat(), cellWidth, cellHeight, snapshot.requestCount.toString(), "REQUESTS")
    metric(canvas, left + cellWidth + gap, top.toFloat(), cellWidth, cellHeight, speed.first.value, speed.first.label)
    metric(
      canvas,
      left + (cellWidth + gap) * 2,
      top.toFloat(),
      cellWidth,
      cellHeight,
      formatCompactUptime(snapshot.startedAtElapsedMs, nowElapsedMs),
      "UPTIME",
    )
    val errorWidth = dp(70).toFloat()
    metric(canvas, left.toFloat(), top + dp(58).toFloat(), errorWidth, cellHeight, snapshot.errorCount.toString(), "ERRORS")
    metric(
      canvas,
      left + errorWidth + gap,
      top + dp(58).toFloat(),
      width - left * 2 - errorWidth - gap,
      cellHeight,
      speed.second.value,
      speed.second.label,
    )
  }

  private fun metric(
    canvas: Canvas,
    x: Float,
    y: Float,
    width: Float,
    height: Float,
    value: String,
    label: String,
    style: CardStyle = CardStyle.METRIC,
  ) {
    paint.color = style.color
    canvas.drawRoundRect(RectF(x, y, x + width, y + height), dp(style.cornerRadius).toFloat(), dp(style.cornerRadius).toFloat(), paint)
    paint.color = VALUE_COLOR
    val contentLeft = x + dp(style.padding)
    val contentRight = x + width - dp(style.padding)
    val fittedValue = fitText(value, contentRight - contentLeft, maxSizeDp = style.valueSize)
    canvas.save()
    canvas.clipRect(contentLeft, y + dp(4), contentRight, y + dp(style.valueBaseline + 6))
    drawText(canvas, fittedValue.value, contentLeft, y + dp(style.valueBaseline), fittedValue.sizeDp, true)
    canvas.restore()
    paint.color = LABEL_COLOR
    drawText(canvas, label, contentLeft, y + dp(style.labelBaseline), 7, false)
  }

  private fun fitText(text: String, availableWidthPx: Float, maxSizeDp: Int): MonitorMetricText = fitMonitorMetricText(
    value = text,
    availableWidthPx = availableWidthPx,
    measureWidth = { candidate, sizeDp ->
      paint.typeface = android.graphics.Typeface.DEFAULT_BOLD
      paint.textSize = dp(sizeDp).toFloat()
      paint.measureText(candidate)
    },
    maxSizeDp = maxSizeDp,
  )

  private fun drawModelSection(canvas: Canvas) {
    val section = modelSection
    val left = dp(12).toFloat()
    val right = width - dp(12).toFloat()
    val top = px(ModelSectionLayout.BOX_TOP)
    val radius = px(section.cornerRadius)
    paint.color = CARD_COLOR
    canvas.drawRoundRect(RectF(left, top, right, top + px(section.boxHeight)), radius, radius, paint)

    section.models.forEach { placed ->
      placed.separatorY?.let { y ->
        paint.color = OUTLINE_COLOR
        canvas.drawRect(left + dp(8), px(y), right - dp(8), px(y) + dp(1), paint)
      }
      drawModelName(canvas, placed, right - dp(10))
      placed.cards.forEach { card ->
        metric(
          canvas, px(card.x), px(card.y), px(card.width), px(ModelSectionLayout.CARD_HEIGHT),
          card.detail.value, card.detail.label, CardStyle.MODEL_DETAIL,
        )
      }
    }
    drawCaption(canvas, px(section.captionBaseline))
  }

  private fun drawModelName(canvas: Canvas, placed: ModelSectionLayout.PlacedModel, right: Float) {
    val baseline = px(placed.nameBaseline)
    modelIcons[placed.model.type]?.let { icon ->
      val iconTop = (baseline - px(9.6f)).toInt()
      icon.setBounds(dp(21), iconTop, dp(21) + dp(12), iconTop + dp(12))
      icon.draw(canvas)
    }
    paint.typeface = android.graphics.Typeface.DEFAULT
    paint.textSize = dp(7).toFloat()
    val labelRight = if (placed.isOpen == null) right else right - dp(13)
    val typeX = labelRight - paint.measureText(placed.model.label)
    paint.color = if (placed.model.state == MonitorModelState.FAILED) ERROR_COLOR else LABEL_COLOR
    drawText(canvas, placed.model.label, typeX, baseline - px(0.8f), 7, false)
    placed.isOpen?.let { isOpen ->
      paint.color = LABEL_COLOR
      drawDisclosureChevron(canvas, right - dp(4), baseline - px(3.5f), isOpen)
    }

    val nameX = dp(38).toFloat()
    val name = fitText(placed.model.name, typeX - dp(8) - nameX, maxSizeDp = 10)
    paint.color = VALUE_COLOR
    drawText(canvas, name.value, nameX, baseline, name.sizeDp, true)
  }

  private fun drawCaption(canvas: Canvas, baseline: Float) {
    val caption = "MODEL DETAILS"
    val captionOffset = dp(10)
    paint.typeface = android.graphics.Typeface.DEFAULT_BOLD
    paint.textSize = dp(8).toFloat()
    val left = (width - captionOffset - paint.measureText(caption)) / 2f
    paint.color = LABEL_COLOR
    drawDisclosureChevron(canvas, left + dp(3), baseline - dp(3), expanded)
    drawText(canvas, caption, left + captionOffset, baseline, 8, true)
  }

  private fun drawText(canvas: Canvas, text: String, x: Float, baseline: Float, size: Int, bold: Boolean) {
    paint.textSize = dp(size).toFloat()
    paint.typeface = if (bold) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
    canvas.drawText(text, x, baseline, paint)
  }

  private fun drawDisclosureChevron(canvas: Canvas, x: Float, centerY: Float, expanded: Boolean) {
    paint.style = Paint.Style.STROKE
    paint.strokeCap = Paint.Cap.ROUND
    paint.strokeWidth = dp(1).toFloat()
    val halfWidth = dp(3).toFloat()
    val halfHeight = dp(2).toFloat()
    val pointY = if (expanded) centerY - halfHeight else centerY + halfHeight
    val outerY = if (expanded) centerY + halfHeight else centerY - halfHeight
    canvas.drawLine(x - halfWidth, outerY, x, pointY, paint)
    canvas.drawLine(x, pointY, x + halfWidth, outerY, paint)
    paint.strokeCap = Paint.Cap.BUTT
    paint.style = Paint.Style.FILL
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    onDisplayChanged()
  }

  override fun onTouchEvent(event: MotionEvent): Boolean {
    val params = layoutParams as? WindowManager.LayoutParams ?: return true
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        downRawX = event.rawX; downRawY = event.rawY
        startWindowX = params.x; startWindowY = params.y
        dragging = false
        return true
      }
      MotionEvent.ACTION_MOVE -> {
        val dx = event.rawX - downRawX; val dy = event.rawY - downRawY
        if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) dragging = true
        if (dragging) {
          onPositionChanged(startWindowX + dx.toInt(), startWindowY + dy.toInt())
        }
        return true
      }
      MotionEvent.ACTION_UP -> {
        if (dragging) {
          persistPlacement(params)
        } else if (event.y >= px(ModelSectionLayout.BOX_TOP)) {
          val toggled = modelSection.toggledModel(event.y / density)
          when {
            toggled != null -> openType = toggled.takeIf { it != openType }
            expanded -> expanded = false
            else -> {
              expanded = true
              openType = snapshot.mainType
            }
          }
          updateModelSection()
          invalidate()
        } else {
          onOpenApp()
        }
        return true
      }
    }
    return true
  }

  private fun persistPlacement(params: WindowManager.LayoutParams) {
    onPlacementChanged(params.x, params.y)
  }

  private fun dp(value: Int): Int = (value * density).toInt()

  private fun px(valueDp: Float): Float = valueDp * density
}

private val CARD_COLOR = Color.rgb(40, 42, 44)
private val OUTLINE_COLOR = Color.rgb(68, 71, 70)
private val VALUE_COLOR = Color.rgb(229, 226, 227)
private val LABEL_COLOR = Color.rgb(194, 198, 216)
private val ACCENT_COLOR = Color.rgb(175, 198, 255)
private val ERROR_COLOR = Color.rgb(238, 103, 92)

private val ModelType.iconResId: Int
  get() = when (this) {
    ModelType.CHAT -> R.drawable.ic_model
    ModelType.EMBEDDING -> R.drawable.ic_embedding
    ModelType.SPEECH_TO_TEXT -> R.drawable.ic_speech_to_text
    ModelType.TEXT_TO_SPEECH -> R.drawable.ic_text_to_speech
  }

/** All sizes are dp. A card inside the model box is lighter and smaller than a card on the monitor. */
private enum class CardStyle(
  val color: Int,
  val cornerRadius: Int,
  val padding: Int,
  val valueSize: Int,
  val valueBaseline: Int,
  val labelBaseline: Int,
) {
  METRIC(CARD_COLOR, cornerRadius = 16, padding = 10, valueSize = 16, valueBaseline = 23, labelBaseline = 40),
  MODEL_DETAIL(Color.rgb(53, 52, 54), cornerRadius = 11, padding = 8, valueSize = 14, valueBaseline = 20, labelBaseline = 33),
}

/**
 * An application overlay is not attached to an Activity, so it must provide the
 * lifecycle and saved-state owners that Compose normally receives from that host.
 * The monitor has no restorable UI state; its snapshot is supplied by the controller.
 */
private class OverlayViewTreeOwner : LifecycleOwner, SavedStateRegistryOwner {
  private val lifecycleRegistry = LifecycleRegistry(this)
  private val savedStateController = SavedStateRegistryController.create(this)

  override val lifecycle: Lifecycle = lifecycleRegistry
  override val savedStateRegistry: SavedStateRegistry = savedStateController.savedStateRegistry

  init {
    savedStateController.performAttach()
    savedStateController.performRestore(null)
    lifecycleRegistry.currentState = Lifecycle.State.CREATED
  }

  fun resume() {
    lifecycleRegistry.currentState = Lifecycle.State.RESUMED
  }

  fun destroy() {
    lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
  }
}

@Composable
private fun FloatingMonitorHeader(snapshot: FloatingMonitorSnapshot, thermal: ThermalSnapshot?) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .fillMaxSize()
      .padding(horizontal = 12.dp, vertical = 10.dp),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    StatusPill(statusPillState(snapshot.status, snapshot.isInferring, snapshot.modelLoadPhase, thermal))
    if (snapshot.status != ServerStatus.STOPPED && snapshot.status != ServerStatus.LOADING) {
      StatusCapabilityChips(
        accelerator = snapshot.accelerator,
        thinkingEnabled = snapshot.thinkingEnabled,
        mtpEnabled = snapshot.mtpEnabled,
      )
    }
  }
}
