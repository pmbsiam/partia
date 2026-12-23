# Patria

Android app (Kotlin + Jetpack Compose) with a Firebase backend.

**Status: this code has not been compiled or run on a device.** The backend loads in Node and the Kotlin
passes a syntax check only. Expect to fix some build errors on the first run.

## 1. Build the APK (GitHub, free)
1. Create a **private** GitHub repository and upload everything in this folder (keep the `.github` folder).
2. Open **Actions → Build Patria APK**. It runs on upload.
3. Green: download `patria-apk`, unzip, install the APK. Red: copy the error from the log and send it to Claude.

## Where things are stored
- **Firestore:** only the index (titles, owners, links, messages).
- **Telegram channel:** videos, thumbnails, photos, voice notes and files, in 15 MB pieces.
  The pieces show up in the channel. Do not delete them, or those files stop playing.
- **Firebase Storage:** only live/call segments (2 seconds each; too frequent for Telegram).

## 2. File server (Cloudflare Worker, free plan, works from a phone browser)
1. dash.cloudflare.com → Workers & Pages → Create → Worker. Deploy, then **Edit code**, paste all of `worker/worker.js`, Deploy.
2. Worker → Settings → Variables and Secrets. Add three **secrets**:
   - `BOT_TOKEN`: a new token from @BotFather (`/revoke`)
   - `CHAT_ID`: `-1006008341351`
   - `SIGNING_SECRET`: any long random text
3. Add your bot as **admin** of that channel.

## 3. Firebase (project patria-838f0, free Spark plan is enough for this step)
- Authentication: enable **Email/Password** and **Google**.
- Project settings → your Android app → add SHA-1. **Google sign-in fails without this:**
  `2F:49:5B:F8:A5:44:59:61:C2:7C:2E:34:3C:80:DE:91:6C:0D:25:FE`
- Create **Firestore** (production mode, `nam5` or `us-central1`).
- Firestore → Rules: paste `firestore.rules` and Publish.
- Firestore → Indexes: deploy with the command below, or open the link in each "index required" error.
- Add document: collection `config`, document `app`, string field `fileServer` = your Worker address
  (`https://NAME.ACCOUNT.workers.dev`).

In shell.cloud.google.com, inside this folder:

    npm i -g firebase-tools
    firebase login --no-localhost
    firebase deploy --only firestore

**With this much:** sign-in, upload, playback, feed, search, chat, groups, channels and status should work.

## 4. Optional extras (need the paid Blaze plan)
Like/subscriber/view/comment counts, push notifications, 144p–1080p versions, captions, scheduled publishing,
auto import of Telegram posts, and live/calls run on Cloud Functions or Firebase Storage.

    cd functions && npm install && cd ..
    firebase functions:secrets:set TELEGRAM_BOT_TOKEN
    firebase functions:secrets:set FILE_SIGNING_SECRET       # same text as the Worker's SIGNING_SECRET
    firebase functions:secrets:set TELEGRAM_WEBHOOK_SECRET   # any long random word
    firebase functions:secrets:set OPENAI_API_KEY            # captions; type  none  to skip
    firebase deploy

Answer the prompts: `FILE_SERVER_URL` = your Worker address, `TELEGRAM_OWNER_UID` = app → You → Copy user ID.
In Google Cloud console enable **Cloud Translation API** for Bengali/English captions.
Then connect Telegram posts:

    curl "https://api.telegram.org/bot<TOKEN>/setWebhook" \
      -d url=https://us-central1-patria-838f0.cloudfunctions.net/telegramWebhook \
      -d secret_token=<WEBHOOK_SECRET> -d 'allowed_updates=["channel_post"]'

## Limits to know
- **Telegram:** a bot can read at most 20 MB per file, hence the pieces. A bigger video posted by hand in Telegram
  appears as a card that opens Telegram. Telegram also slows fast uploads, so very large files take a while.
  Telegram is not a guaranteed storage service: keep your own copy of important videos.
- Deleting a video or status removes the index entry, not the pieces in Telegram.
- **Transcoding** has a 30 minute limit per video. Very long or 4K uploads may fail.
- **Live and calls** run about 6 seconds behind, by design. On calls, use earphones.
- **Members** are added by the channel owner by @handle. There is no payment system.
- **Status** is visible to all signed-in users, not only contacts.
- Uploads need the app to stay open. There is no background upload service yet.
- **Wide screens** get a multi-column feed. There is no separate PC or web version.
- **APK size** is unmeasured; the 5–10 MB target is checked by the `ls -lh` step in the build log.
- `app/patria-test.jks` is a test key with a public password. Make a private key before publishing.
- Google Play does not accept package names beginning `com.android`. For Play, register a new package name in Firebase.
