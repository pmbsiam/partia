package com.patria.app

import android.Manifest
import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.window.Dialog
import androidx.core.content.FileProvider
import coil.compose.AsyncImage
import com.google.android.gms.tasks.Task
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.Query
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File

fun chatName(c: DocumentSnapshot?): String {
    if (c == null) return ""
    if (c.s("type") != "dm") return c.s("name")
    val other = c.strings("members").firstOrNull { it != myId } ?: myId
    return c.obj("names")[other] as? String ?: "Chat"
}

suspend fun openDm(uid: String, name: String): String {
    val id = listOf(myId, uid).sorted().joinToString("_")
    val ref = db.document("chats/$id")
    if (!ref.get().await().exists()) ref.set(mapOf("type" to "dm", "name" to "", "members" to listOf(myId, uid).distinct(),
        "admins" to emptyList<String>(), "names" to mapOf(myId to myName, uid to name),
        "onlyAdminsSend" to false, "onlyAdminsAdd" to false, "lastText" to "", "lastAt" to FieldValue.serverTimestamp())).await()
    return id
}

fun sendText(chat: String, text: String) = sendMessage(db.collection("chats/$chat/messages").document().id, chat, mapOf("type" to "text", "text" to text))

private fun sendMessage(id: String, chat: String, data: Map<String, Any>): Task<Void> {
    val preview = when (data["type"]) {
        "text" -> data["text"] as String
        "image" -> "Photo"
        "video" -> "Video"
        "voice" -> "Voice message"
        else -> data["fileName"] as? String ?: "File"
    }
    return db.batch()
        .set(db.document("chats/$chat/messages/$id"), data + mapOf("sender" to myId, "senderName" to myName, "createdAt" to FieldValue.serverTimestamp()))
        .update(db.document("chats/$chat"), mapOf("lastText" to preview.take(120), "lastAt" to FieldValue.serverTimestamp(), "lastSender" to myId))
        .commit()
}

fun Context.sendFile(chat: String, uri: Uri, type: String, progress: (String) -> Unit) = job {
    val id = db.collection("chats/$chat/messages").document().id
    try {
        val sent = upload(uri, progress)
        sendMessage(id, chat, mapOf("type" to type, "urls" to sent.urls, "fileName" to sent.name, "size" to sent.size)).await()
    } finally { progress("") }
}

