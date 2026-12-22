package com.patria.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.Query
import kotlinx.coroutines.launch

fun registerView(id: String) { appScope.launch { runCatching { functions.getHttpsCallable("registerView").call(mapOf("videoId" to id)) } } }

fun react(videoId: String, current: Long, value: Long) {
    val ref = db.document("videos/$videoId/reactions/$myId")
    if (current == value) ref.delete() else ref.set(mapOf("value" to value))
}

fun setSubscribed(channel: DocumentSnapshot, subscribed: Boolean) {
    val a = db.document("channels/${channel.id}/subs/$myId")
    val b = db.document("users/$myId/subscriptions/${channel.id}")
    val batch = db.batch()
    if (subscribed) {
        batch.set(a, mapOf("bell" to "all"))
        batch.set(b, mapOf("bell" to "all", "name" to channel.s("name"), "photo" to channel.s("photo")))
    } else { batch.delete(a); batch.delete(b) }
    batch.commit()
}

@Composable
fun SubscribeButton(channelId: String) {
    if (channelId == myId) return
    val channel = liveDoc("channels/$channelId") ?: return
    val sub = liveDoc("channels/$channelId/subs/$myId")
    if (sub?.exists() == true) Row(verticalAlignment = Alignment.CenterVertically) {
        val bell = sub.s("bell") != "none"
        IconButton({
            val value = mapOf("bell" to if (bell) "none" else "all")
            db.document("channels/$channelId/subs/$myId").update(value)
            db.document("users/$myId/subscriptions/$channelId").update(value)
        }) { Icon(if (bell) Icons.Filled.NotificationsActive else Icons.Outlined.NotificationsOff, "Bell") }
        FilledTonalButton({ setSubscribed(channel, false) }) { Text("Subscribed") }
    } else GradientButton("Subscribe") { setSubscribed(channel, true) }
}

@Composable
fun PlayerSurface(player: ExoPlayer, modifier: Modifier, controls: Boolean = true) {
    AndroidView({ PlayerView(it).apply { this.player = player; useController = controls; keepScreenOn = true } }, modifier.background(Color.Black))
}

