/* Patria backend: transcoding, captions, notifications, Telegram sync, cleanup. */
const { setGlobalOptions, logger } = require("firebase-functions/v2");
const { onDocumentCreated, onDocumentWritten } = require("firebase-functions/v2/firestore");
const { onCall, onRequest, HttpsError } = require("firebase-functions/v2/https");
const { onSchedule } = require("firebase-functions/v2/scheduler");
const { onTaskDispatched } = require("firebase-functions/v2/tasks");
const { defineSecret, defineString } = require("firebase-functions/params");
const { initializeApp } = require("firebase-admin/app");
const { getFirestore, FieldValue, Timestamp } = require("firebase-admin/firestore");
const { getStorage, getDownloadURL } = require("firebase-admin/storage");
const { getMessaging } = require("firebase-admin/messaging");
const { getFunctions } = require("firebase-admin/functions");
const { execFile } = require("child_process");
const { promisify } = require("util");
const fs = require("fs");
const os = require("os");
const path = require("path");
const run = promisify(execFile);

initializeApp();
// Must match your Firestore/Storage location. Change REGION here AND in the app (Data.kt) together.
const REGION = "us-central1";
setGlobalOptions({ region: REGION, maxInstances: 10 });
const db = getFirestore();
const bucket = () => getStorage().bucket();

const TELEGRAM_BOT_TOKEN = defineSecret("TELEGRAM_BOT_TOKEN");
const TELEGRAM_WEBHOOK_SECRET = defineSecret("TELEGRAM_WEBHOOK_SECRET");
const OPENAI_API_KEY = defineSecret("OPENAI_API_KEY");
const TELEGRAM_CHANNEL_ID = defineString("TELEGRAM_CHANNEL_ID", { default: "-1006008341351" });
const TELEGRAM_OWNER_UID = defineString("TELEGRAM_OWNER_UID", { default: "" });

const PART = 15 * 1024 * 1024;
const LIMIT = 18 * 1024 * 1024;
const BOT_DOWNLOAD_LIMIT = 20 * 1024 * 1024;
const LADDER = [144, 240, 360, 480, 720, 1080];

/* ---------- helpers ---------- */
const tmpDir = () => fs.mkdtempSync(path.join(os.tmpdir(), "p-"));
const words = (s) => String(s || "").normalize("NFKC").toLowerCase()
  .replace(/[^\p{L}\p{M}\p{N}_]+/gu, " ").split(" ").filter(Boolean);
function searchTerms(...fields) {
  const out = new Set();
  for (const w of words(fields.join(" "))) {
    for (let i = 2; i <= Math.min(w.length, 12); i++) out.add(w.slice(0, i));
    out.add(w);
    if (out.size > 300) break;
  }
  return [...out];
}
async function put(local, dest, contentType) {
  await bucket().upload(local, { destination: dest, metadata: { contentType } });
  return getDownloadURL(bucket().file(dest));
}
async function joinParts(prefix, out) {
  const [files] = await bucket().getFiles({ prefix });
  if (!files.length) throw new Error("No uploaded parts under " + prefix);
  files.sort((a, b) => a.name.localeCompare(b.name));
  const sink = fs.createWriteStream(out);
  for (const f of files) {
    await new Promise((res, rej) =>
      f.createReadStream().on("error", rej).on("end", res).pipe(sink, { end: false }));
  }
  await new Promise((res) => sink.end(res));
}

/* ---------- push ---------- */
async function push(uids, data, { store = false } = {}) {
  const ids = [...new Set(uids)];
  for (let i = 0; i < ids.length; i += 300) {
    const slice = ids.slice(i, i + 300);
    if (store) {
      const batch = db.batch();
      slice.forEach((u) => batch.set(db.collection(`users/${u}/notifications`).doc(),
        { ...data, createdAt: FieldValue.serverTimestamp() }));
      await batch.commit();
    }
    const docs = await db.getAll(...slice.map((u) => db.doc(`users/${u}/private/push`)));
    const tokens = [];
    docs.forEach((d) => (d.get("tokens") || []).forEach((t) => tokens.push({ t, ref: d.ref })));
    for (let j = 0; j < tokens.length; j += 500) {
      const group = tokens.slice(j, j + 500);
      const res = await getMessaging().sendEachForMulticast({
        tokens: group.map((x) => x.t), data, android: { priority: "high" },
      });
      await Promise.all(res.responses.map((r, k) =>
        r.error?.code === "messaging/registration-token-not-registered"
          ? group[k].ref.update({ tokens: FieldValue.arrayRemove(group[k].t) }) : null));
    }
  }
}