@Composable
fun InboxScreen(go: (String) -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    val chats = liveQuery(myId) { db.collection("chats").whereArrayContains("members", myId).orderBy("lastAt", Query.Direction.DESCENDING).limit(100) }
    val channels = liveQuery(tab == 2) { if (tab == 2) db.collection("chats").whereEqualTo("type", "channel").limit(100) else null }
    val type = listOf("dm", "group", "channel")[tab]
    Box(Modifier.fillMaxSize()) {
        Screen("Inbox", null) {
            TabRow(tab) { listOf("Chats", "Groups", "Channels").forEachIndexed { i, t -> Tab(tab == i, { tab = i }, text = { Text(t) }) } }
            val followed = chats.filter { it.s("type") == type }
            LazyColumn {
                items(followed, key = { it.id }) { c ->
                    val unread = c.s("lastSender").let { it.isNotEmpty() && it != myId } &&
                        c.millis("lastAt") > ((c.obj("readAt")[myId] as? com.google.firebase.Timestamp)?.toDate()?.time ?: 0L)
                    ListItem({ Text(chatName(c)) }, Modifier.clickable { go("chat/${c.id}") },
                        supportingContent = { Text(c.s("lastText"), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        leadingContent = { Avatar("", chatName(c), 46) },
                        trailingContent = { Column(horizontalAlignment = Alignment.End) { Text(ago(c.millis("lastAt"))); if (unread) Badge() } })
                }
                if (tab == 2) {
                    item { Text("Discover channels", Modifier.padding(16.dp), style = MaterialTheme.typography.titleMedium) }
                    items(channels.filter { c -> followed.none { it.id == c.id } }, key = { "d" + it.id }) { c ->
                        ListItem({ Text(c.s("name")) }, Modifier.clickable { go("chat/${c.id}") },
                            leadingContent = { Avatar("", c.s("name"), 46) },
                            supportingContent = { Text("${c.strings("members").size} followers") },
                            trailingContent = { TextButton({ c.reference.update("members", FieldValue.arrayUnion(myId)) }) { Text("Follow") } })
                    }
                }
                if (followed.isEmpty() && tab != 2) item { Text("Nothing here yet. Tap + to start.", Modifier.padding(32.dp)) }
            }
        }
        FloatingActionButton({ go("newchat/$type") }, Modifier.align(Alignment.BottomEnd).padding(18.dp), containerColor = Violet) {
            Icon(Icons.Filled.Add, "New", tint = Color.White)
        }
    }
}

/** Reads emails from the phone's contacts and finds which of them are on Patria. */
private suspend fun Context.contactsOnPatria(): List<DocumentSnapshot> = withContext(Dispatchers.IO) {
    val emails = mutableSetOf<String>()
    contentResolver.query(ContactsContract.CommonDataKinds.Email.CONTENT_URI,
        arrayOf(ContactsContract.CommonDataKinds.Email.ADDRESS), null, null, null)?.use {
        while (it.moveToNext() && emails.size < 500) it.getString(0)?.let { e -> emails.add(e.trim().lowercase()) }
    }
    emails.mapNotNull { e ->
        val uid = db.document("emailIndex/${sha256(e)}").get().await().getString("uid")
        if (uid == null || uid == myId) null else db.document("users/$uid").get().await()
    }
}

@Composable
fun NewChatScreen(mode: String, go: (String) -> Unit, back: () -> Unit) {
    val ctx = LocalContext.current
    var name by remember { mutableStateOf("") }
    var search by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf(mapOf<String, String>()) }
    var contacts by remember { mutableStateOf(emptyList<DocumentSnapshot>()) }
    val found = liveQuery(search) {
        val q = search.trim().lowercase()
        if (q.length < 2) null else {
            val field = if (q.startsWith("@")) "handle" else "nameLower"
            db.collection("users").orderBy(field).startAt(q).endAt(q + "\uf8ff").limit(20)
        }
    }
    val findContacts = withPermission(Manifest.permission.READ_CONTACTS) {
        ctx.job { contacts = ctx.contactsOnPatria(); if (contacts.isEmpty()) ctx.toast("No contacts found on Patria") }
    }
    fun create(type: String) = ctx.job {
        val ref = db.collection("chats").document()
        val names = picked + (myId to myName)
        ref.set(mapOf("type" to type, "name" to name.trim(), "members" to names.keys.toList(), "admins" to listOf(myId),
            "names" to names, "onlyAdminsSend" to (type == "channel"), "onlyAdminsAdd" to false,
            "lastText" to "", "lastAt" to FieldValue.serverTimestamp())).await()
        back(); go("chat/${ref.id}")
    }
    Screen(when (mode) { "group" -> "New group"; "channel" -> "New channel"; else -> "New chat" }, back) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (mode != "dm") OutlinedTextField(name, { name = it.take(60) }, Modifier.fillMaxWidth(), label = { Text("Name") })
            if (mode == "channel") GradientButton("Create channel", enabled = name.isNotBlank()) { create("channel") }
            else {
                if (mode == "group") {
                    Text("Selected: ${picked.values.joinToString()}")
                    GradientButton("Create group", enabled = name.isNotBlank() && picked.isNotEmpty()) { create("group") }
                }
                OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), label = { Text("Search by name or @handle") })
                OutlinedButton(findContacts) { Icon(Icons.Filled.Contacts, null); Text("  Find from contacts") }
            }
        }
        if (mode != "channel") LazyColumn {
            items((found + contacts).distinctBy { it.id }.filter { it.id != myId }, key = { it.id }) { u ->
                ListItem({ Text(u.s("name")) }, Modifier.clickable {
                    if (mode == "group") picked = if (u.id in picked) picked - u.id else picked + (u.id to u.s("name"))
                    else ctx.job { val id = openDm(u.id, u.s("name")); back(); go("chat/$id") }
                }, supportingContent = { Text(u.s("handle")) }, leadingContent = { Avatar(u.s("photo"), u.s("name"), 42) },
                    trailingContent = { if (u.id in picked) Icon(Icons.Filled.CheckCircle, "Selected", tint = Violet) })
            }
        }
    }
}

