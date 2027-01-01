package cooking.zap.app.ui.screen

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cooking.zap.app.R
import cooking.zap.app.ui.component.KeepScreenOnWhileShown
import cooking.zap.app.viewmodel.CookingSession

/** Shorter than this (a phone on its side), the bottom controls share one row
 *  and the ingredients open beside the step. */
private val SHORT_SCREEN = 480.dp
private val BIG_BUTTON = 56.dp
private val SWIPE_DISTANCE = 56.dp

/** Room for the ingredients handle and the Back and Next row, with a little to
 *  spare. The floating video stays above it. */
internal val COOKING_CONTROLS_HEIGHT = 144.dp

/**
 * One recipe step at a time, readable from the counter, with the screen on
 * until the cook leaves. The step and the ingredients scroll inside their own
 * space, so the buttons stay on screen at any text size.
 *
 * [timerBar] is a running timer's bar. It has its own row here, so it can't
 * cover a button.
 */
@Composable
fun CookingScreen(
    session: CookingSession,
    onExit: () -> Unit,
    onBack: () -> Unit,
    onNext: () -> Unit,
    onDone: () -> Unit,
    onToggleIngredients: () -> Unit,
    onAddTimer: () -> Unit,
    timerBar: @Composable () -> Unit,
) {
    KeepScreenOnWhileShown()

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))
    ) {
        val short = maxHeight < SHORT_SCREEN
        Column(Modifier.fillMaxSize()) {
            TopRow(session, short, onExit)
            if (short) {
                Row(Modifier.fillMaxWidth().weight(1f)) {
                    Step(session, onBack, onNext, onAddTimer, Modifier.weight(1f).fillMaxHeight())
                    if (session.ingredientsOpen) {
                        Ingredients(session, Modifier.weight(1f).fillMaxHeight())
                    }
                }
                timerBar()
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IngredientsHandle(session, onToggleIngredients, Modifier.weight(1f))
                    BackButton(session, onBack, Modifier.weight(1f))
                    NextButton(session, onNext, onDone, Modifier.weight(1f))
                }
            } else {
                Step(session, onBack, onNext, onAddTimer, Modifier.weight(1f).fillMaxWidth())
                timerBar()
                IngredientsHandle(session, onToggleIngredients, Modifier.fillMaxWidth())
                if (session.ingredientsOpen) {
                    Ingredients(session, Modifier.weight(1f).fillMaxWidth())
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    BackButton(session, onBack, Modifier.weight(1f))
                    NextButton(session, onNext, onDone, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun TopRow(session: CookingSession, short: Boolean, onExit: () -> Unit) {
    val title: @Composable (Modifier) -> Unit = { modifier ->
        Text(
            text = session.title.orEmpty(),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier,
        )
    }
    val position: @Composable () -> Unit = {
        Text(
            text = stepPosition(session),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Row(
        Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = onExit,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onBackground),
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            Text(stringResource(R.string.cooking_exit), style = MaterialTheme.typography.titleMedium)
        }
        if (short) {
            title(Modifier.weight(1f))
            position()
        } else {
            Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                title(Modifier)
                position()
            }
        }
    }
}

@Composable
private fun stepPosition(session: CookingSession): String =
    stringResource(R.string.cooking_step_position, session.step + 1, session.steps.size)

@Composable
private fun Step(
    session: CookingSession,
    onBack: () -> Unit,
    onNext: () -> Unit,
    onAddTimer: () -> Unit,
    modifier: Modifier,
) {
    // Not saved, so every step starts at its top.
    val scroll = remember(session.step) { ScrollState(0) }
    val text = session.steps[session.step]
    val spoken = "${stepPosition(session)}. $text"
    val swipeBack by rememberUpdatedState(onBack)
    val swipeNext by rememberUpdatedState(onNext)
    val rightToLeft = LocalLayoutDirection.current == LayoutDirection.Rtl

    Column(
        modifier
            .pointerInput(rightToLeft) {
                var dragged = 0f
                detectHorizontalDragGestures(
                    onDragStart = { dragged = 0f },
                    onDragEnd = {
                        val forward = if (rightToLeft) dragged else -dragged
                        if (forward >= SWIPE_DISTANCE.toPx()) swipeNext()
                        else if (forward <= -SWIPE_DISTANCE.toPx()) swipeBack()
                    },
                ) { change, amount ->
                    change.consume()
                    dragged += amount
                }
            }
            .verticalScroll(scroll)
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 24.sp, lineHeight = 34.sp),
            color = MaterialTheme.colorScheme.onBackground,
            // The same node for every step: TalkBack reads it once when it changes.
            modifier = Modifier.fillMaxWidth().clearAndSetSemantics {
                contentDescription = spoken
                liveRegion = LiveRegionMode.Polite
            },
        )
        Button(
            onClick = onAddTimer,
            colors = quietButtonColors(),
            modifier = Modifier.fillMaxWidth().heightIn(min = BIG_BUTTON),
        ) {
            Icon(Icons.Outlined.Timer, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.cooking_add_timer), style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun IngredientsHandle(session: CookingSession, onToggle: () -> Unit, modifier: Modifier) {
    val open = session.ingredientsOpen
    Surface(
        onClick = onToggle,
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurface,
        // TalkBack takes "expanded" and "collapsed" from these actions.
        modifier = modifier.semantics {
            if (open) collapse { onToggle(); true } else expand { onToggle(); true }
        },
    ) {
        Row(
            Modifier.heightIn(min = BIG_BUTTON).padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                if (open) Icons.Filled.KeyboardArrowDown else Icons.Filled.KeyboardArrowUp,
                contentDescription = null,
            )
            Text(
                text = if (session.ingredients.isEmpty()) stringResource(R.string.cooking_ingredients)
                else stringResource(R.string.cooking_ingredients_count, session.ingredients.size),
                style = MaterialTheme.typography.titleMedium,
            )
        }
    }
}

@Composable
private fun Ingredients(session: CookingSession, modifier: Modifier) {
    Column(
        modifier
            .background(MaterialTheme.colorScheme.surface)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        session.servings?.let {
            Text(
                text = stringResource(R.string.cooking_servings, it),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (session.ingredients.isEmpty()) {
            Text(
                text = stringResource(R.string.cooking_no_ingredients),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        session.ingredients.forEach { line ->
            Text(
                text = line,
                style = MaterialTheme.typography.bodyLarge.copy(fontSize = 18.sp, lineHeight = 26.sp),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun BackButton(session: CookingSession, onBack: () -> Unit, modifier: Modifier) {
    Button(
        onClick = onBack,
        enabled = !session.isFirstStep,
        colors = quietButtonColors(),
        modifier = modifier.heightIn(min = BIG_BUTTON),
    ) {
        Text(stringResource(R.string.btn_back), style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun NextButton(session: CookingSession, onNext: () -> Unit, onDone: () -> Unit, modifier: Modifier) {
    val last = session.isLastStep
    Button(
        onClick = if (last) onDone else onNext,
        // White on the brand orange is under 4.5:1, so this uses the text color.
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.onSurface,
            contentColor = MaterialTheme.colorScheme.surface,
        ),
        modifier = modifier.heightIn(min = BIG_BUTTON),
    ) {
        Text(
            stringResource(if (last) R.string.btn_done else R.string.btn_next),
            style = MaterialTheme.typography.titleMedium,
        )
    }
}

@Composable
private fun quietButtonColors() = ButtonDefaults.buttonColors(
    containerColor = MaterialTheme.colorScheme.surfaceVariant,
    contentColor = MaterialTheme.colorScheme.onSurface,
)
