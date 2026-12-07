#!/usr/bin/env node
"use strict";

// Trusted scheduled worker. Never expose the service-account credential to the APK.
const crypto = require("node:crypto");
const { initializeApp, cert } = require("firebase-admin/app");
const { getAuth } = require("firebase-admin/auth");
const { getFirestore, FieldValue, Timestamp } = require("firebase-admin/firestore");

const PRIMARY_ADMIN_EMAIL = "m.suara.pintar@gmail.com";
const LEASE_MS = 10 * 60 * 1000;
const MAX_PER_RUN = 10;

function initialize() {
  const raw = process.env.FIREBASE_SERVICE_ACCOUNT_JSON;
  if (!raw) throw new Error("Missing FIREBASE_SERVICE_ACCOUNT_JSON.");
  initializeApp({ credential: cert(JSON.parse(raw)) });
}

function anonymizedId(uid) {
  return "deleted_" + crypto.createHash("sha256").update(uid).digest("hex").slice(0, 32);
}

async function claim(ref) {
  return getFirestore().runTransaction(async tx => {
    const snap = await tx.get(ref);
    if (!snap.exists || !["PENDING", "RETRY"].includes(snap.get("status"))) return false;
    const lease = snap.get("leaseUntil");
    if (lease && lease.toMillis() > Date.now()) return false;
    tx.update(ref, {
      status: "PROCESSING",
      leaseUntil: Timestamp.fromMillis(Date.now() + LEASE_MS),
      attempts: FieldValue.increment(1),
      updatedAt: FieldValue.serverTimestamp()
    });
    return true;
  });
}

async function verifyRequester(uid, email) {
  const requester = await getAuth().getUser(uid);
  if ((requester.email || "").toLowerCase() !== PRIMARY_ADMIN_EMAIL ||
      (email || "").toLowerCase() !== PRIMARY_ADMIN_EMAIL ||
      requester.customClaims?.admin !== true) {
    throw new Error("Deletion requester is no longer the authorized primary admin.");
  }
}

async function anonymizePayments(uid) {
  const db = getFirestore();
  const payments = await db.collection("vip_payment_requests").where("uid", "==", uid).get();
  for (let offset = 0; offset < payments.docs.length; offset += 400) {
    const batch = db.batch();
    for (const doc of payments.docs.slice(offset, offset + 400)) {
      batch.update(doc.ref, {
        uid: anonymizedId(uid),
        email: "deleted-account@invalid.local",
        displayName: "Akun dihapus",
        payerName: "Akun dihapus",
        anonymized: true,
        anonymizedAt: FieldValue.serverTimestamp()
      });
    }
    await batch.commit();
  }
}

async function removeAccount(uid) {
  const auth = getAuth();
  const db = getFirestore();
  let user = null;
  try { user = await auth.getUser(uid); }
  catch (error) { if (error.code !== "auth/user-not-found") throw error; }
  if (user && (user.email || "").toLowerCase() === PRIMARY_ADMIN_EMAIL) {
    throw new Error("Refusing to delete the primary admin account.");
  }

  // Preserve payment audit facts (amount, plan, merchant, status, reference and timestamps).
  // Only direct personal identifiers and the account UID are anonymized.
  await anonymizePayments(uid);

  const batch = db.batch();
  for (const collection of ["vip_members", "users", "vip_payment_pending"]) {
    batch.delete(db.collection(collection).doc(uid));
  }
  await batch.commit();

  if (user) await auth.deleteUser(uid);
}

async function processRequest(ref) {
  if (!(await claim(ref))) return false;
  const db = getFirestore();
  try {
    const snap = await ref.get();
    const uid = String(snap.get("targetUid") || "");
    const requesterUid = String(snap.get("requestedByUid") || "");
    if (!uid || !requesterUid || uid === requesterUid) {
      throw new Error("Invalid target or self-deletion request.");
    }
    await verifyRequester(requesterUid, snap.get("requestedByEmail"));
    await removeAccount(uid);
    await ref.update({
      status: "COMPLETED",
      targetUid: anonymizedId(uid),
      requestedByUid: anonymizedId(requesterUid),
      requestedByEmail: "deleted-account@invalid.local",
      leaseUntil: FieldValue.delete(),
      completedAt: FieldValue.serverTimestamp(),
      updatedAt: FieldValue.serverTimestamp(),
      result: "AUTH_AND_PROFILE_REMOVED_PAYMENT_HISTORY_ANONYMIZED"
    });
    console.log("One account deletion request completed.");
    return true;
  } catch (error) {
    await ref.set({
      status: "RETRY",
      leaseUntil: FieldValue.delete(),
      updatedAt: FieldValue.serverTimestamp(),
      lastErrorCode: String(error.code || "PROCESSING_FAILED").slice(0, 80)
    }, { merge: true });
    // Do not print UID, email, payment references, or user-provided values.
    console.error("Account deletion request failed:", String(error.code || error.message || "unknown").slice(0, 120));
    return false;
  }
}


async function syncAuthenticationDirectory() {
  const auth = getAuth();
  const db = getFirestore();
  const seen = new Set();
  let pageToken;
  do {
    const page = await auth.listUsers(1000, pageToken);
    const users = page.users.filter(user => Boolean(user.metadata.lastSignInTime));
    for (let offset = 0; offset < users.length; offset += 400) {
      const chunk = users.slice(offset, offset + 400);
      const memberSnaps = await db.getAll(...chunk.map(user => db.collection("vip_members").doc(user.uid)));
      const batch = db.batch();
      for (let i = 0; i < chunk.length; i++) {
        const user = chunk[i];
        const member = memberSnaps[i];
        batch.set(db.collection("admin_account_directory").doc(user.uid), {
          uid: user.uid, email: user.email || "", displayName: user.displayName || "",
          disabled: Boolean(user.disabled), providers: (user.providerData || []).map(item => item.providerId),
          createdAt: user.metadata.creationTime ? new Date(user.metadata.creationTime) : null,
          lastSignInAt: user.metadata.lastSignInTime ? new Date(user.metadata.lastSignInTime) : null,
          membershipStatus: member.exists ? (member.get("membershipStatus") || "STANDARD") : "STANDARD",
          membershipPlan: member.exists ? (member.get("membershipPlan") || "Standard") : "Standard",
          expiresAt: member.exists ? (member.get("expiresAt") || null) : null,
          syncedAt: FieldValue.serverTimestamp()
        });
        seen.add(user.uid);
      }
      await batch.commit();
    }
    pageToken = page.pageToken;
  } while (pageToken);
  const existing = await db.collection("admin_account_directory").get();
  for (let offset = 0; offset < existing.docs.length; offset += 400) {
    const batch = db.batch();
    let changed = false;
    for (const doc of existing.docs.slice(offset, offset + 400)) {
      if (!seen.has(doc.id)) { batch.delete(doc.ref); changed = true; }
    }
    if (changed) await batch.commit();
  }
  console.log("Authentication account directory synchronized.");
}

async function main() {
  initialize();
  const pending = await getFirestore().collection("admin_account_deletion_requests")
    .where("status", "in", ["PENDING", "RETRY"])
    .limit(MAX_PER_RUN).get();
  let completed = 0;
  for (const doc of pending.docs) {
    if (await processRequest(doc.ref)) completed++;
  }
  await syncAuthenticationDirectory();
  console.log("Deletion worker finished. Completed:", completed, "Checked:", pending.size);
}

main().catch(error => {
  console.error("Account deletion worker stopped:", String(error.code || error.message || "unknown").slice(0, 120));
  process.exit(1);
});