@Composable
fun ChatScreen(id: String, go: (String) -> Unit, back: () -> Unit) {
    val ctx = LocalContext.current
    val chat = liveDoc("chats/$id")
    val rows = liveQuery(id) { db.collection("chats/$id/messages").orderBy("createdAt", Query.Direction.DESCENDING).limit(200) }
    var text by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf("") }
    var attach by remember { mutableStateOf(false) }
    var recorder by remember { mutableStateOf<MediaRecorder?>(null) }
    var cameraUri by remember { mutableStateOf<Uri?>(null) }
    var video by remember { mutableStateOf<File?>(null) }
    val members = chat?.strings("members").orEmpty()
    val member = myId in members
    val type = chat?.s("type").orEmpty()
    val canSend = member && (type == "dm" || myId in chat?.strings("admins").orEmpty() || (type == "group" && chat?.b("onlyAdminsSend") == false))

    DisposableEffect(id) { openChatId = id; onDispose { openChatId = null; recorder?.release() } }
    LaunchedEffect(rows.firstOrNull()?.id, member) {
        if (member) db.document("chats/$id").update("readAt.$myId", FieldValue.serverTimestamp(), "deliveredAt.$myId", FieldValue.serverTimestamp())
    }

    val send = { uri: Uri, kind: String -> ctx.sendFile(id, uri, kind) { progress = it }; Unit }
    val image = picker("image/*") { send(it, "image") }
    val movie = picker("video/*") { send(it, "video") }
    val file = picker("*/*") { send(it, "file") }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok -> if (ok) cameraUri?.let { send(it, "image") } }
    val takePhoto = withPermission(Manifest.permission.CAMERA) {
        val f = File(ctx.cacheDir, "photo_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
        cameraUri = uri; camera.launch(uri)
    }
    var voiceFile by remember { mutableStateOf<File?>(null) }
    val record = withPermission(Manifest.permission.RECORD_AUDIO) {
        val f = File(ctx.cacheDir, "voice_${System.currentTimeMillis()}.m4a")
        @Suppress("DEPRECATION")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else MediaRecorder()
        try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setOutputFile(f.absolutePath)
            r.prepare(); r.start()
            voiceFile = f; recorder = r
        } catch (e: Exception) { r.release(); ctx.toast(e.message) }
    }
    fun stopRecording() {
        val ok = runCatching { recorder?.stop() }.isSuccess
        recorder?.release(); recorder = null
        if (ok) voiceFile?.let { send(Uri.fromFile(it), "voice") }
    }
    fun call(withVideo: Boolean) {
        val other = members.firstOrNull { it != myId } ?: return
        ctx.job {
            val ref = db.collection("calls").document()
            ref.set(mapOf("caller" to myId, "callee" to other, "callerName" to myName, "video" to withVideo,
                "state" to "ringing", "createdAt" to FieldValue.serverTimestamp())).await()
            go("call/${ref.id}")
        }
    }

    Screen(chatName(chat), back, actions = {
        if (type == "dm") {
            IconButton({ call(false) }) { Icon(Icons.Filled.Call, "Voice call") }
            IconButton({ call(true) }) { Icon(Icons.Filled.Videocam, "Video call") }
        } else IconButton({ go("chatinfo/$id") }) { Icon(Icons.Filled.Info, "Info") }
    }) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), reverseLayout = true, contentPadding = PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(rows, key = { it.id }) { m -> Bubble(m, chat) { video = it } }
        }
        if (progress.isNotEmpty()) { Text(progress, Modifier.padding(horizontal = 12.dp)); LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (chat != null && !member && type == "channel")
            GradientButton("Follow", Modifier.fillMaxWidth().padding(8.dp)) { chat.reference.update("members", FieldValue.arrayUnion(myId)) }
        else if (!canSend) Text("Only admins can post here", Modifier.padding(16.dp))
        else Row(Modifier.padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box {
                IconButton({ attach = true }) { Icon(Icons.Filled.AttachFile, "Attach") }
                DropdownMenu(attach, { attach = false }) {
                    DropdownMenuItem({ Text("Photo") }, { attach = false; image() })
                    DropdownMenuItem({ Text("Video") }, { attach = false; movie() })
                    DropdownMenuItem({ Text("File") }, { attach = false; file() })
                }
            }
            OutlinedTextField(text, { text = it }, Modifier.weight(1f), placeholder = { Text(if (recorder != null) "Recording… tap stop to send" else "Message") },
                shape = RoundedCornerShape(26.dp), maxLines = 5)
            IconButton(takePhoto) { Icon(Icons.Filled.PhotoCamera, "Camera") }
            FilledIconButton({
                when {
                    recorder != null -> stopRecording()
                    text.isBlank() -> record()
                    else -> { sendText(id, text.trim()); text = "" }
                }
            }) { Icon(if (recorder != null) Icons.Filled.Stop else if (text.isBlank()) Icons.Filled.Mic else Icons.AutoMirrored.Filled.Send, "Send") }
        }
    }
    video?.let { f -> Dialog({ video = null }) { LoopPlayer(Uri.fromFile(f).toString(), Modifier.fillMaxWidth().aspectRatio(9f / 16f)) } }
}

