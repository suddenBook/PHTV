package com.phtv.app.ui.input

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * How long a finger may rest on a component before it shows its pressed state. Mirrors Compose
 * foundation's tap-indication delay: without it, every scroll that starts on a card flashes the
 * pressed visual before the drag is recognised.
 */
private const val PRESS_INDICATION_DELAY_MS = 100L

private class PressHolder {
    var press: PressInteraction.Press? = null
}

/**
 * Adds touch / mouse / stylus tap support to an `androidx.tv.material3` clickable component.
 *
 * TV Material's internal `tvClickable` is `handleDPadEnter` + `focusable` + `semantics` — it
 * installs no pointer-input node at all, so a finger tap has no path to `onClick`. This supplies
 * the missing pointer path and nothing else: the TV component keeps sole ownership of D-pad/Enter,
 * focus and accessibility semantics.
 *
 * A `pointerInput` node implements only `PointerInputModifierNode`, and Compose dispatches key
 * events exclusively to `KeyInputModifierNode`s, so this can never observe a D-pad press — a remote
 * OK still fires `onClick` exactly once.
 *
 * [interactionSource] **must** be the same `remember { MutableInteractionSource() }` instance passed
 * to the TV component, remembered *per component instance*. It is this modifier's `pointerInput`
 * key, and that is what rebinds the gesture handler when a LazyLayout recycles a slot — hoisting one
 * shared instance would make a recycled card invoke the `onClick` it was previously bound to.
 */
@Composable
fun Modifier.touchClick(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
    onClick: () -> Unit,
): Modifier {
    // The gesture handler is compared by class rather than by instance, so the callback has to be
    // read through a state holder instead of captured — otherwise taps keep invoking the first one.
    val latestOnClick by rememberUpdatedState(onClick)
    // A press emitted from the gesture coroutine is never released if that coroutine is cancelled
    // mid-tap, which would leave the shared interaction source (and the TV component's pressed
    // visual) stuck. Track the outstanding press so disposal can retract it.
    val holder = remember(interactionSource) { PressHolder() }
    DisposableEffect(interactionSource, enabled) {
        onDispose {
            holder.press?.let { interactionSource.tryEmit(PressInteraction.Cancel(it)) }
            holder.press = null
        }
    }
    // Structural rather than a guard inside the block: an installed pointer node is hit-testable,
    // and Compose stops sibling hit-testing at the first node that reports a hit — so a disabled
    // component carrying an inert node would still swallow taps meant for whatever sits behind it.
    if (!enabled) return this
    return this.pointerInput(interactionSource) {
        detectTapGestures(
            onPress = { position ->
                coroutineScope {
                    val press = PressInteraction.Press(position)
                    val indication = launch {
                        delay(PRESS_INDICATION_DELAY_MS)
                        holder.press = press
                        interactionSource.emit(press)
                    }
                    val released = tryAwaitRelease()
                    if (indication.isActive) {
                        // Tap completed before the delay elapsed; show a brief press so it still reads.
                        indication.cancel()
                        if (released) {
                            interactionSource.emit(press)
                            interactionSource.emit(PressInteraction.Release(press))
                        }
                    } else {
                        interactionSource.emit(
                            if (released) PressInteraction.Release(press) else PressInteraction.Cancel(press),
                        )
                    }
                    holder.press = null
                }
            },
            onTap = { latestOnClick() },
        )
    }
}

/**
 * Makes this layout node hit-testable so Compose's sibling hit-test stops here, shielding anything
 * composed *behind* this overlay from taps.
 *
 * Deliberately consumes nothing. Blocking is structural — hit-testing short-circuits at the first
 * sibling that reports a hit — and consuming would actively break things: it cancels descendants'
 * taps (`waitForUpOrCancellation` re-checks consumption on the final pass) and makes Compose's
 * view-interop filter deliver `ACTION_CANCEL` to embedded Views such as Media3's `PlayerView`.
 *
 * Apply it to the overlay's own root, which is an *ancestor* of the overlay's interactive content —
 * never as a consuming wrapper around buttons, and never as a sibling of an `AndroidView`.
 */
fun Modifier.swallowPointerInput(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            awaitPointerEvent()
        }
    }
}

/** How far a horizontal drag must travel before it counts as an open/close swipe. */
private val SWIPE_TOGGLE_THRESHOLD = 40.dp

/**
 * Opens on an outward (rightward) drag and closes on an inward (leftward) one — the touch
 * equivalent of pressing LEFT into the rail and Back out of it.
 *
 * Pointer-only, so the D-pad path is untouched. Placed on the rail (and its scrim), it sits above
 * the items' own [touchClick]s: a plain tap never reaches the drag detector, and once a drag passes
 * the touch slop the consumed movement cancels the pending tap, so a swipe can't also select.
 */
@Composable
fun Modifier.swipeToToggle(onOpen: () -> Unit, onClose: () -> Unit): Modifier {
    val open by rememberUpdatedState(onOpen)
    val close by rememberUpdatedState(onClose)
    return pointerInput(Unit) {
        val threshold = SWIPE_TOGGLE_THRESHOLD.toPx()
        var travelled = 0f
        detectHorizontalDragGestures(
            onDragStart = { travelled = 0f },
            onDragEnd = {
                when {
                    travelled >= threshold -> open()
                    travelled <= -threshold -> close()
                }
                travelled = 0f
            },
            onDragCancel = { travelled = 0f },
        ) { change, amount ->
            travelled += amount
            change.consume()
        }
    }
}

/** A full-width horizontal drag scrubs this much of the video. */
private const val SWIPE_SEEK_FULL_WIDTH_MS = 120_000f

/**
 * Horizontal swipe over the video to scrub, reporting the running offset from where the gesture
 * started so the caller can preview a target and commit a single seek on release.
 *
 * [enabled] is latched when the gesture begins: once Media3's controller is showing it owns its own
 * seek bar, and a mid-gesture change of heart would be worse than either behaviour on its own.
 * A tap is left completely alone — the down is never consumed and nothing fires until the drag
 * clears the touch slop — so tap-to-toggle-controls still reaches PlayerView.
 */
@Composable
fun Modifier.swipeToSeek(
    enabled: () -> Boolean,
    onSeekStart: () -> Unit,
    onSeekDelta: (Long) -> Unit,
    onSeekEnd: () -> Unit,
): Modifier {
    val isEnabled by rememberUpdatedState(enabled)
    val start by rememberUpdatedState(onSeekStart)
    val delta by rememberUpdatedState(onSeekDelta)
    val end by rememberUpdatedState(onSeekEnd)
    return pointerInput(Unit) {
        var scrubbing = false
        var travelled = 0f
        detectHorizontalDragGestures(
            onDragStart = {
                scrubbing = isEnabled()
                travelled = 0f
                if (scrubbing) start()
            },
            onDragEnd = {
                if (scrubbing) end()
                scrubbing = false
            },
            onDragCancel = {
                if (scrubbing) end()
                scrubbing = false
            },
        ) { change, amount ->
            if (scrubbing) {
                travelled += amount
                delta((travelled / size.width * SWIPE_SEEK_FULL_WIDTH_MS).toLong())
                change.consume()
            }
        }
    }
}
