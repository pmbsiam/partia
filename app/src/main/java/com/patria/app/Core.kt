package com.patria.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.DateUtils
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import coil.compose.AsyncImage
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.functions.FirebaseFunctions
import com.google.firebase.storage.FirebaseStorage
import org.json.JSONObject
import kotlinx.coroutines.*
import kotlinx.coroutines.tasks.await
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer

const val REGION = "us-central1" // keep equal to REGION in functions/index.js
const val SHARE_BASE = "https://patria-838f0.web.app/v/"
val CATEGORIES = listOf("Music", "Gaming", "News", "Sports", "Education", "Comedy", "Movies", "Tech", "Vlogs", "Other")

val auth get() = FirebaseAuth.getInstance()
val db get() = FirebaseFirestore.getInstance()
val store get() = FirebaseStorage.getInstance()
val functions get() = FirebaseFunctions.getInstance(REGION)
val myId get() = auth.currentUser?.uid ?: ""
val myName get() = auth.currentUser?.displayName?.takeIf { it.isNotBlank() } ?: "User"
val myPhoto get() = auth.currentUser?.photoUrl?.toString() ?: ""

/** Survives screen changes, so uploads keep running while you browse. */
val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

fun DocumentSnapshot.s(k: String) = get(k) as? String ?: ""
fun DocumentSnapshot.n(k: String) = (get(k) as? Number)?.toLong() ?: 0L
fun DocumentSnapshot.b(k: String) = get(k) == true
fun DocumentSnapshot.strings(k: String) = (get(k) as? List<*>)?.filterIsInstance<String>().orEmpty()
@Suppress("UNCHECKED_CAST")
fun DocumentSnapshot.obj(k: String) = (get(k) as? Map<String, Any?>).orEmpty()
fun DocumentSnapshot.millis(k: String) =
    getTimestamp(k, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)?.toDate()?.time ?: 0L

fun Context.toast(m: String?) = Toast.makeText(this, m ?: "Something went wrong", Toast.LENGTH_LONG).show()

/** Runs a suspend job and shows any error instead of crashing. */
fun Context.job(block: suspend CoroutineScope.() -> Unit) = appScope.launch {
    try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { toast(e.message) }
}

fun ago(t: Long) = if (t == 0L) "" else DateUtils.getRelativeTimeSpanString(t).toString()
fun compact(n: Long) = when {
    n >= 1_000_000 -> "%.1fM".format(n / 1e6)
    n >= 1_000 -> "%.1fK".format(n / 1e3)
    else -> n.toString()
}

/* ---------- search (same normalise + scoring idea as the old GEN-Z search worker) ---------- */
fun norm(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase()
    .replace(Regex("[^\\p{L}\\p{M}\\p{N}_]+"), " ").trim()

fun searchTerms(vararg fields: String): List<String> {
    val out = LinkedHashSet<String>()
    for (w in norm(fields.joinToString(" ")).split(" ").filter { it.isNotEmpty() }) {
        for (i in 2..minOf(w.length, 12)) out.add(w.take(i))
        out.add(w)
        if (out.size > 300) break
    }
    return out.toList()
}

fun searchScore(v: DocumentSnapshot, q: String): Int? {
    val title = norm(v.s("title"))
    val all = norm(listOf(v.s("title"), v.s("description"), v.strings("tags").joinToString(" "), v.s("channelName")).joinToString(" "))
    val words = q.split(" ").filter { it.isNotEmpty() }
    if (!words.all { it in all }) return null
    return (if (q in title) 120 else 0) + words.count { it in title } * 15
}

/* Sorting happens on the phone, so Firestore needs no composite indexes. */
fun List<DocumentSnapshot>.newest(field: String = "createdAt") = sortedByDescending {
    if (field == "createdAt" || field == "lastAt") it.millis(field).toDouble() else (it.get(field) as? Number)?.toDouble() ?: 0.0
}

/* ---------- live Firestore ---------- */
@Composable
fun liveQuery(vararg keys: Any?, query: () -> Query?): List<DocumentSnapshot> {
    var rows by remember(*keys) { mutableStateOf(emptyList<DocumentSnapshot>()) }
    val ctx = LocalContext.current
    DisposableEffect(*keys) {
        val reg = query()?.addSnapshotListener { s, e ->
            if (s != null) rows = s.documents
            if (e != null && e.code.name != "PERMISSION_DENIED") ctx.toast(e.message)
        }
        onDispose { reg?.remove() }
    }
    return rows
}

@Composable
fun liveDoc(path: String): DocumentSnapshot? {
    var doc by remember(path) { mutableStateOf<DocumentSnapshot?>(null) }
    DisposableEffect(path) {
        val reg = db.document(path).addSnapshotListener { s, _ -> doc = s }
        onDispose { reg.remove() }
    }
    return doc
}

/* ---------- files: 15 MB pieces stored in Telegram; Firestore keeps only the links ---------- */
const val PART = 15 * 1024 * 1024

data class Sent(val urls: List<String>, val size: Long, val name: String)

/** One string for a whole file, so it fits in a single index field. */
fun Sent.packed() = if (urls.size == 1) urls[0] else "tg:$PART:$size|" + urls.joinToString("|")

fun Context.fileInfo(uri: Uri): Pair<String, Long> {
    if (uri.scheme == "file") File(uri.path!!).let { return it.name to it.length() }
    contentResolver.query(uri, null, null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            val name = c.getString(c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) ?: "file"
            return name to c.getLong(c.getColumnIndexOrThrow(OpenableColumns.SIZE))
        }
    }
    return "file" to 0L
}