/* ---------- counters ---------- */
const delta = (e) => (e.data.after.exists ? 1 : 0) - (e.data.before.exists ? 1 : 0);
const bump = (ref, field, n) => (n ? ref.update({ [field]: FieldValue.increment(n) }).catch((e) => logger.warn(e.message)) : null);

exports.onReaction = onDocumentWritten("videos/{vid}/reactions/{uid}", (e) => {
  const b = e.data.before.get("value") || 0, a = e.data.after.get("value") || 0;
  if (a === b) return null;
  return db.doc(`videos/${e.params.vid}`).update({
    likes: FieldValue.increment((a === 1) - (b === 1)),
    dislikes: FieldValue.increment((a === -1) - (b === -1)),
  }).catch((err) => logger.warn(err.message));
});
exports.onComment = onDocumentWritten("videos/{vid}/comments/{id}", (e) =>
  bump(db.doc(`videos/${e.params.vid}`), "commentCount", delta(e)));
exports.onSub = onDocumentWritten("channels/{cid}/subs/{uid}", (e) =>
  bump(db.doc(`channels/${e.params.cid}`), "subscribers", delta(e)));
exports.onVote = onDocumentCreated("posts/{pid}/votes/{uid}", (e) =>
  db.doc(`posts/${e.params.pid}`).update({ [`counts.o${e.data.get("option")}`]: FieldValue.increment(1) }));

exports.registerView = onCall(async (req) => {
  if (!req.auth) throw new HttpsError("unauthenticated", "Sign in first");
  const vid = String(req.data?.videoId || "");
  if (!/^[\w-]{1,128}$/.test(vid)) throw new HttpsError("invalid-argument", "Bad id");
  const slot = Math.floor(Date.now() / (6 * 3600e3));
  try {
    await db.doc(`videos/${vid}/views/${req.auth.uid}_${slot}`).create({ at: FieldValue.serverTimestamp() });
  } catch { return { counted: false }; }
  await db.doc(`videos/${vid}`).update({ views: FieldValue.increment(1) });
  return { counted: true };
});

/* ---------- publish + subscriber notifications ---------- */
exports.onVideoWrite = onDocumentWritten("videos/{vid}", async (e) => {
  const v = e.data.after.data();
  if (!v || v.notified || !v.published || v.processing || !["public", "members"].includes(v.visibility)) return;
  const ref = e.data.after.ref;
  const first = await db.runTransaction(async (tx) => {
    if ((await tx.get(ref)).get("notified")) return false;
    tx.update(ref, { notified: true });
    return true;
  });
  if (!first) return;
  const col = v.visibility === "members" ? "members" : "subs";
  const snap = await db.collection(`channels/${v.ownerId}/${col}`).get();
  let ids = snap.docs.map((d) => d.id);
  const muted = await db.collection(`channels/${v.ownerId}/subs`).where("bell", "==", "none").get();
  const off = new Set(muted.docs.map((d) => d.id));
  ids = ids.filter((u) => u !== v.ownerId && !off.has(u));
  await push(ids, { kind: "video", id: e.params.vid, title: v.channelName || "New video", body: v.title || "" }, { store: true });
});

/* ---------- transcoding + captions ---------- */
exports.onUpload = onDocumentCreated("videos/{vid}", async (e) => {
  const v = e.data.data();
  if (v.kind !== "file" || !v.processing) return;
  await getFunctions().taskQueue(`locations/${REGION}/functions/transcode`)
    .enqueue({ videoId: e.params.vid }, { dispatchDeadlineSeconds: 1800 });
});

async function probe(file) {
  const { stdout } = await run(require("ffprobe-static").path,
    ["-v", "error", "-print_format", "json", "-show_streams", "-show_format", file]);
  const j = JSON.parse(stdout);
  const vs = j.streams.find((s) => s.codec_type === "video");
  if (!vs) throw new Error("No video stream");
  const rot = Math.abs(Number(vs.side_data_list?.find((x) => x.rotation)?.rotation || vs.tags?.rotate || 0)) % 180;
  return {
    w: rot ? vs.height : vs.width, h: rot ? vs.width : vs.height,
    duration: Number(j.format.duration || 0),
    audio: j.streams.some((s) => s.codec_type === "audio"),
  };
}

