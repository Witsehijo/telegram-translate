## TransGram — Telegram for Android with two-way translation

Unofficial fork (shown on the phone as "Telegram Unofficial") of [Telegram for Android](https://github.com/DrKLO/Telegram) (GPL v2+), for personal use.

**What it adds**
- **Their messages:** Telegram's built-in chat translation (translate bar at the top of a chat, *Translate* in the message menu, translate-to language picker) works **without Premium**. Translation runs on the phone via Google Translate, or DeepL if you add your own key.
- **Your messages:** chat menu (⋮) → *Translate my messages…* → pick a language. From then on, whatever you type in that chat is translated before it is sent. The input field shows `Message → Spanish` so you know it's on. If the text already is in that language it's sent unchanged; if translation fails, nothing is sent.
- **DeepL (optional):** same menu → *Use DeepL…*, paste a key (free keys end in `:fx`). Google is used as fallback.
- **Translator order:** Settings → *TransGram* → *Translator order & fallbacks*. Move translators up and down with ▲ ▼ and switch them on or off; they're tried from the top down, so when one fails or refuses the next one takes over. *Main translator* is a quick way to put one at the top.
- **AI translator (free):** Settings → *TransGram* → *AI translator*. Pick Gemini, Groq or OpenRouter (free keys, no card), paste the key, pick a model (or load the service's full list). It sees the last messages of the open chat as context and translates like a native texts (casual style; "match the original" and "polite" also available). Emoji-only and "ok/lol" messages aren't sent to any translator. Free plans may use what you send to train their models.
- **Which translator was used:** each translated message shows the translator's name next to its time (e.g. `DeepL, 14:02`), for their messages translated on screen and for your own translated messages. Turn it off in Settings → *TransGram*.

**Personalization:** Settings → *TransGram*: colours for your bubbles, their bubbles, accent and links (on top of any theme), bubble roundness, compact mode, big emoji, system bold font, seconds in message times, hide stories / Premium rows / your phone number, plus shortcuts to backgrounds, themes and night mode. All app icons are unlocked.

**Voice messages:** while recording, the live text of what you say is also shown in Russian (change or turn off in Settings → TransGram).

**Captions** on photos, videos and files are translated too (if that fails, the caption is sent as typed so you don't lose the media).

**Limits:** message edits aren't translated; formatting (bold, links) in outgoing messages is dropped when translated. Push notifications use Telegram's dummy Firebase project, so turn on *Settings → Notifications → Keep-Alive Service* if notifications arrive late.

**Building:** add repository secrets `TG_API_ID` and `TG_API_HASH` (from https://my.telegram.org) and push to `main`. GitHub Actions builds an arm64 APK and publishes it as the `latest` release. The changes are in `org/telegram/messenger/WitseTranslate.java` plus small `// witse` patches.

**New Telegram versions:** `.github/scripts/merge-telegram.sh` merges the newest Telegram source into the current branch (`.github/telegram-upstream` says which one it is based on). Start the *Stress test TransGram* and *Build TransGram APK* workflows together: the release is published only if the stress test of the same commit passed.

The signing key is Telegram's public dummy key: fine for sideloading, replace it before sharing the APK.

---

## Telegram messenger for Android

[Telegram](https://telegram.org) is a messaging app with a focus on speed and security. It’s superfast, simple and free.
This repo contains the official source code for [Telegram App for Android](https://play.google.com/store/apps/details?id=org.telegram.messenger).

## Creating your Telegram Application

We welcome all developers to use our API and source code to create applications on our platform.
There are several things we require from **all developers** for the moment.

1. [**Obtain your own api_id**](https://core.telegram.org/api/obtaining_api_id) for your application.
2. Please **do not** use the name Telegram for your app — or make sure your users understand that it is unofficial.
3. Kindly **do not** use our standard logo (white paper plane in a blue circle) as your app's logo.
3. Please study our [**security guidelines**](https://core.telegram.org/mtproto/security_guidelines) and take good care of your users' data and privacy.
4. Please remember to publish **your** code too in order to comply with the licences.

### API, Protocol documentation

Telegram API manuals: https://core.telegram.org/api

MTproto protocol manuals: https://core.telegram.org/mtproto

### Compilation Guide

**Note**: In order to support [reproducible builds](https://core.telegram.org/reproducible-builds), this repo contains dummy release.keystore,  google-services.json and filled variables inside BuildVars.java. Before publishing your own APKs please make sure to replace all these files with your own.

You will require Android Studio 2025.1.4, Android NDK 27.2.12479018 and Android SDK 36.

1. Clone the Telegram source code with its submodules:
   ```bash
   git clone --recursive --shallow-submodules https://github.com/DrKLO/Telegram.git Telegram
   ```
   In case you forgot the `--recursive` flag, change to the `Telegram` directory and run:
   ```bash
   git submodule init && git submodule update --init --recursive --depth=1
   ```
2. Copy your release.keystore into TMessagesProj/config
3. Fill out RELEASE_KEY_PASSWORD, RELEASE_KEY_ALIAS, RELEASE_STORE_PASSWORD in gradle.properties to access your  release.keystore
4.  Go to https://console.firebase.google.com/, create two android apps with application IDs org.telegram.messenger and org.telegram.messenger.beta, turn on firebase messaging and download google-services.json, which should be copied to the same folder as TMessagesProj.
5. Open the project in the Studio (note that it should be opened, NOT imported).
6. Fill out values in TMessagesProj/src/main/java/org/telegram/messenger/BuildVars.java – there’s a link for each of the variables showing where and which data to obtain.
7. You are ready to compile Telegram.

### Localization

We moved all translations to https://translations.telegram.org/en/android/. Please use it.