/** Address of the Cloudflare Worker, set once in Firestore at config/app, field fileServer. */
private suspend fun fileServer(): String =
    db.document("config/app").get().await().getString("fileServer")?.trim()?.trimEnd('/')?.takeIf { it.startsWith("https://") }
        ?: error("File server is not set up. Add fileServer in Firestore config/app.")

private suspend fun sendPart(server: String, type: String, data: ByteArray, size: Int): String {
    val token = auth.currentUser!!.getIdToken(false).await().token
    var failure = "Upload failed"
    repeat(6) { attempt ->
        val (code, body) = withContext(Dispatchers.IO) {
            val c = URL("$server/upload?type=" + Uri.encode(type)).openConnection() as HttpURLConnection
            try {
                c.requestMethod = "POST"
                c.doOutput = true
                c.connectTimeout = 30_000
                c.readTimeout = 180_000
                c.setRequestProperty("Authorization", "Bearer $token")
                c.setRequestProperty("Content-Type", "application/octet-stream")
                c.setFixedLengthStreamingMode(size)
                c.outputStream.use { it.write(data, 0, size) }
                val code = c.responseCode
                code to ((if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: "")
            } catch (e: IOException) {
                0 to (e.message ?: "Network error")
            } finally { c.disconnect() }
        }
        val json = runCatching { JSONObject(body) }.getOrNull()
        if (code == 200 && json != null) return json.getString("url")
        failure = json?.optString("error")?.takeIf { it.isNotEmpty() } ?: "Upload failed ($code)"
        if (code in 400..499 && code != 429) error(failure)
        // Telegram limits how fast a channel accepts files: wait as long as it asks.
        delay(1000L * (json?.optInt("retryAfter")?.takeIf { it > 0 } ?: (attempt + 1) * 3))
    }
    error(failure)
}

suspend fun Context.upload(uri: Uri, progress: (String) -> Unit = {}): Sent {
    val (name, size) = fileInfo(uri)
    val type = contentResolver.getType(uri)
        ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
        ?: "application/octet-stream"
    val server = fileServer()
    val expected = if (size > 0) ((size + PART - 1) / PART).toString() else "?"
    val urls = mutableListOf<String>()
    var total = 0L
    val buffer = ByteArray(PART)
    withContext(Dispatchers.IO) { contentResolver.openInputStream(uri) ?: error("Cannot open file") }.use { input ->
        while (true) {
            val filled = withContext(Dispatchers.IO) {
                var n = 0
                while (n < PART) {
                    val r = input.read(buffer, n, PART - n)
                    if (r < 0) break
                    n += r
                }
                n
            }
            if (filled == 0) break
            progress("Sending part ${urls.size + 1}/$expected...")
            urls += sendPart(server, type, buffer, filled)
            total += filled
        }
    }
    check(urls.isNotEmpty()) { "The file is empty" }
    return Sent(urls, total, name)
}

/** Downloads every part once and returns a single joined file. */
suspend fun Context.joined(urls: List<String>, name: String, id: String): File = withContext(Dispatchers.IO) {
    val dir = File(cacheDir, "dl").apply { mkdirs() }
    val safe = name.replace(Regex("[^\\p{L}\\p{M}\\p{N}._ -]"), "_").takeLast(80)
    val out = File(dir, "${id}_$safe")
    if (!out.exists()) {
        val tmp = File(dir, "$id.tmp")
        tmp.outputStream().use { sink -> urls.forEach { u -> URL(u).openStream().use { it.copyTo(sink) } } }
        check(tmp.renameTo(out)) { "Could not save file" }
    }
    out
}

fun Context.openFile(file: File) {
    val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
    val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
    try {
        startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: Exception) { toast("No app can open this file") }
}

fun Context.share(text: String) = startActivity(
    Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Share")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

/* ---------- UI kit ---------- */
val Pink = Color(0xFFFF4D9D)
val Violet = Color(0xFF8B5CF6)
val Blue = Color(0xFF3B82F6)
val Gradient = Brush.linearGradient(listOf(Pink, Violet, Blue))

@Composable
fun PatriaTheme(dark: Boolean, content: @Composable () -> Unit) {
    val scheme = if (dark) darkColorScheme(primary = Color(0xFFC4A7FF), secondary = Pink, tertiary = Blue,
        background = Color(0xFF0F0D14), surface = Color(0xFF0F0D14), surfaceVariant = Color(0xFF231F2E),
        secondaryContainer = Color(0xFF322A45))
    else lightColorScheme(primary = Violet, secondary = Pink, tertiary = Blue, background = Color.White,
        surface = Color.White, surfaceVariant = Color(0xFFF4EFFC), secondaryContainer = Color(0xFFEDE3FF))
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
fun Avatar(url: String, name: String, size: Int = 36, ring: Boolean = false, onClick: (() -> Unit)? = null) {
    var m: Modifier = Modifier.size(size.dp)
    if (ring) m = m.border(2.5.dp, Gradient, CircleShape).padding(4.dp)
    m = m.clip(CircleShape).background(Gradient)
    if (onClick != null) m = m.clickable(onClick = onClick)
    Box(m, contentAlignment = Alignment.Center) {
        Text(name.take(1).uppercase(), color = Color.White, fontWeight = FontWeight.Bold, fontSize = (size / 2.6).sp)
        if (url.isNotBlank()) AsyncImage(url, name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

@Composable
fun GradientButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    Box(modifier.clip(CircleShape).background(if (enabled) Gradient else Brush.linearGradient(listOf(Color.Gray, Color.Gray)))
        .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 22.dp, vertical = 11.dp), Alignment.Center) {
        Text(text, color = Color.White, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun Screen(title: String, back: (() -> Unit)?, actions: @Composable RowScope.() -> Unit = {}, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp).heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            if (back != null) IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            else Spacer(Modifier.width(12.dp))
            Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            actions()
        }
        content()
    }
}

@Composable
fun Choice(label: String, value: String, options: List<String>, modifier: Modifier = Modifier, onPick: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        OutlinedButton({ expanded = true }) { Text("$label: $value") }
        DropdownMenu(expanded, { expanded = false }) {
            options.forEach { o -> DropdownMenuItem({ Text(o) }, { onPick(o); expanded = false }) }
        }
    }
}

@Composable
fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f)); Switch(checked, onChange)
    }
}

/** System file/photo picker. No storage permission needed. */
@Composable
fun picker(mime: String, onPick: (Uri) -> Unit): () -> Unit {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { it?.let(onPick) }
    return { launcher.launch(mime) }
}

/** Ask for runtime permissions only when a feature needs them, like WhatsApp. */
@Composable
fun withPermission(vararg perms: String, action: () -> Unit): () -> Unit {
    val ctx = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r.values.all { it }) action() else ctx.toast("Permission needed. Allow it in app settings.")
    }
    return { launcher.launch(arrayOf(*perms)) }
}