const stamp = (t) => {
  const ms = Math.round(t * 1000), p = (n, l = 2) => String(n).padStart(l, "0");
  return `${p(Math.floor(ms / 3600000))}:${p(Math.floor(ms / 60000) % 60)}:${p(Math.floor(ms / 1000) % 60)}.${p(ms % 1000, 3)}`;
};
const vtt = (cues) => "WEBVTT\n\n" + cues.map((c) => `${stamp(c.start)} --> ${stamp(c.end)}\n${c.text}\n`).join("\n");

async function captions(src, dir, vid, ffmpeg) {
  const key = OPENAI_API_KEY.value();
  if (!key || key === "none") return {};
  const chunk = 600; // 10 minute audio pieces stay far below Whisper's 25 MB limit
  await run(ffmpeg, ["-y", "-i", src, "-vn", "-ac", "1", "-ar", "16000", "-b:a", "48k",
    "-f", "segment", "-segment_time", String(chunk), path.join(dir, "a%03d.mp3")]);
  const pieces = fs.readdirSync(dir).filter((f) => /^a\d+\.mp3$/.test(f)).sort();
  const cues = []; let language = "";
  for (let i = 0; i < pieces.length; i++) {
    const form = new FormData();
    form.append("file", new Blob([fs.readFileSync(path.join(dir, pieces[i]))]), pieces[i]);
    form.append("model", "whisper-1");
    form.append("response_format", "verbose_json");
    const r = await fetch("https://api.openai.com/v1/audio/transcriptions",
      { method: "POST", headers: { Authorization: `Bearer ${key}` }, body: form });
    if (!r.ok) throw new Error(`Whisper ${r.status}: ${(await r.text()).slice(0, 200)}`);
    const j = await r.json();
    language = language || String(j.language || "").toLowerCase();
    for (const s of j.segments || []) {
      if (s.text.trim()) cues.push({ start: s.start + i * chunk, end: s.end + i * chunk, text: s.text.trim() });
    }
  }
  if (!cues.length) return {};
  const source = language.startsWith("bengali") || language === "bn" ? "bn"
    : language.startsWith("english") || language === "en" ? "en" : "und";
  const out = {};
  const save = async (code, list) => {
    const file = path.join(dir, `${code}.vtt`);
    fs.writeFileSync(file, vtt(list));
    out[code] = await put(file, `videos/${vid}/${code}.vtt`, "text/vtt");
  };
  await save(source, cues);
  try { // Bengali + English: translate whichever is missing
    const { Translate } = require("@google-cloud/translate").v2;
    const tr = new Translate();
    for (const target of ["bn", "en"].filter((c) => c !== source)) {
      const texts = [];
      for (let i = 0; i < cues.length; i += 100) {
        const [t] = await tr.translate(cues.slice(i, i + 100).map((c) => c.text), { to: target, format: "text" });
        texts.push(...t);
      }
      await save(target, cues.map((c, i) => ({ ...c, text: texts[i] })));
    }
  } catch (err) { logger.warn("Translation skipped: " + err.message); }
  return out;
}

