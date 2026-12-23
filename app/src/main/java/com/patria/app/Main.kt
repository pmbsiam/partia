package com.patria.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.UserProfileChangeRequest
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.SetOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.security.MessageDigest

var openChatId: String? = null
val pendingRoute = mutableStateOf<String?>(null)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        route(intent)
        setContent {
            val prefs = remember { getSharedPreferences("ui", Context.MODE_PRIVATE) }
            val system = androidx.compose.foundation.isSystemInDarkTheme()
            var dark by remember { mutableStateOf(prefs.getBoolean("dark", system)) }
            PatriaTheme(dark) {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.safeDrawingPadding()) {
                        var user by remember { mutableStateOf(auth.currentUser?.uid) }
                        var ready by remember { mutableStateOf(false) }
                        if (user == null) AuthScreen { user = myId }
                        else {
                            LaunchedEffect(user) {
                                try { ensureProfile(); saveToken(); ready = true }
                                catch (e: Exception) { toast(e.message); ready = true }
                            }
                            if (ready) App(dark, { dark = it; prefs.edit().putBoolean("dark", it).apply() }) {
                                signOutNow { user = null; ready = false }
                            } else Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); route(intent) }

    private fun route(i: Intent?) {
        val kind = i?.getStringExtra("kind")
        val id = i?.getStringExtra("id") ?: i?.data?.lastPathSegment
        if (id == null || !id.matches(Regex("[\\w-]+"))) return
        pendingRoute.value = when (kind ?: i?.data?.host) {
            "video" -> "video/$id"; "chat" -> "chat/$id"; "live" -> "live/$id"; "call" -> "call/$id"; else -> null
        }
    }

    private fun signOutNow(done: () -> Unit) = job {
        val token = FirebaseMessaging.getInstance().token.await()
        db.document("users/$myId/private/push").set(mapOf("tokens" to FieldValue.arrayRemove(token)), SetOptions.merge()).await()
        GoogleSignIn.getClient(this@MainActivity, GoogleSignInOptions.DEFAULT_SIGN_IN).signOut()
        auth.signOut(); done()
    }
}

/** Every account gets a channel on first sign-in, like YouTube. */
suspend fun ensureProfile() {
    val user = db.document("users/$myId")
    if (!user.get().await().exists()) {
        val handle = "@" + norm(myName).replace(" ", "").take(16) + myId.take(4).lowercase()
        val data = mapOf("name" to myName, "nameLower" to myName.lowercase(), "photo" to myPhoto, "handle" to handle)
        db.batch()
            .set(user, data)
            .set(db.document("channels/$myId"), data + mapOf("about" to "", "subscribers" to 0))
            .commit().await()
    }
    auth.currentUser?.email?.let {
        db.document("emailIndex/${sha256(it.lowercase())}").set(mapOf("uid" to myId)).await()
    }
}

fun sha256(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

suspend fun saveToken(token: String? = null) {
    val t = token ?: FirebaseMessaging.getInstance().token.await()
    db.document("users/$myId/private/push").set(mapOf("tokens" to FieldValue.arrayUnion(t)), SetOptions.merge()).await()
}

@Composable
fun AuthScreen(done: () -> Unit) {
    val ctx = LocalContext.current
    var signUp by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    fun go(block: suspend () -> Unit) {
        busy = true
        ctx.job { try { block(); done() } finally { busy = false } }
    }
    val google = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        go {
            val account = try {
                GoogleSignIn.getSignedInAccountFromIntent(r.data).await()
            } catch (e: ApiException) {
                error(if (e.statusCode == 10) "Google sign-in is not set up: add this APK's SHA-1 in Firebase, then rebuild."
                    else "Google sign-in failed (code ${e.statusCode})")
            }
            auth.signInWithCredential(GoogleAuthProvider.getCredential(account.idToken, null)).await()
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(84.dp).clip(CircleShape).background(Gradient), Alignment.Center) {
            Icon(Icons.Filled.PlayArrow, null, Modifier.size(52.dp), Color.White)
        }
        Text("Patria", fontSize = 34.sp, fontWeight = FontWeight.Black, style = LocalTextStyle.current.copy(brush = Gradient))
        if (signUp) OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Name") })
        OutlinedTextField(email, { email = it }, Modifier.fillMaxWidth(), label = { Text("Email") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), singleLine = true)
        OutlinedTextField(pass, { pass = it }, Modifier.fillMaxWidth(), label = { Text("Password") },
            visualTransformation = PasswordVisualTransformation(), singleLine = true)
        GradientButton(if (signUp) "Create account" else "Sign in", Modifier.fillMaxWidth(), !busy && email.isNotBlank() && pass.length >= 6) {
            go {
                if (signUp) {
                    val u = auth.createUserWithEmailAndPassword(email.trim(), pass).await().user!!
                    u.updateProfile(UserProfileChangeRequest.Builder().setDisplayName(name.trim().ifBlank { email.substringBefore('@') }).build()).await()
                } else auth.signInWithEmailAndPassword(email.trim(), pass).await()
            }
        }
        OutlinedButton({
            val options = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
                .requestIdToken(ctx.getString(R.string.default_web_client_id)).requestEmail().build()
            google.launch(GoogleSignIn.getClient(ctx, options).signInIntent)
        }, Modifier.fillMaxWidth(), enabled = !busy) { Text("Continue with Google") }
        TextButton({ signUp = !signUp }) { Text(if (signUp) "I already have an account" else "New here? Create account") }
        if (busy) CircularProgressIndicator()
    }
}

