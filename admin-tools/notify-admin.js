#!/usr/bin/env node
"use strict";

// Scheduled GitHub Actions poller. Uses a dedicated Firebase service account
// stored only in the FIREBASE_SERVICE_ACCOUNT_JSON GitHub Actions secret.
const admin = require("firebase-admin");

function init() {
  const raw = process.env.FIREBASE_SERVICE_ACCOUNT_JSON;
  if (!raw) throw new Error("Missing GitHub Secret FIREBASE_SERVICE_ACCOUNT_JSON.");
  const serviceAccount = JSON.parse(raw);
  admin.initializeApp({ credential: admin.credential.cert(serviceAccount) });
}
const db = () => admin.firestore();
const messaging = () => admin.messaging();

async function sendOnce(eventId, type, title, body, sourceId) {
  const eventRef = db().collection("admin_notification_events").doc(eventId);
  const prior = await eventRef.get();
  if (prior.exists) return false;

  const devices = await db().collection("admin_devices").get();
  const tokens = devices.docs
    .map(doc => ({ id: doc.id, token: doc.get("token") }))
    .filter(item => typeof item.token === "string" && item.token.length >= 20);
  if (!tokens.length) {
    throw new Error("No registered admin device. Sign in to M Asisten with the admin account and allow notifications.");
  }

  const sentTo = [];
  for (const device of tokens) {
    try {
      await messaging().send({
        token: device.token,
        notification: { title, body },
        data: { type, sourceId: String(sourceId || ""), title, body },
        android: { priority: "high", notification: { channelId: "m_asisten_updates", sound: "default" } }
      });
      sentTo.push(device.id);
    } catch (error) {
      if (error.code === "messaging/registration-token-not-registered" ||
          error.code === "messaging/invalid-registration-token") {
        await db().collection("admin_devices").doc(device.id).delete();
      } else {
        throw error;
      }
    }
  }
  if (!sentTo.length) {
    throw new Error("FCM could not deliver to any registered admin device.");
  }

  const now = admin.firestore.FieldValue.serverTimestamp();
  await eventRef.create({ type, sourceId: String(sourceId || ""), sentTo, createdAt: now });
  await db().collection("admin_notifications").doc(eventId).set({
    type, title, body, sourceId: String(sourceId || ""), createdAt: now, read: false
  });
  console.log("Sent:", type, "->", sentTo.length, "admin device(s)");
  return true;
}

async function main() {
  init();
  const stateRef = db().collection("admin_notification_state").doc("poll_cursor");
  const state = await stateRef.get();
  if (!state.exists || !state.get("lastCheckedAt")) {
    await stateRef.set({ lastCheckedAt: admin.firestore.Timestamp.now() });
    console.log("Notification baseline initialized. No historical events were sent.");
    return;
  }

  const cursor = state.get("lastCheckedAt");
  const cutoff = admin.firestore.Timestamp.now();
  const queryWindow = ref => ref.where("updatedAt", ">", cursor).where("updatedAt", "<=", cutoff);

  // New account profiles are created on the first successful M Asisten sign-in.
  const users = await db().collection("vip_members")
    .where("lastLoginAt", ">", cursor)
    .where("lastLoginAt", "<=", cutoff)
    .get();
  for (const doc of users.docs) {
    await sendOnce(
      "signup_" + doc.id,
      "NEW_USER",
      "Pengguna baru M Asisten",
      "Akun baru telah berhasil mendaftar: " + (doc.get("email") || "email tidak tersedia"),
      doc.id
    );
  }

  // New payment requests waiting for manual review.
  const payments = await db().collection("vip_payment_requests")
    .where("createdAt", ">", cursor)
    .where("createdAt", "<=", cutoff)
    .get();
  for (const doc of payments.docs) {
    if (doc.get("status") !== "PENDING_REVIEW") continue;
    await sendOnce(
      "payment_" + doc.id,
      "VIP_PAYMENT_PENDING",
      "Permintaan pembayaran VIP baru",
      "Ada pembayaran VIP yang menunggu pemeriksaan admin.",
      doc.id
    );
  }

  // VIP activation is written by the trusted admin payment tool.
  const members = await queryWindow(db().collection("vip_members")).get();
  for (const doc of members.docs) {
    const requestId = doc.get("verifiedPaymentRequestId");
    if (doc.get("membershipStatus") === "ACTIVE" && requestId) {
      await sendOnce(
        "vip_activated_" + requestId,
        "VIP_ACTIVATED",
        "VIP berhasil diaktifkan",
        "Keanggotaan VIP pengguna telah berhasil diaktifkan.",
        requestId
      );
    }
  }

  await stateRef.set({ lastCheckedAt: cutoff }, { merge: true });
  console.log("Polling complete.");
}

main().catch(error => {
  console.error("Admin notification polling failed:", error.message);
  process.exit(1);
});