@Composable
fun LoopPlayer(url: String, modifier: Modifier) {
    val ctx = LocalContext.current
    val player = remember(url) {
        ExoPlayer.Builder(ctx).build().apply {
            setMediaItem(MediaItem.fromUri(url)); repeatMode = Player.REPEAT_MODE_ONE; prepare(); play()
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    PlayerSurface(player, modifier, false)
}

private fun mediaItem(url: String, captions: Map<String, Any?>) = MediaItem.Builder().setUri(url)
    .setSubtitleConfigurations(captions.map { (lang, u) ->
        MediaItem.SubtitleConfiguration.Builder(Uri.parse(u as String))
            .setMimeType(MimeTypes.TEXT_VTT).setLanguage(lang).build()
    }).build()

/** ExoPlayer with YouTube-style quality and CC menus. */
@Composable
fun VideoPlayer(v: DocumentSnapshot, modifier: Modifier, onFullscreen: () -> Unit) {
    val ctx = LocalContext.current
    val renditions = v.obj("renditions")
    val captions = v.obj("captions")
    val qualities = renditions.keys.filter { it.startsWith("q") }.sortedByDescending { it.drop(1).toInt() }
    var quality by remember(v.id) { mutableStateOf("Auto") }
    var cc by remember(v.id) { mutableStateOf("Off") }
    val key = when {
        quality != "Auto" -> "q" + quality.dropLast(1)
        "q480" in qualities -> "q480"
        else -> qualities.firstOrNull() ?: "src"
    }
    val url = renditions[key] as? String
    val player = remember(v.id) { ExoPlayer.Builder(ctx).build().apply { playWhenReady = true } }
    DisposableEffect(player) { onDispose { player.release() } }
    LaunchedEffect(url, captions.keys.joinToString()) {
        if (url == null) return@LaunchedEffect
        val at = player.currentPosition
        player.setMediaItem(mediaItem(url, captions), at)
        player.prepare()
    }
    LaunchedEffect(cc) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, cc == "Off")
            .setPreferredTextLanguage(if (cc == "বাংলা") "bn" else if (cc == "English") "en" else "und").build()
    }
    Box(modifier.background(Color.Black), Alignment.Center) {
        if (url == null) Text(if (v.b("failed")) "Processing failed" else "Processing video…", color = Color.White)
        else PlayerSurface(player, Modifier.fillMaxSize())
        Row(Modifier.align(Alignment.TopEnd)) {
            var menu by remember { mutableStateOf("") }
            Box {
                IconButton({ menu = "cc" }) { Icon(if (cc == "Off") Icons.Outlined.ClosedCaption else Icons.Filled.ClosedCaption, "Captions", tint = Color.White) }
                DropdownMenu(menu == "cc", { menu = "" }) {
                    val names = mapOf("bn" to "বাংলা", "en" to "English", "und" to "Original")
                    (listOf("Off") + captions.keys.mapNotNull { names[it] }).forEach { o -> DropdownMenuItem({ Text(o) }, { cc = o; menu = "" }) }
                    if (captions.isEmpty()) DropdownMenuItem({ Text("No captions yet") }, { menu = "" })
                }
            }
            Box {
                IconButton({ menu = "q" }) { Icon(Icons.Outlined.Settings, "Quality", tint = Color.White) }
                DropdownMenu(menu == "q", { menu = "" }) {
                    (listOf("Auto") + qualities.map { "${it.drop(1)}p" }).forEach { o ->
                        DropdownMenuItem({ Text(if (o == quality) "✓ $o" else o) }, { quality = o; menu = "" })
                    }
                }
            }
            IconButton(onFullscreen) { Icon(Icons.Filled.Fullscreen, "Full screen", tint = Color.White) }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun YouTubePlayer(videoId: String, modifier: Modifier) {
    val safe = videoId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(11)
    var web by remember { mutableStateOf<WebView?>(null) }
    DisposableEffect(Unit) { onDispose { web?.destroy() } }
    AndroidView({ c ->
        WebView(c).apply {
            web = this
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            loadDataWithBaseURL("https://patria-838f0.web.app",
                """<body style="margin:0;background:#000"><iframe width="100%" height="100%" frameborder="0" allow="autoplay; encrypted-media" allowfullscreen referrerpolicy="strict-origin-when-cross-origin" src="https://www.youtube.com/embed/$safe?playsinline=1&autoplay=1&cc_load_policy=1"></iframe></body>""",
                "text/html", "utf-8", null)
        }
    }, modifier)
}

@Composable
private fun Pill(icon: ImageVector, label: String, onClick: () -> Unit) {
    FilledTonalButton(onClick, contentPadding = PaddingValues(horizontal = 14.dp)) {
        Icon(icon, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(label)
    }
}

@Composable
fun WatchScreen(id: String, go: (String) -> Unit, back: () -> Unit) {
    val ctx = LocalContext.current
    val activity = ctx as Activity
    val v = liveDoc("videos/$id")
    var full by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf(false) }
    val mine = liveDoc("videos/$id/reactions/$myId")
    val saved = liveDoc("users/$myId/saved/$id")
    fun fullscreen(on: Boolean) {
        full = on
        activity.requestedOrientation = if (on) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }
    BackHandler(full) { fullscreen(false) }
    DisposableEffect(Unit) { onDispose { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED } }
    if (v == null) { Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }; return }
    if (!v.exists()) { Screen("Unavailable", back) { Text("This video is private or was removed.", Modifier.padding(24.dp)) }; return }
    LaunchedEffect(id) { registerView(id) }

    Column(Modifier.fillMaxSize()) {
        val box = if (full) Modifier.fillMaxSize() else Modifier.fillMaxWidth().aspectRatio(16f / 9f)
        when (v.s("kind")) {
            "youtube" -> YouTubePlayer(v.s("youtubeId"), box)
            "telegram" -> Box(box.background(Color.Black), Alignment.Center) {
                GradientButton("Watch in Telegram") { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(v.s("link")))) }
            }
            else -> VideoPlayer(v, box) { fullscreen(!full) }
        }
        if (!full) Comments(id, Modifier.fillMaxSize()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.clickable { expanded = !expanded }) {
                    Text(v.s("title"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text("${compact(v.n("views"))} views · ${ago(v.millis("createdAt"))} · ${if (expanded) "less" else "...more"}", style = MaterialTheme.typography.bodySmall)
                    if (expanded) Text(v.s("description") + "\n" + v.strings("tags").joinToString(" ") { "#$it" }, Modifier.padding(top = 8.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Avatar(v.s("channelPhoto"), v.s("channelName")) { go("channel/${v.s("ownerId")}") }
                    val ch = liveDoc("channels/${v.s("ownerId")}")
                    Column(Modifier.weight(1f)) {
                        Text(v.s("channelName"), fontWeight = FontWeight.SemiBold, maxLines = 1)
                        Text("${compact(ch?.n("subscribers") ?: 0)} subscribers", style = MaterialTheme.typography.bodySmall)
                    }
                    SubscribeButton(v.s("ownerId"))
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val r = mine?.n("value") ?: 0
                    Pill(if (r == 1L) Icons.Filled.ThumbUp else Icons.Outlined.ThumbUp, compact(v.n("likes"))) { react(id, r, 1) }
                    Pill(if (r == -1L) Icons.Filled.ThumbDown else Icons.Outlined.ThumbDown, compact(v.n("dislikes"))) { react(id, r, -1) }
                    Pill(Icons.Outlined.Share, "Share") { ctx.share("${v.s("title")}\n$SHARE_BASE$id") }
                    val isSaved = saved?.exists() == true
                    Pill(if (isSaved) Icons.Filled.Bookmark else Icons.Outlined.BookmarkBorder, if (isSaved) "Saved" else "Save") {
                        val ref = db.document("users/$myId/saved/$id")
                        if (isSaved) ref.delete() else ref.set(mapOf("title" to v.s("title"), "at" to FieldValue.serverTimestamp()))
                    }
                    Pill(Icons.Outlined.Flag, "Report") { report = true }
                }
            }
        }
    }
    if (report) AlertDialog({ report = false }, {}, title = { Text("Report video") }, text = {
        Column {
            listOf("Spam or misleading", "Sexual content", "Violent content", "Hate or harassment", "Child safety", "Copyright").forEach { reason ->
                TextButton({
                    db.collection("reports").add(mapOf("by" to myId, "videoId" to id, "reason" to reason, "createdAt" to FieldValue.serverTimestamp()))
                    report = false; ctx.toast("Report sent")
                }) { Text(reason) }
            }
        }
    })
}

@Composable
fun Comments(videoId: String, modifier: Modifier, header: @Composable () -> Unit = {}) {
    val rows = liveQuery(videoId) { db.collection("videos/$videoId/comments").orderBy("createdAt", Query.Direction.DESCENDING).limit(100) }
    var text by remember { mutableStateOf("") }
    LazyColumn(modifier) {
        item { header() }
        item {
            Text("Comments ${rows.size}", Modifier.padding(12.dp), fontWeight = FontWeight.Bold)
            OutlinedTextField(text, { text = it.take(2000) }, Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                placeholder = { Text("Add a comment…") }, shape = RoundedCornerShape(24.dp), trailingIcon = {
                    IconButton({
                        if (text.isBlank()) return@IconButton
                        db.collection("videos/$videoId/comments").add(mapOf("uid" to myId, "name" to myName, "photo" to myPhoto,
                            "text" to text.trim(), "createdAt" to FieldValue.serverTimestamp()))
                        text = ""
                    }) { Icon(Icons.AutoMirrored.Filled.Send, "Post") }
                })
        }
        items(rows, key = { it.id }) { c ->
            ListItem({ Text(c.s("text")) },
                overlineContent = { Text("${c.s("name")} · ${ago(c.millis("createdAt"))}") },
                leadingContent = { Avatar(c.s("photo"), c.s("name"), 32) },
                trailingContent = if (c.s("uid") == myId) ({ IconButton({ c.reference.delete() }) { Icon(Icons.Outlined.Delete, "Delete") } }) else null)
        }
    }
}
