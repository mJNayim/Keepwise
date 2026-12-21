package com.example.ui.components

import androidx.compose.animation.core.tween
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.anchoredDraggable
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.KeepwiseIcons
import com.example.ui.theme.LocalKeepwiseColors
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

enum class SwipeRevealState {
    REST,
    REVEALED
}

/**
 * Shared swipe-left-to-reveal delete wrapper for household item rows across Overview, Items, and Dates.
 * Requires a deliberate horizontal drag beyond positional/velocity thresholds to snap open, never
 * auto-deletes on swipe, and allows cancelling cleanly by swiping right or dismissing.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SwipeToRevealDeleteContainer(
    itemId: String,
    itemName: String,
    isRevealed: Boolean,
    onRevealChange: (Boolean) -> Unit,
    onDeleteClick: () -> Unit,
    modifier: Modifier = Modifier,
    deleteButtonTestTag: String = "swipe_delete_button_$itemId",
    content: @Composable () -> Unit
) {
    val density = LocalDensity.current
    val actionWidthDp = 64.dp
    val actionWidthPx = with(density) { actionWidthDp.toPx() }
    val decaySpec = rememberSplineBasedDecay<Float>()
    val scope = rememberCoroutineScope()

    val dragState = remember(actionWidthPx) {
        AnchoredDraggableState(
            initialValue = if (isRevealed) SwipeRevealState.REVEALED else SwipeRevealState.REST,
            anchors = DraggableAnchors {
                SwipeRevealState.REST at 0f
                SwipeRevealState.REVEALED at -actionWidthPx
            },
            positionalThreshold = { totalDistance -> totalDistance * 0.45f },
            velocityThreshold = { with(density) { 140.dp.toPx() } },
            snapAnimationSpec = tween(durationMillis = 180),
            decayAnimationSpec = decaySpec
        )
    }

    LaunchedEffect(dragState.currentValue) {
        val revealedNow = dragState.currentValue == SwipeRevealState.REVEALED
        if (revealedNow != isRevealed) {
            onRevealChange(revealedNow)
        }
    }

    LaunchedEffect(isRevealed) {
        val target = if (isRevealed) SwipeRevealState.REVEALED else SwipeRevealState.REST
        if (dragState.targetValue != target) {
            dragState.animateTo(target)
        }
    }

    val currentOffset = dragState.offset.takeIf { !it.isNaN() } ?: 0f
    val showBackground = currentOffset < -2f || isRevealed
    val destructiveColor = LocalKeepwiseColors.current.destructive

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
    ) {
        if (showBackground) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .padding(end = 2.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 52.dp, height = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(destructiveColor)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = stringResource(R.string.cd_delete_named_item, itemName)
                        ) {
                            scope.launch {
                                dragState.animateTo(SwipeRevealState.REST)
                            }
                            onDeleteClick()
                        }
                        .testTag(deleteButtonTestTag),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = KeepwiseIcons.Delete,
                        contentDescription = stringResource(R.string.cd_delete_named_item, itemName),
                        tint = Color.White,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .offset { IntOffset(currentOffset.roundToInt(), 0) }
                .anchoredDraggable(
                    state = dragState,
                    orientation = Orientation.Horizontal
                )
        ) {
            content()
        }
    }
}
