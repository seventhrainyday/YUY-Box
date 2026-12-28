package com.yuybox.app.ui.components

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * 列表长按拖拽的共享状态：记录正在拖动的下标、目标下标与手指偏移。
 * 数据在松手时才提交（[onMove]），拖动期间列表顺序不变，下标保持稳定。
 */
@Stable
class ReorderState internal constructor(private val onMove: (Int, Int) -> Unit) {
    var fromIndex by mutableIntStateOf(-1)
        private set
    var targetIndex by mutableIntStateOf(-1)
        private set
    var offsetY by mutableFloatStateOf(0f)
        private set

    val isDragging: Boolean get() = fromIndex >= 0

    fun isDraggingIndex(index: Int): Boolean = fromIndex == index

    fun isTargetIndex(index: Int): Boolean =
        fromIndex >= 0 && targetIndex == index && fromIndex != targetIndex

    internal fun start(index: Int) {
        fromIndex = index
        targetIndex = index
        offsetY = 0f
    }

    internal fun dragBy(deltaY: Float) {
        if (isDragging) offsetY += deltaY
    }

    internal fun setTarget(index: Int) {
        if (isDragging && index != targetIndex) targetIndex = index
    }

    internal fun end() {
        val from = fromIndex
        val to = targetIndex
        reset()
        if (from >= 0 && to >= 0 && from != to) onMove(from, to)
    }

    internal fun cancel() = reset()

    private fun reset() {
        fromIndex = -1
        targetIndex = -1
        offsetY = 0f
    }

    /** 按当前手指位置找最近的可见条目作为目标（兼容不同高度的卡片）。 */
    internal fun updateTarget(listState: LazyListState) {
        val from = fromIndex
        if (from < 0) return
        val visible = listState.layoutInfo.visibleItemsInfo
        val dragging = visible.firstOrNull { it.index == from } ?: return
        val center = dragging.offset + dragging.size / 2f + offsetY
        var best: LazyListItemInfo? = null
        var bestDistance = Float.MAX_VALUE
        for (item in visible) {
            val itemCenter = item.offset + item.size / 2f
            val distance = abs(itemCenter - center)
            if (distance < bestDistance) {
                bestDistance = distance
                best = item
            }
        }
        best?.let { setTarget(it.index) }
    }

    /** 拖动到列表上下边缘时自动滚动，并随滚动更新落点。 */
    internal suspend fun autoScroll(listState: LazyListState, edgePx: Float, stepPx: Float) {
        while (true) {
            if (isDragging) {
                val info = listState.layoutInfo
                val dragging = info.visibleItemsInfo.firstOrNull { it.index == fromIndex }
                if (dragging != null) {
                    val center = dragging.offset + dragging.size / 2f + offsetY
                    val delta = when {
                        center < info.viewportStartOffset + edgePx -> -stepPx
                        center > info.viewportEndOffset - edgePx -> stepPx
                        else -> 0f
                    }
                    if (delta != 0f) listState.scrollBy(delta)
                    updateTarget(listState)
                }
            }
            delay(16)
        }
    }
}

/** 在 Composable 中记住一个 [ReorderState]，回调始终使用最新传入的版本。 */
@Composable
fun rememberReorderState(onMove: (fromIndex: Int, toIndex: Int) -> Unit): ReorderState {
    val currentOnMove = rememberUpdatedState(onMove)
    return remember { ReorderState { from, to -> currentOnMove.value(from, to) } }
}

/**
 * 把「长按拖动重排」绑定到显式手柄上。手柄必须与可点击卡片同级（不要塞进卡片内部），
 * 这样长按手柄只触发拖拽，不会同时触发卡片的长按（多选）或点击。
 */
@Composable
fun Modifier.reorderHandle(
    state: ReorderState,
    index: Int,
    listState: LazyListState,
    enabled: Boolean = true,
): Modifier {
    val density = LocalDensity.current
    val edgePx = with(density) { 64.dp.toPx() }
    val stepPx = with(density) { 10.dp.toPx() }
    // 拖动中条目被移出组合（例如快速滚动/列表被外部更新）时复位状态，避免残留拖拽态。
    DisposableEffect(state, index) {
        onDispose {
            if (state.isDraggingIndex(index)) state.cancel()
        }
    }
    return this.pointerInput(state, listState, index, enabled) {
        if (!enabled) return@pointerInput
        coroutineScope {
            val scope = this
            var autoScrollJob: Job? = null
            try {
                detectDragGesturesAfterLongPress(
                    onDragStart = {
                        state.start(index)
                        autoScrollJob?.cancel()
                        autoScrollJob = scope.launch { state.autoScroll(listState, edgePx, stepPx) }
                    },
                    onDrag = { change, amount ->
                        change.consume()
                        state.dragBy(amount.y)
                        state.updateTarget(listState)
                    },
                    onDragEnd = {
                        autoScrollJob?.cancel()
                        autoScrollJob = null
                        state.end()
                    },
                    onDragCancel = {
                        autoScrollJob?.cancel()
                        autoScrollJob = null
                        state.cancel()
                    },
                )
            } finally {
                autoScrollJob?.cancel()
            }
        }
    }
}
