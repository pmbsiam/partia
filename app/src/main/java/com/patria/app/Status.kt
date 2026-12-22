package com.patria.app

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.tasks.await
import java.util.Date

@Composable
fun StatusRow(statuses: List<DocumentSnapshot>, go: (String) -> Unit) {
    val ctx = LocalContext.current
    val people = statuses.filter { it.s("uid") != myId }.distinctBy { it.s("uid") }
    val mine = statuses.any { it.s("uid") == myId }
    val add = picker("*/*") { uri ->
        val type = ctx.contentResolver.getType(uri).orEmpty()
        if (!type.startsWith("image/") && !type.startsWith("video/")) ctx.toast("Choose a photo or video")
        else {
            ctx.toast("Uploading status…")
            ctx.job {
                val ref = db.collection("statuses").document()
                val path = "status/$myId/${ref.id}"
                val sent = ctx.upload(uri, path)
                ref.set(mapOf("uid" to myId, "name" to myName, "photo" to myPhoto, "urls" to sent.urls, "path" to path,
                    "type" to if (type.startsWith("video/")) "video" else "image",
                    "createdAt" to FieldValue.serverTimestamp(),
                    "expiresAt" to Timestamp(Date(System.currentTimeMillis() + 24 * 3600_000L)))).await()
                ctx.toast("Status added")
            }
        }
    }
    LazyRow(contentPadding = PaddingValues(12.dp, 6.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box {
                    Avatar(myPhoto, myName, 64, mine) { if (mine) go("status/$myId") else add() }
                    Icon(Icons.Filled.AddCircle, "Add status", Modifier.align(Alignment.BottomEnd).size(22.dp).clickable(onClick = add), tint = Blue)
                }
                Text("Your status", style = MaterialTheme.typography.bodySmall)
            }
        }
        items(people, key = { it.s("uid") }) { s ->
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Avatar(s.s("photo"), s.s("name"), 64, true) { go("status/${s.s("uid")}") }
                Text(s.s("name"), Modifier.widthIn(max = 70.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
fun StatusViewer(uid: String, go: (String) -> Unit, back: () -> Unit) {
    val ctx = LocalContext.current
    val rows = liveQuery(uid) { db.collection("statuses").whereEqualTo("uid", uid) }
        .filter { it.millis("expiresAt") > System.currentTimeMillis() }.sortedBy { it.millis("createdAt") }
    var index by remember { mutableIntStateOf(0) }
    var reply by remember { mutableStateOf("") }
    var showViewers by remember { mutableStateOf(false) }
    val s = rows.getOrNull(index)
    if (s == null) { Screen("Status", back) { Text("No active status", Modifier.padding(24.dp)) }; return }
    val viewers = liveQuery(s.id) { if (uid == myId) db.collection("statuses/${s.id}/viewers") else null }
    val urls = s.strings("urls")
    var media by remember(s.id) { mutableStateOf<String?>(if (urls.size == 1) urls[0] else null) }
    var progress by remember(s.id) { mutableFloatStateOf(0f) }
    fun next() { if (index < rows.lastIndex) index++ else back() }
    LaunchedEffect(s.id) {
        if (uid != myId) db.document("statuses/${s.id}/viewers/$myId").set(mapOf("name" to myName, "at" to FieldValue.serverTimestamp()))
        if (urls.size > 1) media = Uri.fromFile(ctx.joined(urls, "status", s.id)).toString()
    }
    LaunchedEffect(s.id, reply.isEmpty(), showViewers) {
        if (s.s("type") != "image" || reply.isNotEmpty() || showViewers) return@LaunchedEffect
        while (progress < 1f) { delay(100); progress += 0.02f }
        next()
    }
    Column(Modifier.fillMaxSize().background(Color.Black)) {
        LinearProgressIndicator({ if (s.s("type") == "image") progress else (index + 1f) / rows.size }, Modifier.fillMaxWidth())
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            IconButton(back) { Icon(Icons.Filled.Close, "Close", tint = Color.White) }
            Avatar(s.s("photo"), s.s("name"))
            Text("${s.s("name")} · ${ago(s.millis("createdAt"))}", color = Color.White, modifier = Modifier.weight(1f))
            IconButton(::next) { Icon(Icons.Filled.SkipNext, "Next", tint = Color.White) }
        }
        Box(Modifier.weight(1f).fillMaxWidth().clickable { next() }, Alignment.Center) {
            val m = media
            if (m == null) CircularProgressIndicator()
            else if (s.s("type") == "video") LoopPlayer(m, Modifier.fillMaxSize())
            else AsyncImage(m, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        }
        if (uid == myId) Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly) {
            TextButton({ showViewers = true }) { Icon(Icons.Filled.Visibility, null); Text("  ${viewers.size} viewers") }
            TextButton({ s.reference.delete(); back() }) { Text("Delete") }
        } else OutlinedTextField(reply, { reply = it }, Modifier.fillMaxWidth().padding(8.dp), placeholder = { Text("Reply…") },
            textStyle = LocalTextStyle.current.copy(color = Color.White), trailingIcon = {
                IconButton({
                    val text = reply.trim()
                    if (text.isNotEmpty()) ctx.job {
                        val chat = openDm(uid, s.s("name"))
                        sendText(chat, "Replied to your status: $text")
                        reply = ""
                        go("chat/$chat")
                    }
                }) { Icon(Icons.AutoMirrored.Filled.Send, "Send", tint = Color.White) }
            })
    }
    if (showViewers) AlertDialog({ showViewers = false }, { TextButton({ showViewers = false }) { Text("Close") } },
        title = { Text("Viewed by") }, text = { Column { viewers.forEach { Text("${it.s("name")} · ${ago(it.millis("at"))}") } } })
}
