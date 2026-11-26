# SMS Webhook Relay Implementation Plan

> **For agentic workers:** Implement task-by-task. Steps use checkbox syntax for tracking.

**Goal:** Build a Kotlin Android test app that listens for SMS, matches keywords/OTP, shows notification + log, and POSTs to a configurable Feishu-compatible webhook, including dual-SIM info.

**Architecture:** Single-module app. `SmsReceiver` parses incoming SMS and SIM subscription; `SmsMatcher` decides hits; `WebhookClient` POSTs Feishu text JSON; `Prefs` stores settings; `MainActivity` configures UI and shows event log via a simple in-memory + SharedPreferences ring buffer / broadcast.

**Tech Stack:** Kotlin, Android SDK 26–34, ViewBinding + XML, SharedPreferences, HttpURLConnection, BroadcastReceiver.

---

## File map

- `app/src/main/AndroidManifest.xml` — permissions + receiver
- `app/src/main/java/com/handleapp/smsrelay/MainActivity.kt`
- `.../SmsReceiver.kt`
- `.../SmsMatcher.kt`
- `.../WebhookClient.kt`
- `.../SimInfoHelper.kt`
- `.../Prefs.kt`
- `.../EventStore.kt`
- `.../NotifyHelper.kt`
- `app/src/main/res/layout/activity_main.xml`
- `README.md` — install & test steps

### Task 1: Gradle scaffold
- [x] Create project Gradle files and empty app module

### Task 2: Core logic
- [x] Prefs, matcher, SIM helper, webhook, event store, notify

### Task 3: Receiver + UI
- [x] Manifest, SmsReceiver, MainActivity, layout

### Task 4: README + build
- [x] Document dual-SIM test; assembleDebug if possible
