package com.patria.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.Query
import kotlinx.coroutines.tasks.await

@Composable
fun ChannelScreen(
    id: String, go: (String) -> Unit, back: (() -> Unit)?,
    dark: Boolean = false, setDark: ((Boolean) -> Unit)? = null, signOut: (() -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val own = id == myId
    val ch = liveDoc("channels/$id")
    val member = liveDoc("channels/$id/members/$myId")?.exists() == true
    var tab by remember { mutableStateOf("Videos") }
    val videos = liveQuery(id) {
        val q = db.collection("videos").whereEqualTo("ownerId", id)
        (if (own) q else q.whereEqualTo("visibility", "public").whereEqualTo("published", true))
            .orderBy("createdAt", Query.Direction.DESCENDING).limit(100)
    }
    val memberVideos = liveQuery(id, member) {
        if (own || !member) null else db.collection("videos").whereEqualTo("ownerId", id).whereEqualTo("visibility", "members")
            .whereEqualTo("published", true).orderBy("createdAt", Query.Direction.DESCENDING).limit(50)
    }
    val posts = liveQuery(id, member) {
        val q = db.collection("posts").whereEqualTo("ownerId", id)
        (if (own || member) q else q.whereEqualTo("membersOnly", false)).orderBy("createdAt", Query.Direction.DESCENDING).limit(50)
    }
    val saved = liveQuery(own) { if (own) db.collection("users/$myId/saved").orderBy("at", Query.Direction.DESCENDING).limit(100) else null }
    val subs = liveQuery(own) { if (own) db.collection("users/$myId/subscriptions") else null }
    val members = liveQuery(own) { if (own) db.collection("channels/$myId/members") else null }
    val hasStatus = liveQuery(id) { db.collection("statuses").whereEqualTo("uid", id) }.any { it.millis("expiresAt") > System.currentTimeMillis() }
    var edit by remember { mutableStateOf(false) }

    Screen(ch?.s("name") ?: "Channel", back, actions = {
        if (setDark != null) IconButton({ setDark(!dark) }) { Icon(if (dark) Icons.Filled.LightMode else Icons.Filled.DarkMode, "Theme") }
        if (signOut != null) IconButton(signOut) { Icon(Icons.Filled.Logout, "Sign out") }
    }) {
        LazyColumn {
            item {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Avatar(ch?.s("photo") ?: "", ch?.s("name") ?: "", 72, hasStatus, if (hasStatus) ({ go("status/$id") }) else null)
                    Column(Modifier.weight(1f)) {
                        Text(ch?.s("name") ?: "", style = MaterialTheme.typography.headlineSmall)
                        Text("${ch?.s("handle")} · ${compact(ch?.n("subscribers") ?: 0)} subscribers · ${videos.size} videos")
                        Text(ch?.s("about") ?: "")
                    }
                }
                Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (own) {
                        OutlinedButton({ edit = true }) { Text("Edit channel") }
                        OutlinedButton({
                            ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("uid", myId))
                            ctx.toast("User ID copied")
                        }) { Text("Copy user ID") }
                    } else SubscribeButton(id)
                }
                val tabs = if (own) listOf("Videos", "Posts", "Saved", "Subscriptions", "Members") else listOf("Videos", "Posts")
                Chips(tabs, tab) { tab = it }
            }
            when (tab) {
                "Videos" -> items(memberVideos + videos, key = { it.id }) { v ->
                    VideoCard(v, go)
                    if (own) StudioRow(v)
                }
                "Posts" -> items(posts, key = { it.id }) { PostCard(it) }
                "Saved" -> items(saved, key = { it.id }) { s ->
                    ListItem({ Text(s.s("title")) }, Modifier.clickable { go("video/${s.id}") }, leadingContent = { Icon(Icons.Filled.Bookmark, null) })
                }
                "Subscriptions" -> items(subs, key = { it.id }) { s ->
                    ListItem({ Text(s.s("name")) }, Modifier.clickable { go("channel/${s.id}") }, leadingContent = { Avatar(s.s("photo"), s.s("name")) })
                }
                "Members" -> {
                    item { AddMember() }
                    items(members, key = { it.id }) { m ->
                        ListItem({ Text(m.s("name")) }, trailingContent = { TextButton({ m.reference.delete() }) { Text("Remove") } })
                    }
                }
            }
        }
    }
    if (edit && ch != null) EditChannel(ch) { edit = false }
}