@Composable
private fun Bubble(m: DocumentSnapshot, chat: DocumentSnapshot?, playVideo: (File) -> Unit) {
    val ctx = LocalContext.current
    val mine = m.s("sender") == myId
    val urls = m.strings("urls")
    var loading by remember { mutableStateOf(false) }
    fun openAttachment() {
        loading = true
        ctx.job {
            try {
                val f = ctx.joined(urls, m.s("fileName"), m.id)
                when (m.s("type")) {
                    "video" -> playVideo(f)
                    "voice" -> MediaPlayer().apply { setDataSource(f.path); setOnCompletionListener { it.release() }; prepare(); start() }
                    else -> ctx.openFile(f)
                }
            } finally { loading = false }
        }
    }
    Box(Modifier.fillMaxWidth(), if (mine) Alignment.CenterEnd else Alignment.CenterStart) {
        Surface(shape = RoundedCornerShape(16.dp), modifier = Modifier.widthIn(max = 300.dp),
            color = if (mine) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant) {
            Column(Modifier.padding(10.dp, 7.dp)) {
                if (!mine && chat?.s("type") == "group") Text(m.s("senderName"), color = Pink, style = MaterialTheme.typography.labelMedium)
                when (m.s("type")) {
                    "text" -> Text(m.s("text"))
                    "image" -> {
                        var model by remember { mutableStateOf<Any?>(urls.singleOrNull()) }
                        LaunchedEffect(m.id) { if (urls.size > 1) model = runCatching { ctx.joined(urls, m.s("fileName"), m.id) }.getOrNull() }
                        AsyncImage(model, m.s("fileName"), Modifier.size(240.dp).clickable { openAttachment() }, contentScale = ContentScale.Crop)
                    }
                    else -> Row(Modifier.clickable { openAttachment() }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (loading) CircularProgressIndicator(Modifier.size(24.dp))
                        else Icon(when (m.s("type")) { "video" -> Icons.Filled.PlayCircle; "voice" -> Icons.Filled.Mic; else -> Icons.Filled.InsertDriveFile }, null)
                        Text("  " + if (m.s("type") == "voice") "Voice message" else "${m.s("fileName")} (${m.n("size") / 1024} KB)")
                    }
                }
                Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                    Text(android.text.format.DateFormat.getTimeFormat(ctx).format(java.util.Date(m.millis("createdAt"))), style = MaterialTheme.typography.labelSmall)
                    if (mine && chat != null && chat.s("type") != "channel") Ticks(m, chat)
                    if (mine) Icon(Icons.Filled.Close, "Delete", Modifier.padding(start = 8.dp).size(12.dp).clickable { m.reference.delete() })
                }
            }
        }
    }
}

