# Patria

Android app (Kotlin + Jetpack Compose) with a Firebase backend.

**Status: this code has not been compiled or run on a device.** The backend loads in Node and the Kotlin
passes a syntax check only. Expect to fix some build errors on the first run.

## 1. Build the APK (GitHub, free)
1. Create a **private** GitHub repository and upload everything in this folder (keep the `.github` folder).
2. Open **Actions → Build Patria APK**. It runs on upload.
3. Green: download `patria-apk`, unzip, install the APK. Red: copy the error from the log and send it to Claude.

## 2. Firebase console (project patria-838f0)
- Upgrade to the **Blaze** plan. Storage and Cloud Functions need it. Set a budget alert: transcoding,
  live streaming and downloads cost money as usage grows.
- Authentication: enable **Email/Password** and **Google**.
- Project settings → your Android app → add SHA-1 (needed for Google sign-in):
  `2F:49:5B:F8:A5:44:59:61:C2:7C:2E:34:3C:80:DE:91:6C:0D:25:FE`
- Create **Firestore** (production mode, location `nam5` or `us-central1`) and **Storage**.
  If your database already exists in another region, change `REGION` in `functions/index.js` and `Core.kt`.
- Google Cloud console: enable **Cloud Translation API** (for Bengali/English captions).

## 3. Deploy the backend (works from a phone browser with Google Cloud Shell, shell.cloud.google.com)
Upload this folder there, then:

    npm i -g firebase-tools
    firebase login --no-localhost
    cd functions && npm install && cd ..
    firebase functions:secrets:set TELEGRAM_BOT_TOKEN        # paste a NEW token from @BotFather (/revoke)
    firebase functions:secrets:set TELEGRAM_WEBHOOK_SECRET   # any long random word, letters and digits
    firebase functions:secrets:set OPENAI_API_KEY            # for captions; type  none  to skip
    firebase deploy

When asked for `TELEGRAM_OWNER_UID`: sign in to the app, open **You → Copy user ID**, paste it.
(Before you have it, enter any word, then set it in `functions/.env` and deploy again.)

If an upload stays on "Processing", check the function logs. A permission error from `onUpload` means the
functions service account needs the **Cloud Tasks Enqueuer** and **Cloud Run Invoker** roles.

## 4. Connect Telegram
Add your bot as **admin** of channel `-1006008341351`, then run (with your two values):

    curl "https://api.telegram.org/bot<TOKEN>/setWebhook" \
      -d url=https://us-central1-patria-838f0.cloudfunctions.net/telegramWebhook \
      -d secret_token=<WEBHOOK_SECRET> -d 'allowed_updates=["channel_post"]'

## Limits to know
- **Telegram:** a bot can download at most 20 MB. A larger video you post by hand in Telegram appears in the
  feed as a card that opens Telegram. To get it playable in Patria, upload it in the app (and switch on
  "Also post to my Telegram channel"), or post it as files named `video.mp4.part1of3`, `...part2of3`, each under 20 MB.
  Inside Telegram, split parts show as separate files; inside Patria they are one video.
- **Transcoding** has a 30 minute limit per video. Very long or 4K uploads may fail.
- **Live and calls** run about 6 seconds behind, by design. On calls, use earphones.
- **Members** are added by the channel owner by @handle. There is no payment system.
- **Status** is visible to all signed-in users, not only contacts.
- Uploads need the app to stay open. There is no background upload service yet.
- **Wide screens** get a multi-column feed. There is no separate PC or web version.
- **APK size** is unmeasured; the 5–10 MB target is checked by the `ls -lh` step in the build log.
- `app/patria-test.jks` is a test key with a public password. Make a private key before publishing.
- Google Play does not accept package names beginning `com.android`. For Play, register a new package name in Firebase.
