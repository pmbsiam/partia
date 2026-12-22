package com.patria.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.Query

val SORTS = mapOf("Latest" to "createdAt", "Trending" to "trending", "Most viewed" to "views")

fun publicVideos(): Query = db.collection("videos").whereEqualTo("visibility", "public").whereEqualTo("published", true)

@Composable
fun VideoCard(v: DocumentSnapshot, go: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().clickable { go("video/${v.id}") }.padding(bottom = 10.dp)) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(MaterialTheme.colorScheme.surfaceVariant)) {
            AsyncImage(v.s("thumb"), v.s("title"), Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            val sec = v.n("durationSec")
            val tag = when {
                v.b("processing") -> "Processing"
                v.s("kind") == "telegram" -> "Telegram"
                v.s("visibility") != "public" -> v.s("visibility")
                sec > 0 -> "%d:%02d".format(sec / 60, sec % 60)
                else -> ""
            }
            if (tag.isNotEmpty()) Text(tag, color = Color.White, fontSize = 12.sp, modifier = Modifier.align(Alignment.BottomEnd)
                .padding(6.dp).background(Color(0xCC000000), RoundedCornerShape(4.dp)).padding(horizontal = 5.dp, vertical = 1.dp))
        }
        Row(Modifier.padding(12.dp, 10.dp, 12.dp, 0.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Avatar(v.s("channelPhoto"), v.s("channelName")) { go("channel/${v.s("ownerId")}") }
            Column {
                Text(v.s("title"), maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                Text("${v.s("channelName")} · ${compact(v.n("views"))} views · ${ago(v.millis("createdAt"))}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
fun Chips(options: List<String>, selected: String, onPick: (String) -> Unit) {
    LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(options) { o -> FilterChip(selected == o, { onPick(o) }, { Text(o) }) }
    }
}

fun activeStatuses(): Query = db.collection("statuses").whereGreaterThan("expiresAt", Timestamp.now())

@Composable
fun HomeScreen(go: (String) -> Unit) {
    var sort by remember { mutableStateOf("Latest") }
    var category by remember { mutableStateOf("All") }
    var limit by remember { mutableLongStateOf(15) }
    val videos = liveQuery(sort, category, limit) {
        var q = publicVideos()
        if (category != "All") q = q.whereEqualTo("category", category)
        q.orderBy(SORTS.getValue(sort), Query.Direction.DESCENDING).limit(limit)
    }
    val lives = liveQuery(Unit) {
        db.collection("lives").whereEqualTo("active", true).whereEqualTo("visibility", "public")
            .orderBy("createdAt", Query.Direction.DESCENDING).limit(10)
    }
    val statuses = liveQuery(Unit) { activeStatuses().limit(100) }
    val grid = rememberLazyGridState()
    val atEnd by remember { derivedStateOf { (grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= grid.layoutInfo.totalItemsCount - 2 } }
    LaunchedEffect(atEnd, videos.size) { if (atEnd && videos.size >= limit) limit += 15 }

    Column {
        Row(Modifier.fillMaxWidth().padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Patria", fontSize = 26.sp, fontWeight = FontWeight.Black, style = LocalTextStyle.current.copy(brush = Gradient), modifier = Modifier.weight(1f))
            IconButton({ go("search") }) { Icon(Icons.Filled.Search, "Search") }
            IconButton({ go("notifications") }) { Icon(Icons.Outlined.Notifications, "Notifications") }
            Box(Modifier.padding(end = 10.dp)) { Avatar(myPhoto, myName, 30) { go("profile") } }
        }
        LazyVerticalGrid(GridCells.Adaptive(330.dp), state = grid) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    StatusRow(statuses, go)
                    Chips(SORTS.keys.toList(), sort) { sort = it; limit = 15 }
                    Chips(listOf("All") + CATEGORIES, category) { category = it; limit = 15 }
                    lives.forEach { l ->
                        ListItem({ Text(l.s("title")) }, Modifier.clickable { go("live/${l.id}") },
                            supportingContent = { Text(l.s("hostName")) },
                            trailingContent = { Text("● LIVE", color = Color.Red, fontWeight = FontWeight.Bold) })
                    }
                    if (videos.isEmpty()) Text("No videos here yet. Tap + to upload the first one.", Modifier.padding(32.dp))
                }
            }
            items(videos, key = { it.id }) { VideoCard(it, go) }
        }
    }
}

@Composable
fun SearchScreen(go: (String) -> Unit, back: () -> Unit) {
    var text by remember { mutableStateOf("") }
    var sort by remember { mutableStateOf("Relevance") }
    var category by remember { mutableStateOf("All") }
    val q = norm(text)
    val token = q.split(" ").maxByOrNull { it.length }.orEmpty().take(12)
    val found = liveQuery(token) {
        if (token.length < 2) null else publicVideos().whereArrayContains("searchTerms", token)
            .orderBy("createdAt", Query.Direction.DESCENDING).limit(200)
    }
    val rows = found.mapNotNull { v -> searchScore(v, q)?.let { v to it } }
        .filter { category == "All" || it.first.s("category") == category }
        .sortedByDescending { (v, score) ->
            when (sort) {
                "Latest" -> v.millis("createdAt").toDouble()
                "Trending" -> (v.get("trending") as? Number)?.toDouble() ?: 0.0
                "Most viewed" -> v.n("views").toDouble()
                else -> score.toDouble()
            }
        }.map { it.first }
    Screen("Search", back) {
        OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            placeholder = { Text("Search Patria") }, leadingIcon = { Icon(Icons.Filled.Search, null) }, singleLine = true, shape = RoundedCornerShape(50))
        Chips(listOf("Relevance") + SORTS.keys, sort) { sort = it }
        Chips(listOf("All") + CATEGORIES, category) { category = it }
        LazyVerticalGrid(GridCells.Adaptive(330.dp)) {
            if (token.length >= 2 && rows.isEmpty()) item { Text("No results", Modifier.padding(24.dp)) }
            items(rows, key = { it.id }) { VideoCard(it, go) }
        }
    }
}

@Composable
fun NotificationsScreen(go: (String) -> Unit, back: () -> Unit) {
    val rows = liveQuery(myId) { db.collection("users/$myId/notifications").orderBy("createdAt", Query.Direction.DESCENDING).limit(50) }
    Screen("Notifications", back) {
        androidx.compose.foundation.lazy.LazyColumn {
            items(rows, key = { it.id }) { n ->
                ListItem({ Text(n.s("title")) }, Modifier.clickable { go("${n.s("kind")}/${n.s("id")}") },
                    supportingContent = { Text("${n.s("body")} · ${ago(n.millis("createdAt"))}") },
                    leadingContent = { Icon(Icons.Filled.NotificationsActive, null) })
            }
        }
    }
}

@Composable
fun ShortsScreen(go: (String) -> Unit) {
    val ctx = LocalContext.current
    val videos = liveQuery(Unit) { publicVideos().whereEqualTo("isShort", true).orderBy("createdAt", Query.Direction.DESCENDING).limit(50) }
    if (videos.isEmpty()) {
        Box(Modifier.fillMaxSize(), Alignment.Center) { Text("No Shorts yet. Upload a vertical video under 3 minutes.", Modifier.padding(32.dp)) }
        return
    }
    val pager = rememberPagerState { videos.size }
    VerticalPager(pager, Modifier.fillMaxSize().background(Color.Black)) { page ->
        val v = videos[page]
        val mine = liveDoc("videos/${v.id}/reactions/$myId")
        var comments by remember { mutableStateOf(false) }
        val renditions = v.obj("renditions")
        val url = (renditions["q720"] ?: renditions["q480"] ?: renditions["q360"] ?: renditions.values.firstOrNull()) as? String
        Box(Modifier.fillMaxSize()) {
            if (page == pager.currentPage && url != null) {
                LoopPlayer(url, Modifier.fillMaxSize())
                LaunchedEffect(v.id) { registerView(v.id) }
            } else AsyncImage(v.s("thumb"), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            Column(Modifier.align(Alignment.BottomEnd).padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                @Composable fun act(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
                    IconButton(onClick) { Icon(icon, label, tint = Color.White) }
                    Text(label, color = Color.White, fontSize = 12.sp)
                }
                act(if (mine?.n("value") == 1L) Icons.Filled.ThumbUp else Icons.Outlined.ThumbUp, compact(v.n("likes"))) { react(v.id, mine?.n("value") ?: 0, 1) }
                act(if (mine?.n("value") == -1L) Icons.Filled.ThumbDown else Icons.Outlined.ThumbDown, "Dislike") { react(v.id, mine?.n("value") ?: 0, -1) }
                act(Icons.Outlined.Comment, compact(v.n("commentCount"))) { comments = true }
                act(Icons.Outlined.Share, "Share") { ctx.share("${v.s("title")}\n$SHARE_BASE${v.id}") }
                act(Icons.Outlined.OpenInNew, "Open") { go("video/${v.id}") }
            }
            Column(Modifier.align(Alignment.BottomStart).padding(12.dp).fillMaxWidth(0.75f).clip(RoundedCornerShape(8.dp))) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Avatar(v.s("channelPhoto"), v.s("channelName"), 34) { go("channel/${v.s("ownerId")}") }
                    Text(v.s("channelName"), color = Color.White, fontWeight = FontWeight.Bold)
                }
                Text(v.s("title"), color = Color.White, maxLines = 2)
            }
        }
        if (comments) ModalBottomSheet({ comments = false }) { Comments(v.id, Modifier.fillMaxHeight(0.7f)) }
    }
}
