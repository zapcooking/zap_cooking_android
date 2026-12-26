package cooking.zap.app.ui.component

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp
import cooking.zap.app.repo.MemberBadge

/** The chef hat after a member's name. The label is read out by TalkBack. */
@Composable
fun MemberBadgeIcon(badge: MemberBadge, modifier: Modifier = Modifier) {
    Image(
        imageVector = remember(badge) { chefHat(Color(badge.hat), Color(badge.mark)) },
        contentDescription = badge.label,
        modifier = modifier.size(20.dp)
    )
}

/** The website's drawing (`MemberBadge.svelte`), path for path. */
private fun chefHat(hat: Color, mark: Color): ImageVector =
    ImageVector.Builder(
        name = "MemberBadge",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    )
        .addPath(
            pathData = addPathNodes(
                "M5.6 20.6 V14.4 A5.2 5.2 0 0 1 6.6 4.9 A5.9 5.9 0 0 1 17.4 4.9 " +
                    "A5.2 5.2 0 0 1 18.4 14.4 V20.6 A1.2 1.2 0 0 1 17.2 21.8 H6.8 " +
                    "A1.2 1.2 0 0 1 5.6 20.6Z"
            ),
            fill = SolidColor(hat)
        )
        // Check
        .addPath(
            pathData = addPathNodes("M8 11 L10.9 13.9 L16.2 8"),
            stroke = SolidColor(mark),
            strokeLineWidth = 2.5f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        )
        // Hat band
        .addPath(
            pathData = addPathNodes("M5.6 18.2 H18.4"),
            stroke = SolidColor(mark),
            strokeLineWidth = 1.3f
        )
        .build()
