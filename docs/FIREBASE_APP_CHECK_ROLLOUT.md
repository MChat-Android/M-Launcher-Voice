# Firebase App Check rollout for M Asisten

Project: `m-messenger-9d903`  
Android package: `com.m.launchervoice`  
Provider: Play Integrity

## What this code change does

- Adds the Firebase App Check Play Integrity SDK.
- Installs the Play Integrity provider in the Application class before app Activities/services use Firebase.
- Starts in token-observation mode. This code change does **not** enable Firebase enforcement by itself.

## Required Firebase / Google Play Console setup

1. Confirm the Android app `com.m.launchervoice` exists in Firebase project `m-messenger-9d903`.
2. In Google Play Console, register/add the app if required, open **Release > App integrity > Play Integrity API**, and link the Cloud project for `m-messenger-9d903`. This step requires a project owner.
3. In Firebase Console open **Security > App Check > Apps**, register the Android app with Play Integrity and enter the SHA-256 fingerprint of the certificate used to sign the distributed APK. Use the release signing certificate, not a debug certificate.
4. Because M Asisten is distributed outside Google Play, configure Play Integrity advanced settings for outside-Play distribution: do not require `PLAY_RECOGNIZED` and do not require `LICENSED`; require at least **Device integrity**. Do not use the default Play-recognized requirement for this distribution channel.
5. Build and distribute this SDK-enabled APK. Open the app and exercise sign-in, membership, Firestore reads/writes, and notifications. In App Check metrics, confirm legitimate app requests receive valid tokens.
6. Only after metrics show legitimate users are passing, enable enforcement for the Firebase products M Asisten actually uses (at minimum Cloud Firestore; review Authentication and Cloud Messaging separately if they are listed). Monitor errors after enforcement.

## Exact advanced settings for the current distribution channel

M Asisten is currently distributed as a direct APK download outside Google Play. For this distribution channel, Firebase's recommended Play Integrity settings are:

- **PLAY_RECOGNIZED:** Not required
- **LICENSED:** Not required
- **Minimum device integrity:** Device integrity

Important: if the Firebase Console currently has **PLAY_RECOGNIZED** or **LICENSED** set to Required, direct-installed APK users may be rejected. Change these settings only after confirming that the app is distributed exclusively outside Google Play. If distribution later includes Google Play, reassess the settings using Firebase's current distribution-channel table.

The settings above affect Play Integrity attestation eligibility; they do not turn App Check enforcement on. Keep each Firebase product in Monitoring until valid-token metrics confirm that real users and the currently distributed app version are passing.

Official guidance: https://firebase.google.com/docs/app-check/android/play-integrity-provider

## Safety / rollback

- Do not enable enforcement before the SDK-enabled APK is distributed and validated.
- If legitimate users are rejected, turn enforcement back to Monitoring in Firebase Console while investigating.
- Never add an App Check debug token to the production APK or commit it to the repository.
- This rollout does not change Firebase Auth, VIP entitlements, Firestore rules, signing keys, or payment flows.
