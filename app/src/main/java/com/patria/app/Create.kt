package com.patria.app

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.google.firebase.Timestamp
import com.google.firebase.firestore.FieldValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Calendar
import java.util.Date

private class VideoInfo(val seconds: Long = 0, val short: Boolean = false, val frame: File? = null)

/** Length, shape and a thumbnail frame, read on the phone. */
private suspend fun Context.readVideo(uri: Uri): VideoInfo = withContext(Dispatchers.IO) {
    val r = MediaMetadataRetriever()
    try {
        r.setDataSource(this@readVideo, uri)
        fun num(key: Int) = r.extractMetadata(key)?.toLongOrNull() ?: 0L
        val seconds = num(MediaMetadataRetriever.METADATA_KEY_DURATION) / 1000
        val rotated = num(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 != 0L
        val w = num(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
        val h = num(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
        val frame = r.getFrameAtTime(1_000_000)?.let { bitmap ->
            File(cacheDir, "thumb_${System.nanoTime()}.jpg").also { f ->
                f.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it) }
            }
        }
        VideoInfo(seconds, (if (rotated) w > h else h > w) && seconds <= 180, frame)
    } catch (e: RuntimeException) {
        VideoInfo()
    } finally { r.release() }
}

/** Visible while an upload runs, even if you leave the screen. */
val uploadStatus = mutableStateOf("")

fun youtubeId(url: String) =
    Regex("(?:youtu\\.be/|youtube\\.com/(?:watch\\?v=|shorts/|live/|embed/))([\\w-]{11})").find(url)?.groupValues?.get(1)

val VISIBILITY = mapOf("Public" to "public", "Unlisted" to "unlisted", "Private" to "private", "Members only" to "members", "Scheduled" to "scheduled")

@Composable
fun CreateScreen(go: (String) -> Unit, back: () -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    Screen("Create", back) {
        TabRow(tab) {
            listOf("Video", "Post / Poll", "Go live").forEachIndexed { i, t -> Tab(tab == i, { tab = i }, text = { Text(t) }) }
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when (tab) {
                0 -> VideoForm(go)
                1 -> PostForm(go)
                else -> {
                    Text("Go live in short segments, about 6 seconds behind real time.")
                    GradientButton("Set up live stream") { go("golive") }
                }
            }
        }
    }
}

@Composable
private fun VideoForm(go: (String) -> Unit) {
    val ctx = LocalContext.current
    var file by remember { mutableStateOf<Uri?>(null) }
    var thumb by remember { mutableStateOf<Uri?>(null) }
    var link by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var tags by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("Other") }
    var visibility by remember { mutableStateOf("Public") }
    var publishAt by remember { mutableLongStateOf(0L) }
    val pickVideo = picker("video/mp4") { file = it; if (title.isBlank()) title = ctx.fileInfo(it).first.substringBeforeLast('.') }
    val pickThumb = picker("image/*") { thumb = it }
    val yt = youtubeId(link)

    OutlinedButton(pickVideo) { Icon(Icons.Filled.VideoFile, null); Text(file?.let { ctx.fileInfo(it).first } ?: "Choose .mp4 file") }
    OutlinedTextField(link, { link = it }, Modifier.fillMaxWidth(), label = { Text("or paste a YouTube link") }, singleLine = true)
    OutlinedTextField(title, { title = it.take(100) }, Modifier.fillMaxWidth(), label = { Text("Title") })
    OutlinedTextField(description, { description = it.take(5000) }, Modifier.fillMaxWidth(), label = { Text("Description") }, minLines = 3)
    OutlinedTextField(tags, { tags = it }, Modifier.fillMaxWidth(), label = { Text("Tags, separated by commas") })
    OutlinedButton(pickThumb) { Icon(Icons.Filled.Image, null); Text("Thumbnail") }
    thumb?.let { AsyncImage(it, null, Modifier.fillMaxWidth().aspectRatio(16f / 9f), contentScale = ContentScale.Crop) }
    Choice("Category", category, CATEGORIES) { category = it }
    Choice("Visibility", visibility, VISIBILITY.keys.toList()) { visibility = it }
    if (visibility == "Scheduled") OutlinedButton({
        val c = Calendar.getInstance()
        DatePickerDialog(ctx, { _, y, m, d ->
            TimePickerDialog(ctx, { _, h, min -> c.set(y, m, d, h, min); publishAt = c.timeInMillis },
                c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), false).show()
        }, c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)).show()
    }) { Text(if (publishAt == 0L) "Pick date and time" else Date(publishAt).toString()) }

    val ready = title.isNotBlank() && (file != null || yt != null) && uploadStatus.value.isEmpty() &&
        (visibility != "Scheduled" || publishAt > System.currentTimeMillis())
    GradientButton("Upload", Modifier.fillMaxWidth(), ready) {
        val app = ctx.applicationContext
        val video = file
        val image = thumb
        uploadStatus.value = "Starting…"
        app.job {
            try {
                val ref = db.collection("videos").document()
                val channel = db.document("channels/$myId").get().await()
                var thumbUrl = if (video == null && yt != null) "https://i.ytimg.com/vi/$yt/hqdefault.jpg" else ""
                if (image != null) thumbUrl = app.upload(image).urls.first()
                var renditions = emptyMap<String, String>()
                var info = VideoInfo()
                if (video != null) {
                    info = app.readVideo(video)
                    if (thumbUrl.isEmpty()) info.frame?.let { thumbUrl = app.upload(Uri.fromFile(it)).urls.first(); it.delete() }
                    renditions = mapOf("src" to app.upload(video) { uploadStatus.value = it }.packed())
                }
                val tagList = tags.split(",").map { it.trim().removePrefix("#") }.filter { it.isNotEmpty() }.take(20)
                val data = hashMapOf<String, Any>(
                    "ownerId" to myId, "channelName" to channel.s("name"), "channelPhoto" to channel.s("photo"),
                    "title" to title.trim(), "description" to description, "category" to category, "tags" to tagList,
                    "searchTerms" to searchTerms(title, tagList.joinToString(" "), channel.s("name"), description),
                    "visibility" to VISIBILITY.getValue(visibility), "published" to (visibility != "Scheduled"),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "kind" to if (video != null) "file" else "youtube", "youtubeId" to (if (video == null) yt ?: "" else ""),
                    "processing" to false, "thumb" to thumbUrl, "renditions" to renditions,
                    "captions" to emptyMap<String, String>(), "isShort" to (info.short || (video == null && "/shorts/" in link)), "durationSec" to info.seconds,
                    "views" to 0, "likes" to 0, "dislikes" to 0, "commentCount" to 0, "trending" to 0,
                )
                if (visibility == "Scheduled") data["publishAt"] = Timestamp(Date(publishAt))
                ref.set(data).await()
                app.toast("Published")
            } finally { uploadStatus.value = "" }
        }
    }
    if (uploadStatus.value.isNotEmpty()) {
        Text(uploadStatus.value + "  Keep Patria open until this finishes.")
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
private fun PostForm(go: (String) -> Unit) {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf("") }
    var image by remember { mutableStateOf<Uri?>(null) }
    var members by remember { mutableStateOf(false) }
    var options by remember { mutableStateOf(listOf("", "", "", "")) }
    var busy by remember { mutableStateOf(false) }
    OutlinedTextField(text, { text = it.take(3000) }, Modifier.fillMaxWidth(), label = { Text("Share something or ask a question") }, minLines = 3)
    OutlinedButton(picker("image/*") { image = it }) { Text(if (image == null) "Add image" else "Image selected") }
    Text("Poll options (leave empty for a normal post)")
    options.forEachIndexed { i, o ->
        OutlinedTextField(o, { v -> options = options.toMutableList().also { it[i] = v } }, Modifier.fillMaxWidth(), label = { Text("Option ${i + 1}") })
    }
    SwitchRow("Members only", members) { members = it }
    GradientButton("Post", Modifier.fillMaxWidth(), !busy && text.isNotBlank()) {
        busy = true
        ctx.job {
            try {
                val ref = db.collection("posts").document()
                val url = image?.let { ctx.upload(it).urls.first() } ?: ""
                ref.set(mapOf("ownerId" to myId, "text" to text.trim(), "image" to url, "membersOnly" to members,
                    "options" to options.filter { it.isNotBlank() }, "counts" to emptyMap<String, Long>(),
                    "createdAt" to FieldValue.serverTimestamp())).await()
                go("channel/$myId")
            } finally { busy = false }
        }
    }
}
