#!/usr/bin/env node
"use strict";

// Scheduled GitHub Actions poller. The service-account credential is read
// only from the repository secret and is never written to the workspace.
const { initializeApp, cert } = require("firebase-admin/app");
const { getFirestore, Timestamp, FieldValue } = require("firebase-admin/firestore");
const { getAuth } = require("firebase-admin/auth");

const PRIMARY_ADMIN_EMAIL = "m.suara.pintar@gmail.com";
const { getMessaging } = require("firebase-admin/messaging");

function init() {
  const raw = process.env.FIREBASE_SERVICE_ACCOUNT_JSON;
  if (!raw) throw new Error("Missing GitHub Secret FIREBASE_SERVICE_ACCOUNT_JSON.");
  const serviceAccount = JSON.parse(raw);
  initializeApp({ credential: cert(serviceAccount) });
}
const db = () => getFirestore();
const messaging = () => getMessaging();

const LEASE_MS = 10 * 60 * 1000;

async function claimEvent(eventRef, type, title, body, sourceId) {
  return db().runTransaction(async tx => {
    const snap = await tx.get(eventRef);
    const now = Timestamp.now();

    if (snap.exists && snap.get("status") === "SENT") {
      return { claimed: false, sentTo: [] };
    }

    if (snap.exists) {
      const leaseUntil = snap.get("leaseUntil");
      if (leaseUntil && leaseUntil.toMillis() > now.toMillis()) {
        return { claimed: false, sentTo: [] };
      }
      tx.update(eventRef, {
        status: "PROCESSING",
        leaseUntil: Timestamp.fromMillis(now.toMillis() + LEASE_MS),
        attempts: FieldValue.increment(1),
        updatedAt: now,
        lastError: FieldValue.delete()
      });
      return { claimed: true, sentTo: snap.get("sentTo") || [] };
    }

    tx.create(eventRef, {
      type,
      title,
      body,
      sourceId: String(sourceId || ""),
      status: "PROCESSING",
      sentTo: [],
      attempts: 1,
      leaseUntil: Timestamp.fromMillis(now.toMillis() + LEASE_MS),
      createdAt: now,
      updatedAt: now
    });
    return { claimed: true, sentTo: [] };
  });
}

async function sendOnce(eventId, type, title, body, sourceId) {
  const eventRef = db().collection("admin_notification_events").doc(eventId);
  const claim = await claimEvent(eventRef, type, title, body, sourceId);
  if (!claim.claimed) return false;

  try {
    const primaryAdmin = await getAuth().getUserByEmail(PRIMARY_ADMIN_EMAIL);
    const primaryDevice = await db().collection("admin_devices").doc(primaryAdmin.uid).get();
    const token = primaryDevice.exists ? primaryDevice.get("token") : null;
    const tokens = typeof token === "string" && token.length >= 20
      ? [{ id: primaryAdmin.uid, token }]
      : [];

    if (!tokens.length) {
      throw new Error("No registered admin device. Sign in using the admin account and allow notifications.");
    }

    const sentTo = new Set(claim.sentTo);
    for (const device of tokens) {
      if (sentTo.has(device.id)) continue;

      try {
        // Data-only message: Android must run the app service, which re-checks
        // the current Firebase admin claim before showing anything on screen.
        await messaging().send({
          token: device.token,
          data: {
            eventId,
            type,
            sourceId: String(sourceId || ""),
            title,
            body
          },
          android: {
            priority: "high",
            ttl: 60 * 60 * 1000
          }
        });

        sentTo.add(device.id);
        await eventRef.update({
          sentTo: FieldValue.arrayUnion(device.id),
          updatedAt: Timestamp.now(),
          leaseUntil: Timestamp.fromMillis(Date.now() + LEASE_MS)
        });
      } catch (error) {
        if (error.code === "messaging/registration-token-not-registered" ||
            error.code === "messaging/invalid-registration-token") {
          await db().collection("admin_devices").doc(device.id).delete();
          continue;
        }
        throw error;
      }
    }

    if (!sentTo.size) {
      throw new Error("FCM could not deliver to any registered admin device.");
    }

    const now = FieldValue.serverTimestamp();
    const batch = db().batch();
    batch.set(eventRef, {
      status: "SENT",
      sentTo: Array.from(sentTo),
      leaseUntil: FieldValue.delete(),
      updatedAt: now,
      sentAt: now
    }, { merge: true });
    batch.set(db().collection("admin_notifications").doc(eventId), {
      type,
      title,
      body,
      sourceId: String(sourceId || ""),
      createdAt: now,
      read: false
    }, { merge: true });
    await batch.commit();

    console.log("Sent:", type, "->", sentTo.size, "admin device(s)");
    return true;
  } catch (error) {
    await eventRef.set({
      status: "RETRY",
      leaseUntil: Timestamp.fromMillis(0),
      updatedAt: Timestamp.now(),
      lastError: String(error.message || error).slice(0, 500)
    }, { merge: true });
    throw error;
  }
}

async function main() {
  init();
  const stateRef = db().collection("admin_notification_state").doc("poll_cursor");
  const state = await stateRef.get();
  if (!state.exists || !state.get("lastCheckedAt")) {
    await stateRef.set({ lastCheckedAt: Timestamp.now() });
    console.log("Notification baseline initialized. No historical events were sent.");
    return;
  }

  const cursor = state.get("lastCheckedAt");
  const cutoff = Timestamp.now();
  const queryWindow = ref => ref
    .where("updatedAt", ">", cursor)
    .where("updatedAt", "<=", cutoff);

  // Account profiles are created on the first successful M Asisten sign-in.
  const users = await db().collection("vip_members")
    .where("lastLoginAt", ">", cursor)
    .where("lastLoginAt", "<=", cutoff)
    .get();
  for (const doc of users.docs) {
    await sendOnce(
      "signup_" + doc.id,
      "NEW_USER",
      "Pengguna baru M Asisten",
      "Akun baru telah berhasil mendaftar.",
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

  // Advance only after every discovered event has been processed successfully.
  await stateRef.set({ lastCheckedAt: cutoff }, { merge: true });
  console.log("Polling complete.");
}

main().catch(error => {
  console.error("Admin notification polling failed:", error.message);
  process.exit(1);
});