exports.transcode = onTaskDispatched({
  timeoutSeconds: 1800, memory: "8GiB", cpu: 4, concurrency: 1, secrets: [OPENAI_API_KEY],
  retryConfig: { maxAttempts: 2 }, rateLimits: { maxConcurrentDispatches: 3 },
}, async (req) => {
  const vid = req.data.videoId, ref = db.doc(`videos/${vid}`);
  const v = (await ref.get()).data();
  if (!v || !v.processing) return;
  const ffmpeg = require("ffmpeg-static");
  const dir = tmpDir(), src = path.join(dir, "src");
  try {
    await joinParts(`raw/${v.ownerId}/${vid}/`, src);
    const info = await probe(src);
    const short = Math.min(info.w, info.h), wide = info.w >= info.h;
    let heights = LADDER.filter((h) => h <= short);
    if (!heights.length) heights = [144];
    await ref.update({
      durationSec: Math.round(info.duration),
      isShort: !wide && info.duration <= 180,
    });
    if (!v.thumb) {
      const t = path.join(dir, "t.jpg");
      await run(ffmpeg, ["-y", "-ss", String(Math.min(1, info.duration / 2)), "-i", src,
        "-frames:v", "1", "-vf", "scale=640:-2", t]);
      await ref.update({ thumb: await put(t, `videos/${vid}/thumb.jpg`, "image/jpeg") });
    }
    for (const h of heights) { // lowest first so the video becomes playable early
      const out = path.join(dir, `${h}.mp4`);
      await run(ffmpeg, ["-y", "-i", src, "-map", "0:v:0", "-map", "0:a:0?",
        "-vf", wide ? `scale=-2:${h}` : `scale=${h}:-2`,
        "-c:v", "libx264", "-preset", "veryfast", "-crf", "26", "-pix_fmt", "yuv420p",
        "-c:a", "aac", "-b:a", h < 360 ? "64k" : "128k", "-movflags", "+faststart", out],
      { maxBuffer: 64 * 1024 * 1024 });
      await ref.update({ [`renditions.q${h}`]: await put(out, `videos/${vid}/${h}.mp4`, "video/mp4") });
      fs.unlinkSync(out);
    }
    if (info.audio) {
      try {
        const c = await captions(src, dir, vid, ffmpeg);
        if (Object.keys(c).length) await ref.update({ captions: c });
      } catch (err) { logger.error("Captions failed", err); await ref.update({ captionError: true }); }
    }
    await ref.update({ processing: false });
  } catch (err) {
    logger.error("Transcode failed " + vid, err);
    await ref.update({ processing: false, failed: true, notified: true });
  } finally { fs.rmSync(dir, { recursive: true, force: true }); }
});

/* ---------- chat + call notifications ---------- */
exports.onMessage = onDocumentCreated("chats/{chat}/messages/{msg}", async (e) => {
  const m = e.data.data(), ref = db.doc(`chats/${e.params.chat}`);
  const chat = (await ref.get()).data();
  if (!chat) return;
  const preview = m.type === "text" ? m.text : { image: "Photo", video: "Video", voice: "Voice message", file: m.fileName }[m.type];
  await ref.update({ lastText: String(preview || "").slice(0, 120), lastAt: m.createdAt, lastSender: m.sender });
  await push(chat.members.filter((u) => u !== m.sender), {
    kind: "chat", id: e.params.chat,
    title: chat.type === "dm" ? m.senderName : chat.name,
    body: chat.type === "dm" ? String(preview) : `${m.senderName}: ${preview}`,
  });
});
exports.onCallStart = onDocumentCreated("calls/{id}", (e) => {
  const c = e.data.data();
  return push([c.callee], { kind: "call", id: e.params.id, title: c.callerName || "Incoming call", body: c.video ? "Video call" : "Voice call" });
});
exports.onLiveStart = onDocumentCreated("lives/{id}", async (e) => {
  const l = e.data.data();
  const col = l.visibility === "members" ? "members" : "subs";
  const subs = await db.collection(`channels/${l.hostId}/${col}`).get();
  await push(subs.docs.map((d) => d.id), { kind: "live", id: e.params.id, title: `${l.hostName} is live`, body: l.title || "" }, { store: true });
});

/* ---------- Telegram: channel -> app ---------- */
const tg = async (method, body) => {
  const r = await fetch(`https://api.telegram.org/bot${TELEGRAM_BOT_TOKEN.value()}/${method}`,
    body instanceof FormData ? { method: "POST", body }
      : { method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify(body) });
  const j = await r.json();
  if (!j.ok) throw new Error(`Telegram ${method}: ${j.description}`);
  return j.result;
};
async function tgDownload(fileId, out, append = false) {
  const f = await tg("getFile", { file_id: fileId });
  const r = await fetch(`https://api.telegram.org/file/bot${TELEGRAM_BOT_TOKEN.value()}/${f.file_path}`);
  if (!r.ok) throw new Error("Telegram download " + r.status);
  fs.writeFileSync(out, Buffer.from(await r.arrayBuffer()), { flag: append ? "a" : "w" });
}
const youtubeId = (s) => String(s || "").match(/(?:youtu\.be\/|youtube\.com\/(?:watch\?v=|shorts\/|live\/|embed\/))([\w-]{11})/)?.[1];

