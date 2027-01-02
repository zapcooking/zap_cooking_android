package cooking.zap.app.ui.component

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import cooking.zap.app.bites.Bite
import cooking.zap.app.bites.BitesList

/** A round button over a video. */
@Composable
internal fun BiteButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(48.dp).background(Color.Black.copy(alpha = 0.6f), CircleShape),
        colors = IconButtonDefaults.iconButtonColors(contentColor = Color.White),
    ) {
        Icon(icon, contentDescription = label)
    }
}

internal fun shareBite(context: Context, bite: Bite, title: String) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, listOf(title, BitesList.shareUrl(bite)).filter { it.isNotEmpty() }.joinToString("\n"))
    }
    context.startActivity(Intent.createChooser(intent, null))
}
