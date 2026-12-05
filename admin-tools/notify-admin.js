#!/usr/bin/env node
"use strict";

// Scheduled GitHub Actions poller for trusted admin push notifications.
// Firebase credentials are read only from the repository secret.
const crypto = require("node:crypto");
const { initializeApp, cert } = require("firebase-admin/app");
const { getFirestore, Timestamp, FieldValue } = require("firebase-admin/firestore");
const { getAuth } = require("firebase-admin/auth");
const { getMessaging } = require("firebase-admin/messaging");

const PRIMARY_ADMIN_EMAIL = "m.suara.pintar@gmail.com";
const LEASE_MS = 10 * 60 * 1000;

function init() {
  const raw = process.env.FIREBASE_SERVICE_ACCOUNT_JSON;
  if (!raw) throw new Error("Missing GitHub Secret FIREBASE_SERVICE_ACCOUNT_JSON.");
  initializeApp({ credential: cert(JSON.parse(raw)) });
}

const db = () => getFirestore();
const messaging = () => getMessaging();

function shortHash(value) {
  return crypto.createHash("sha256").update(String(value)).digest("hex").slice(0, 32);
}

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
    const devices = typeof token === "string" && token.length >= 20
      ? [{ id: primaryAdmin.uid, token }]
      : [];

    if (!devices.length) {
      throw new Error("No registered admin device. Sign in using the admin account and allow notifications.");
    }

    const sentTo = new Set(claim.sentTo);
    for (const device of devices) {
      if (sentTo.has(device.id)) continue;
      try {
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

    if (!sentTo.size) throw new Error("FCM could not deliver to any registered admin device.");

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

async function readAdminSnapshot() {
  const [pendingSnapshot, memberSnapshot, verifiedSnapshot] = await Promise.all([
    db().collection("vip_payment_requests")
      .where("status", "==", "PENDING_REVIEW").get(),
    db().collection("vip_members").get(),
    db().collection("vip_payment_requests")
      .where("status", "==", "VERIFIED").get()
  ]);

  const pendingIds = pendingSnapshot.docs.map(doc => doc.id).sort();
  const now = Date.now();
  const members = memberSnapshot.docs;
  const activeMembers = members.filter(doc => {
    const expiresAt = doc.get("expiresAt")?.toMillis?.() || 0;
    return doc.get("membershipStatus") === "ACTIVE" &&
      doc.get("testMode") !== true &&
      (expiresAt === 0 || expiresAt > now);
  });

  const verifiedOwners = new Map();
  const verifiedRequestIdsByUid = new Map();
  const verifiedEmailsByUid = new Map();
  for (const doc of verifiedSnapshot.docs) {
    const uid = String(doc.get("uid") || "");
    if (!uid) continue;
    verifiedOwners.set(doc.id, uid);
    if (!verifiedRequestIdsByUid.has(uid)) verifiedRequestIdsByUid.set(uid, []);
    verifiedRequestIdsByUid.get(uid).push(doc.id);
    const email = String(doc.get("email") || "");
    if (email) verifiedEmailsByUid.set(uid, email);
  }

  const matchedVerifiedUids = new Set();
  for (const member of activeMembers) {
    const requestId = String(member.get("verifiedPaymentRequestId") || "");
    if (requestId && verifiedOwners.get(requestId) === member.id) {
      matchedVerifiedUids.add(member.id);
    }
  }

  const memberByUid = new Map(members.map(member => [member.id, member]));
  const activeMismatchNames = activeMembers
    .filter(member => !matchedVerifiedUids.has(member.id))
    .map(member => String(member.get("email") || member.id));

  const verifiedMismatchNames = [];
  for (const [uid, requestIds] of verifiedRequestIdsByUid.entries()) {
    const member = memberByUid.get(uid);
    const linkedRequestId = String(member?.get("verifiedPaymentRequestId") || "");
    const isMismatch = !member ||
      !activeMembers.some(active => active.id === uid) ||
      !requestIds.includes(linkedRequestId);
    if (isMismatch) {
      verifiedMismatchNames.push(
        String(member?.get("email") || verifiedEmailsByUid.get(uid) || uid)
      );
    }
  }

  const mismatchNames = Array.from(new Set([
    ...activeMismatchNames,
    ...verifiedMismatchNames
  ])).sort();

  // Keep the established admin rule: two manually activated admin accounts
  // are excluded from the required count of payment-verified VIP members.
  const expectedVerifiedCount = activeMembers.length - 2;
  const status = expectedVerifiedCount >= 0 &&
    matchedVerifiedUids.size === expectedVerifiedCount ? "AMAN" : "BAHAYA";

  const fingerprintPayload = JSON.stringify({
    status,
    activeCount: activeMembers.length,
    matchedVerifiedCount: matchedVerifiedUids.size,
    expectedVerifiedCount,
    mismatchNames
  });

  return {
    pendingCount: pendingIds.length,
    pendingIds,
    status,
    activeCount: activeMembers.length,
    matchedVerifiedCount: matchedVerifiedUids.size,
    expectedVerifiedCount,
    mismatchNames,
    integrityFingerprint: shortHash(fingerprintPayload)
  };
}

async function main() {
  init();
  const stateRef = db().collection("admin_notification_state").doc("poll_cursor");
  const state = await stateRef.get();
  const snapshot = await readAdminSnapshot();
  const cutoff = Timestamp.now();

  if (!state.exists || !state.get("lastCheckedAt")) {
    await stateRef.set({
      lastCheckedAt: cutoff,
      pendingCount: snapshot.pendingCount,
      pendingIds: snapshot.pendingIds,
      integrityFingerprint: snapshot.integrityFingerprint
    }, { merge: true });
    console.log("Notification baseline initialized. No historical events were sent.");
    return;
  }

  const cursor = state.get("lastCheckedAt");

  // New account registrations.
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

  // VIP activation is written by the trusted admin payment tool.
  const members = await db().collection("vip_members")
    .where("updatedAt", ">", cursor)
    .where("updatedAt", "<=", cutoff)
    .get();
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

  // Only an increase in the pending count produces an alert.
  // Decreases are recorded silently and never generate a notification.
  const previousPendingCount = Number(state.get("pendingCount"));
  const previousPendingIds = new Set(state.get("pendingIds") || []);
  if (Number.isFinite(previousPendingCount) &&
      snapshot.pendingCount > previousPendingCount) {
    const addedIds = snapshot.pendingIds.filter(id => !previousPendingIds.has(id));
    const addedCount = snapshot.pendingCount - previousPendingCount;
    const eventKey = shortHash(cursor.toMillis() + "|" + addedIds.slice().sort().join("|") +
      "|" + previousPendingCount + "|" + snapshot.pendingCount);
    const noun = addedCount === 1 ? "transaksi" : "transaksi";
    await sendOnce(
      "pending_increase_" + eventKey,
      "VIP_PAYMENT_PENDING",
      "Transaksi baru menunggu",
      "Halo Tuan, ada " + addedCount + " " + noun +
        " masuk yang masih menunggu untuk diproses. Total saat ini " +
        snapshot.pendingCount + " transaksi.",
      addedIds.join(",")
    );
  }

  // Notify only when the integrity snapshot changes into/remains in danger.
  // A transition to AMAN is stored silently and never produces an alert.
  const previousIntegrityFingerprint = state.get("integrityFingerprint");
  if (previousIntegrityFingerprint &&
      previousIntegrityFingerprint !== snapshot.integrityFingerprint &&
      snapshot.status === "BAHAYA") {
    const detail = snapshot.mismatchNames.slice(0, 5).join(", ") ||
      "jumlah VIP aktif dan pembayaran terverifikasi tidak sesuai";
    const extra = snapshot.mismatchNames.length > 5 ? " dan akun lainnya" : "";
    const eventKey = shortHash(cursor.toMillis() + "|" + snapshot.integrityFingerprint);
    await sendOnce(
      "system_danger_" + eventKey,
      "ADMIN_SYSTEM_DANGER",
      "PERINGATAN STATUS SISTEM",
      "Halo Tuan, ada ketidaksesuaian data VIP: " + detail + extra +
        ". Silakan buka menu Admin dan periksa akun yang ditandai merah.",
      detail
    );
  }

  // Advance the cursor and the comparison baselines only after all alerts
  // have been accepted by FCM. A failed delivery is retried next schedule.
  await stateRef.set({
    lastCheckedAt: cutoff,
    pendingCount: snapshot.pendingCount,
    pendingIds: snapshot.pendingIds,
    integrityFingerprint: snapshot.integrityFingerprint
  }, { merge: true });

  console.log(
    "Polling complete. Pending:", snapshot.pendingCount,
    "Integrity:", snapshot.status,
    "Active VIP:", snapshot.activeCount,
    "Verified VIP:", snapshot.matchedVerifiedCount
  );
}

main().catch(error => {
  console.error("Admin notification polling failed:", error.message);
  process.exit(1);
});