/** Clock = sending, one tick = sent, two = delivered, blue = read by everyone. */
@Composable
private fun Ticks(m: DocumentSnapshot, chat: DocumentSnapshot) {
    val others = chat.strings("members").filter { it != myId }
    val at = m.millis("createdAt")
    fun all(field: String) = others.isNotEmpty() && others.all { ((chat.obj(field)[it] as? com.google.firebase.Timestamp)?.toDate()?.time ?: 0L) >= at }
    val (icon, tint) = when {
        m.metadata.hasPendingWrites() -> Icons.Filled.Schedule to Color.Gray
        all("readAt") -> Icons.Filled.DoneAll to Color(0xFF2196F3)
        all("deliveredAt") -> Icons.Filled.DoneAll to Color.Gray
        else -> Icons.Filled.Done to Color.Gray
    }
    Icon(icon, "Status", Modifier.padding(start = 4.dp).size(16.dp), tint)
}

@Composable
fun ChatInfoScreen(id: String, go: (String) -> Unit, back: () -> Unit) {
    val chat = liveDoc("chats/$id") ?: return
    val ref = chat.reference
    val admin = myId in chat.strings("admins")
    val group = chat.s("type") == "group"
    val members = chat.strings("members")
    var search by remember { mutableStateOf("") }
    val found = liveQuery(search) {
        val q = search.trim().lowercase()
        if (q.length < 2) null else db.collection("users").orderBy("nameLower").startAt(q).endAt(q + "\uf8ff").limit(10)
    }
    Screen(chat.s("name"), back) {
        LazyColumn(Modifier.padding(horizontal = 12.dp)) {
            item {
                Text("${members.size} ${if (group) "members" else "followers"}")
                if (group && admin) {
                    SwitchRow("Only admins can send messages", chat.b("onlyAdminsSend")) { ref.update("onlyAdminsSend", it) }
                    SwitchRow("Only admins can add members", chat.b("onlyAdminsAdd")) { ref.update("onlyAdminsAdd", it) }
                }
                if (group && (admin || !chat.b("onlyAdminsAdd")))
                    OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), label = { Text("Add member by name") })
            }
            items(found.filter { it.id !in members }, key = { "a" + it.id }) { u ->
                ListItem({ Text(u.s("name")) }, trailingContent = {
                    TextButton({ ref.update(FieldPath.of("members"), FieldValue.arrayUnion(u.id), FieldPath.of("names", u.id), u.s("name")); search = "" }) { Text("Add") }
                })
            }
            if (group) items(members, key = { it }) { uid ->
                val isAdmin = uid in chat.strings("admins")
                ListItem({ Text(chat.obj("names")[uid] as? String ?: "Member") },
                    supportingContent = { if (isAdmin) Text("Admin") },
                    trailingContent = {
                        if (admin && uid != myId) Row {
                            TextButton({ ref.update("admins", if (isAdmin) FieldValue.arrayRemove(uid) else FieldValue.arrayUnion(uid)) }) {
                                Text(if (isAdmin) "Dismiss admin" else "Make admin")
                            }
                            TextButton({ ref.update("members", FieldValue.arrayRemove(uid), "admins", FieldValue.arrayRemove(uid)) }) { Text("Remove") }
                        }
                    })
            }
            item { TextButton({ ref.update("members", FieldValue.arrayRemove(myId), "admins", FieldValue.arrayRemove(myId)); back(); back() }) { Text(if (group) "Leave group" else "Unfollow") } }
        }
    }
}