exports.telegramWebhook = onRequest({
  secrets: [TELEGRAM_BOT_TOKEN, TELEGRAM_WEBHOOK_SECRET], memory: "1GiB", timeoutSeconds: 300,
}, async (req, res) => {
  if (req.get("x-telegram-bot-api-secret-token") !== TELEGRAM_WEBHOOK_SECRET.value()) return void res.sendStatus(403);
  const post = req.body.channel_post;
  const owner = TELEGRAM_OWNER_UID.value();
  if (!post || String(post.chat.id) !== TELEGRAM_CHANNEL_ID.value() || !owner) return void res.sendStatus(200);
  try { await importPost(post, owner); } catch (err) { logger.error("Telegram import", err); }
  res.sendStatus(200);
});

async function importPost(post, owner) {
  const media = post.video || post.animation ||
    (post.document?.mime_type?.startsWith("video/") ? post.document : null);
  const caption = post.caption || post.text || "";
  const channel = (await db.doc(`channels/${owner}`).get()).data() || {};
  let id = `tg_${post.message_id}`;
  const title = (caption.split("\n")[0] || media?.file_name || "Telegram post").slice(0, 100);
  const base = {
    ownerId: owner, channelName: channel.name || post.chat.title, channelPhoto: channel.photo || "",
    title, description: caption, category: "Other", tags: [], visibility: "public", published: true,
    createdAt: Timestamp.fromMillis(post.date * 1000), views: 0, likes: 0, dislikes: 0, commentCount: 0,
    trending: 0, renditions: {}, captions: {}, thumb: "", isShort: false, processing: false,
    searchTerms: searchTerms(title, caption, channel.name),
  };
  const dir = tmpDir();
  try {
    const yt = youtubeId(caption);
    // Split files posted as name.mp4.part1of3, name.mp4.part2of3, ... are joined into one video.
    const part = post.document?.file_name?.match(/^(.*)\.part(\d+)of(\d+)$/);
    if (part) {
      const [, name, n, total] = part;
      if (+total > 100 || +n < 1 || +n > +total) return;
      const ref = db.doc(`telegramParts/${Buffer.from(name).toString("base64url").slice(0, 200)}`);
      await ref.set({ total: +total, parts: { [n]: post.document.file_id } }, { merge: true });
      const all = (await ref.get()).data();
      if (Object.keys(all.parts).length < all.total) return;
      const file = path.join(dir, "join");
      for (let i = 1; i <= all.total; i++) await tgDownload(all.parts[i], file, i > 1);
      await bucket().upload(file, { destination: `raw/${owner}/${id}/part000` });
      await db.doc(`videos/${id}`).create({ ...base, title: name, kind: "file", processing: true });
      await ref.delete();
    } else if (yt) {
      await db.doc(`videos/${id}`).create({ ...base, kind: "youtube", youtubeId: yt, thumb: `https://i.ytimg.com/vi/${yt}/hqdefault.jpg` });
    } else if (media) {
      if (media.file_size <= BOT_DOWNLOAD_LIMIT) {
        const file = path.join(dir, "v");
        await tgDownload(media.file_id, file);
        await bucket().upload(file, { destination: `raw/${owner}/${id}/part000` });
        await db.doc(`videos/${id}`).create({ ...base, kind: "file", processing: true });
      } else { // Bot API cannot download this; show a card that opens the Telegram post.
        const link = post.chat.username ? `https://t.me/${post.chat.username}/${post.message_id}`
          : `https://t.me/c/${String(post.chat.id).replace(/^-100/, "")}/${post.message_id}`;
        const thumb = media.thumbnail || media.thumb;
        if (thumb) {
          const t = path.join(dir, "t.jpg");
          await tgDownload(thumb.file_id, t);
          base.thumb = await put(t, `videos/${id}/thumb.jpg`, "image/jpeg");
        }
        await db.doc(`videos/${id}`).create({ ...base, kind: "telegram", link });
      }
    }
  } finally { fs.rmSync(dir, { recursive: true, force: true }); }
}

