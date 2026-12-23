// Patria file server (Cloudflare Worker). Files live in your Telegram channel as <=19 MB pieces.
// Firestore only stores the returned URLs. The bot token stays here, never in the app.
// Variables (set as encrypted secrets): BOT_TOKEN, CHAT_ID, SIGNING_SECRET
const PROJECT_ID = "patria-838f0";
const MAX = 19 * 1024 * 1024;
const JWKS = "https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com";
const enc = new TextEncoder();
const b64 = (s) => Uint8Array.from(atob(s.replace(/-/g, "+").replace(/_/g, "/")), (c) => c.charCodeAt(0));
const json = (body, status = 200) => new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });
let keys = null, keysAt = 0;

async function verifyUser(request) {
  const [h, p, s] = (request.headers.get("authorization") || "").replace(/^Bearer /, "").split(".");
  if (!s) return null;
  const head = JSON.parse(new TextDecoder().decode(b64(h)));
  const body = JSON.parse(new TextDecoder().decode(b64(p)));
  const now = Date.now() / 1000;
  if (head.alg !== "RS256" || body.aud !== PROJECT_ID || body.iss !== `https://securetoken.google.com/${PROJECT_ID}`
    || !body.sub || body.exp < now || body.iat > now + 300) return null;
  if (!keys || Date.now() - keysAt > 3600e3) { keys = (await (await fetch(JWKS)).json()).keys; keysAt = Date.now(); }
  const jwk = keys.find((k) => k.kid === head.kid);
  if (!jwk) return null;
  const key = await crypto.subtle.importKey("jwk", jwk, { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["verify"]);
  return (await crypto.subtle.verify("RSASSA-PKCS1-v1_5", key, b64(s), enc.encode(`${h}.${p}`))) ? body.sub : null;
}

export async function sign(secret, text) {
  const key = await crypto.subtle.importKey("raw", enc.encode(secret), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  return [...new Uint8Array(await crypto.subtle.sign("HMAC", key, enc.encode(text)))].map((b) => b.toString(16).padStart(2, "0")).join("");
}

const safeType = (t) => /^(video|audio|image)\/(?!svg)[\w.+-]+$|^text\/vtt$/.test(t) ? t : "application/octet-stream";
const api = (env, method) => `https://api.telegram.org/bot${env.BOT_TOKEN}/${method}`;

async function upload(request, env, url) {
  if (!(await verifyUser(request).catch(() => null))) return json({ error: "Sign in again" }, 401);
  if (Number(request.headers.get("content-length") || 0) > MAX) return json({ error: "Part too large" }, 413);
  const data = await request.arrayBuffer();
  if (!data.byteLength || data.byteLength > MAX) return json({ error: "Bad part size" }, 413);
  const type = safeType(url.searchParams.get("type") || "");
  const form = new FormData();
  form.append("chat_id", env.CHAT_ID);
  form.append("disable_notification", "true");
  form.append("disable_content_type_detection", "true");
  form.append("document", new Blob([data]), `patria-${crypto.randomUUID()}.bin`);
  const j = await (await fetch(api(env, "sendDocument"), { method: "POST", body: form })).json();
  if (!j.ok) return json({ error: j.description, retryAfter: j.parameters?.retry_after }, j.error_code === 429 ? 429 : 502);
  const m = j.result, file = m.document || m.video || m.animation || m.audio || m.voice;
  if (!file) return json({ error: "Telegram did not return a file" }, 502);
  const s = await sign(env.SIGNING_SECRET, `${file.file_id}|${type}`);
  return json({ url: `${url.origin}/f/${file.file_id}?t=${encodeURIComponent(type)}&s=${s}` });
}

async function download(request, env, url) {
  const id = url.pathname.slice(3), type = url.searchParams.get("t") || "";
  if (!/^[\w-]+$/.test(id) || url.searchParams.get("s") !== (await sign(env.SIGNING_SECRET, `${id}|${type}`)))
    return new Response("Forbidden", { status: 403 });
  const info = await (await fetch(api(env, `getFile?file_id=${id}`))).json();
  if (!info.ok) return new Response("Not available", { status: info.error_code === 429 ? 429 : 404 });
  const range = request.headers.get("range");
  const res = await fetch(`https://api.telegram.org/file/bot${env.BOT_TOKEN}/${info.result.file_path}`,
    { headers: range ? { range } : {} });
  if (!res.ok) return new Response("Not available", { status: res.status });
  const headers = new Headers({
    "content-type": safeType(type), "x-content-type-options": "nosniff",
    "accept-ranges": "bytes", "cache-control": "private, max-age=86400",
  });
  for (const h of ["content-length", "content-range"]) if (res.headers.has(h)) headers.set(h, res.headers.get(h));
  return new Response(res.body, { status: res.status, headers });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method === "POST" && url.pathname === "/upload") return upload(request, env, url);
    if (request.method === "GET" && url.pathname.startsWith("/f/")) return download(request, env, url);
    return new Response("Patria file server");
  },
};
