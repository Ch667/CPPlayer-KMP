package cp.player.app.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import cp.player.core.music.ArtistSummary

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ArtistChoiceSheet(artists: List<ArtistSummary>, dismiss: () -> Unit, select: (ArtistSummary) -> Unit) {
    ModalBottomSheet(onDismissRequest = dismiss) {
        Text("选择歌手", Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 440.dp), contentPadding = PaddingValues(bottom = 16.dp)) {
            items(artists.size) { i ->
                val artist = artists[i]
                val valid = artist.resourceId.isNotBlank() && artist.resourceId != "0"
                Row(Modifier.fillMaxWidth().clickable(enabled = valid) { dismiss(); select(artist) }.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(42.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
                        Text(artist.name.take(1), color = MaterialTheme.colorScheme.onSecondaryContainer)
                        if (!artist.avatarUrl.isNullOrBlank()) AsyncImage(model = artist.avatarUrl, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    }
                    Spacer(Modifier.width(14.dp))
                    Text(artist.name, style = MaterialTheme.typography.titleMedium, color = if (valid) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline)
                }
            }
        }
    }
}