@Composable
fun App(dark: Boolean, setDark: (Boolean) -> Unit, signOut: () -> Unit) {
    val nav = rememberNavController()
    val current = nav.currentBackStackEntryAsState().value?.destination?.route
    val go: (String) -> Unit = { nav.navigate(it) { launchSingleTop = true } }
    val back: () -> Unit = { nav.popBackStack() }

    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) { if (Build.VERSION.SDK_INT >= 33) notify.launch(Manifest.permission.POST_NOTIFICATIONS) }
    LaunchedEffect(pendingRoute.value) { pendingRoute.value?.let { go(it); pendingRoute.value = null } }

    // Incoming call while the app is open
    val ringing = liveQuery(myId) { db.collection("calls").whereEqualTo("callee", myId).whereEqualTo("state", "ringing") }
    LaunchedEffect(ringing.map { it.id }) {
        ringing.firstOrNull { System.currentTimeMillis() - it.millis("createdAt") < 45_000 }?.let { go("call/${it.id}") }
    }

    val tabs = listOf("home", "shorts", "create", "inbox", "profile")
    Scaffold(
        contentWindowInsets = WindowInsets(0),
        bottomBar = {
            if (current in tabs) NavigationBar(windowInsets = WindowInsets(0)) {
                @Composable fun RowScope.item(route: String, label: String, on: ImageVector, off: ImageVector) =
                    NavigationBarItem(current == route, { go(route) }, { Icon(if (current == route) on else off, label) }, label = { Text(label) })
                item("home", "Home", Icons.Filled.Home, Icons.Outlined.Home)
                item("shorts", "Shorts", Icons.Filled.Bolt, Icons.Outlined.Bolt)
                NavigationBarItem(false, { go("create") }, {
                    Box(Modifier.size(40.dp).clip(CircleShape).background(Gradient).clickable { go("create") }, Alignment.Center) {
                        Icon(Icons.Filled.Add, "Upload", tint = Color.White)
                    }
                })
                item("inbox", "Inbox", Icons.Filled.Forum, Icons.Outlined.Forum)
                item("profile", "You", Icons.Filled.AccountCircle, Icons.Outlined.AccountCircle)
            }
        },
    ) { pad ->
        NavHost(nav, "home", Modifier.padding(pad)) {
            composable("home") { HomeScreen(go) }
            composable("search") { SearchScreen(go, back) }
            composable("notifications") { NotificationsScreen(go, back) }
            composable("shorts") { ShortsScreen(go) }
            composable("create") { CreateScreen(go, back) }
            composable("inbox") { InboxScreen(go) }
            composable("profile") { ChannelScreen(myId, go, null, dark, setDark, signOut) }
            composable("channel/{id}") { ChannelScreen(it.arguments!!.getString("id")!!, go, back) }
            composable("video/{id}") { WatchScreen(it.arguments!!.getString("id")!!, go, back) }
            composable("chat/{id}") { ChatScreen(it.arguments!!.getString("id")!!, go, back) }
            composable("chatinfo/{id}") { ChatInfoScreen(it.arguments!!.getString("id")!!, go, back) }
            composable("newchat/{mode}") { NewChatScreen(it.arguments!!.getString("mode")!!, go, back) }
            composable("status/{uid}") { StatusViewer(it.arguments!!.getString("uid")!!, go, back) }
            composable("golive") { GoLiveScreen(back) }
            composable("live/{id}") { LiveScreen(it.arguments!!.getString("id")!!, back) }
            composable("call/{id}") { CallScreen(it.arguments!!.getString("id")!!, back) }
        }
    }
}

class PushService : FirebaseMessagingService() {
    override fun onNewToken(token: String) { if (myId.isNotEmpty()) appScope.launch { runCatching { saveToken(token) } } }

    override fun onMessageReceived(message: RemoteMessage) {
        val d = message.data
        val kind = d["kind"] ?: return
        val id = d["id"] ?: return
        if (myId.isEmpty()) return
        if (kind == "chat") {
            db.document("chats/$id").update("deliveredAt.$myId", FieldValue.serverTimestamp())
            if (openChatId == id) return
        }
        val manager = getSystemService(NotificationManager::class.java)
        val channel = if (kind == "call") "calls" else "general"
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel(channel, if (kind == "call") "Calls" else "Notifications", NotificationManager.IMPORTANCE_HIGH))
        val open = PendingIntent.getActivity(this, id.hashCode(),
            Intent(this, MainActivity::class.java).putExtra("kind", kind).putExtra("id", id)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(id.hashCode(), NotificationCompat.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_notify).setContentTitle(d["title"]).setContentText(d["body"])
            .setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true).setContentIntent(open).build())
    }
}