/* ---------- Telegram: app -> channel (owner only), auto split above 18 MB ---------- */
exports.postToTelegram = onCall({ secrets: [TELEGRAM_BOT_TOKEN], memory: "4GiB", timeoutSeconds: 1800 }, async (req) => {
  if (!req.auth || req.auth.uid !== TELEGRAM_OWNER_UID.value()) throw new HttpsError("permission-denied", "Only the channel owner can post to Telegram");
  const vid = String(req.data?.videoId || "");
  if (!/^[\w-]{1,128}$/.test(vid)) throw new HttpsError("invalid-argument", "Bad id");
  const v = (await db.doc(`videos/${vid}`).get()).data();
  if (!v || v.ownerId !== req.auth.uid) throw new HttpsError("not-found", "Video not found");
  const chat_id = TELEGRAM_CHANNEL_ID.value(), caption = `${v.title}\n\n${v.description || ""}`.slice(0, 1000);
  if (v.kind === "youtube") {
    await tg("sendMessage", { chat_id, text: `${caption}\nhttps://youtu.be/${v.youtubeId}` });
    return { parts: 1 };
  }
  const dir = tmpDir(), src = path.join(dir, "src");
  try {
    await joinParts(`raw/${v.ownerId}/${vid}/`, src);
    const size = fs.statSync(src).size;
    const total = size > LIMIT ? Math.ceil(size / PART) : 1;
    const fd = fs.openSync(src, "r");
    for (let i = 0; i < total; i++) {
      const buf = Buffer.alloc(total === 1 ? size : Math.min(PART, size - i * PART));
      fs.readSync(fd, buf, 0, buf.length, i * PART);
      const form = new FormData();
      form.append("chat_id", chat_id);
      form.append("caption", total === 1 ? caption : `${v.title} (part ${i + 1}/${total})`);
      const field = total === 1 ? "video" : "document";
      form.append(field, new Blob([buf]), total === 1 ? `${vid}.mp4` : `${vid}.mp4.part${i + 1}of${total}`);
      await tg(total === 1 ? "sendVideo" : "sendDocument", form);
      await db.doc(`videos/${vid}`).update({ telegramProgress: `Sending part ${i + 1}/${total}...` });
    }
    fs.closeSync(fd);
    return { parts: total };
  } finally { fs.rmSync(dir, { recursive: true, force: true }); }
});

/* ---------- schedules ---------- */
exports.publishScheduled = onSchedule("every 5 minutes", async () => {
  const due = await db.collection("videos").where("visibility", "==", "scheduled")
    .where("publishAt", "<=", Timestamp.now()).limit(100).get();
  await Promise.all(due.docs.map((d) => d.ref.update({ visibility: "public", published: true, createdAt: FieldValue.serverTimestamp() })));
});

exports.trending = onSchedule("every 60 minutes", async () => {
  const since = Timestamp.fromMillis(Date.now() - 15 * 86400e3);
  const snap = await db.collection("videos").where("createdAt", ">", since).limit(1000).get();
  const writer = db.bulkWriter();
  snap.docs.forEach((d) => {
    const v = d.data(), age = (Date.now() - v.createdAt.toMillis()) / 3600e3;
    const score = age > 14 * 24 ? 0 : (v.views + 3 * v.likes + 2 * v.commentCount + 1) / Math.pow(age + 2, 1.5);
    writer.update(d.ref, { trending: score });
  });
  await writer.close();
});

exports.cleanup = onSchedule({ schedule: "every 30 minutes", timeoutSeconds: 540 }, async () => {
  const statuses = await db.collection("statuses").where("expiresAt", "<=", Timestamp.now()).limit(300).get();
  for (const d of statuses.docs) {
    if (d.get("path")) await bucket().deleteFiles({ prefix: d.get("path") + "/" });
    await db.recursiveDelete(d.ref);
  }
  const old = Timestamp.fromMillis(Date.now() - 6 * 3600e3);
  for (const col of ["lives", "calls"]) {
    const snap = await db.collection(col).where("createdAt", "<", old).limit(50).get();
    for (const d of snap.docs) {
      const owner = d.get("hostId") || d.get("caller");
      const people = [owner, d.get("callee")].filter(Boolean);
      await Promise.all(people.map((u) => bucket().deleteFiles({ prefix: `segments/${u}/${d.id}/` })));
      await db.recursiveDelete(d.ref);
    }
  }
});