@Composable
private fun StudioRow(v: DocumentSnapshot) {
    var confirm by remember { mutableStateOf(false) }
    Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        val current = VISIBILITY.entries.firstOrNull { it.value == v.s("visibility") }?.key ?: "Public"
        Choice("Visibility", current, VISIBILITY.keys.filter { it != "Scheduled" }) {
            v.reference.update(mapOf("visibility" to VISIBILITY.getValue(it), "published" to true))
        }
        Text("  ${v.n("likes")} likes · ${v.n("commentCount")} comments", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        IconButton({ confirm = true }) { Icon(Icons.Outlined.Delete, "Delete") }
    }
    if (confirm) AlertDialog({ confirm = false }, { TextButton({ v.reference.delete(); confirm = false }) { Text("Delete") } },
        title = { Text("Delete this video?") }, dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } })
}

@Composable
private fun AddMember() {
    val ctx = LocalContext.current
    var handle by remember { mutableStateOf("") }
    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(handle, { handle = it }, Modifier.weight(1f), label = { Text("Add member by @handle") }, singleLine = true)
        TextButton({
            ctx.job {
                val user = db.collection("users").whereEqualTo("handle", "@" + handle.trim().removePrefix("@").lowercase()).limit(1).get().await().documents.firstOrNull()
                if (user == null) ctx.toast("No user with that handle")
                else { db.document("channels/$myId/members/${user.id}").set(mapOf("name" to user.s("name"))).await(); handle = "" }
            }
        }) { Text("Add") }
    }
}

@Composable
private fun EditChannel(ch: DocumentSnapshot, close: () -> Unit) {
    val ctx = LocalContext.current
    var name by remember { mutableStateOf(ch.s("name")) }
    var about by remember { mutableStateOf(ch.s("about")) }
    val pick = picker("image/*") { uri ->
        ctx.job {
            val url = ctx.upload(uri, "avatars/$myId/${System.currentTimeMillis()}").urls.first()
            db.document("channels/$myId").update("photo", url).await()
            db.document("users/$myId").update("photo", url).await()
        }
    }
    AlertDialog(close, {
        TextButton({
            val data = mapOf("name" to name.trim(), "nameLower" to name.trim().lowercase())
            db.document("users/$myId").update(data)
            db.document("channels/$myId").update(data + ("about" to about))
            close()
        }) { Text("Save") }
    }, title = { Text("Edit channel") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(pick) { Text("Change photo") }
            OutlinedTextField(name, { name = it }, label = { Text("Name") })
            OutlinedTextField(about, { about = it }, label = { Text("About") })
        }
    })
}

@Composable
fun PostCard(p: DocumentSnapshot) {
    val vote = liveDoc("posts/${p.id}/votes/$myId")
    val voted = vote?.exists() == true
    val counts = p.obj("counts")
    val total = counts.values.sumOf { (it as Number).toLong() }
    Card(Modifier.fillMaxWidth().padding(12.dp, 6.dp)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(ago(p.millis("createdAt")) + if (p.b("membersOnly")) " · Members only" else "", style = MaterialTheme.typography.bodySmall)
            Text(p.s("text"), fontWeight = FontWeight.Medium)
            if (p.s("image").isNotEmpty()) AsyncImage(p.s("image"), null, Modifier.fillMaxWidth().heightIn(max = 320.dp), contentScale = ContentScale.Fit)
            p.strings("options").forEachIndexed { i, o ->
                val n = (counts["o$i"] as? Number)?.toLong() ?: 0
                OutlinedButton({ db.document("posts/${p.id}/votes/$myId").set(mapOf("option" to i)) }, Modifier.fillMaxWidth(), enabled = !voted) {
                    Text(if (voted && total > 0) "$o  ${100 * n / total}%" else o)
                }
            }
            if (p.s("ownerId") == myId) TextButton({ p.reference.delete() }) { Text("Delete") }
        }
    }
}
