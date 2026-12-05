#!/usr/bin/env node
"use strict";

// Trusted operator tool. Run only on a private admin computer with a Firebase
// service-account credential. Never ship this file's credentials in the APK.
const { initializeApp, applicationDefault } = require("firebase-admin/app");
const { getAuth } = require("firebase-admin/auth");
const { getFirestore, Timestamp, FieldValue } = require("firebase-admin/firestore");

if (!process.env.GOOGLE_APPLICATION_CREDENTIALS) {
  console.error("Set GOOGLE_APPLICATION_CREDENTIALS to a private service-account JSON file.");
  process.exit(1);
}
initializeApp({ credential: applicationDefault() });
const db = getFirestore();
const auth = getAuth();
const PRIMARY_ADMIN_EMAIL = "m.suara.pintar@gmail.com";

const PLANS = {
  "VIP+ Permanen": { amount: 75000, days: null }
};

async function main() {
  const [command, value, ...rest] = process.argv.slice(2);
  if (command === "set-admin" || command === "set-primary-admin") {
    const user = command === "set-primary-admin"
      ? await auth.getUserByEmail(PRIMARY_ADMIN_EMAIL)
      : (value ? await auth.getUser(value) : null);
    if (!user) throw new Error("Usage: node vip-admin.js set-admin <firebase-auth-uid> OR set-primary-admin");
    if ((user.email || "").trim().toLowerCase() !== PRIMARY_ADMIN_EMAIL) {
      throw new Error("Only " + PRIMARY_ADMIN_EMAIL + " may hold the M Asisten admin role.");
    }
    await auth.setCustomUserClaims(user.uid, { ...(user.customClaims || {}), admin: true });
    let pageToken;
    do {
      const page = await auth.listUsers(1000, pageToken);
      for (const account of page.users) {
        if (account.uid !== user.uid && account.customClaims?.admin === true) {
          const claims = { ...(account.customClaims || {}) };
          delete claims.admin;
          await auth.setCustomUserClaims(account.uid, claims);
        }
      }
      pageToken = page.pageToken;
    } while (pageToken);
    console.log("Only primary admin enabled:", PRIMARY_ADMIN_EMAIL);
    console.log("Any other admin custom claims were removed.");
    console.log("The admin must sign out/in or refresh the ID token before admin access is recognized.");
    return;
  }
  if (command === "remove-admin") {
    if (!value) throw new Error("Usage: node vip-admin.js remove-admin <firebase-auth-uid>");
    const user = await auth.getUser(value);
    const claims = { ...(user.customClaims || {}) };
    delete claims.admin;
    await auth.setCustomUserClaims(value, claims);
    console.log("Admin claim removed for UID:", value);
    return;
  }
  if (command === "grant-permanent") {
    const email = (value || "").trim().toLowerCase();
    if (!email) throw new Error("Usage: node vip-admin.js grant-permanent <email>");
    const user = await auth.getUserByEmail(email);
    const memberRef = db.collection("vip_members").doc(user.uid);
    await db.runTransaction(async tx => {
      const memberSnap = await tx.get(memberRef);
      if (!memberSnap.exists) {
        throw new Error("VIP member profile does not exist. Ask this account to sign in to M Asisten first, then run this command again.");
      }
      const now = Timestamp.now();
      tx.update(memberRef, {
        membershipStatus: "ACTIVE",
        membershipPlan: "VIP+ Permanen",
        startedAt: now,
        expiresAt: null,
        testMode: FieldValue.delete(),
        testPaymentRequestId: FieldValue.delete(),
        updatedAt: now
      });
    });
    console.log("Permanent VIP activated for:", email);
    console.log("No admin claim was added or changed.");
    return;
  }
  if (command === "grant-temporary") {
    const email = (value || "").trim().toLowerCase();
    const days = Number(rest[0]);
    if (!email || !Number.isInteger(days) || days < 1 || days > 30) {
      throw new Error("Usage: node vip-admin.js grant-temporary <email> <days: 1-30>");
    }
    const user = await auth.getUserByEmail(email);
    const memberRef = db.collection("vip_members").doc(user.uid);
    await db.runTransaction(async tx => {
      const memberSnap = await tx.get(memberRef);
      if (!memberSnap.exists) {
        throw new Error("VIP member profile does not exist. Ask this account to sign in to M Asisten first, then run this command again.");
      }
      const now = Timestamp.now();
      const expiresAt = Timestamp.fromMillis(now.toMillis() + days * 24 * 60 * 60 * 1000);
      tx.update(memberRef, {
        membershipStatus: "ACTIVE",
        membershipPlan: "VIP+ Uji " + days + " Hari",
        startedAt: now,
        expiresAt,
        testMode: true,
        testPaymentRequestId: "ADMIN_TEMPORARY_TEST",
        updatedAt: now
      });
    });
    console.log("Temporary VIP activated for:", email, "for", days, "day(s).");
    console.log("No admin claim was added or changed.");
    return;
  }
  if (command === "verify" || command === "reject") {
    const requestId = value;
    if (!requestId) throw new Error("Usage: node vip-admin.js verify|reject <payment-request-id> [admin-note]");
    const note = rest.join(" ").slice(0, 500);
    const operatorUid = process.env.M_ASISTEN_ADMIN_UID;
    if (!operatorUid) throw new Error("Set M_ASISTEN_ADMIN_UID to the Firebase UID of the verified admin operator.");
    const operator = await auth.getUser(operatorUid);
    if (operator.customClaims?.admin !== true || (operator.email || "").trim().toLowerCase() !== PRIMARY_ADMIN_EMAIL) {
      throw new Error("Only the primary admin account " + PRIMARY_ADMIN_EMAIL + " may verify or reject payments.");
    }
    const requestRef = db.collection("vip_payment_requests").doc(requestId);
    await db.runTransaction(async tx => {
      const requestSnap = await tx.get(requestRef);
      if (!requestSnap.exists) throw new Error("Payment request not found.");
      const payment = requestSnap.data();
      if (payment.status !== "PENDING_REVIEW") throw new Error("Request is not pending review.");
      const memberRef = db.collection("vip_members").doc(payment.uid);
      const paymentUid = String(payment.uid || "").trim();
      if (!paymentUid) throw new Error("Payment request has no valid user UID.");
      const pendingRef = db.collection("vip_payment_pending").doc(paymentUid);
      if (command === "reject") {
        tx.update(requestRef, {
          status: "REJECTED",
          adminUid: operatorUid,
          reviewedAt: FieldValue.serverTimestamp(),
          adminNote: note || "Pembayaran belum dapat diverifikasi."
        });
        tx.delete(pendingRef);
        return;
      }
      const transferReference = String(payment.transferReference || "").trim();
      if (/(^|[-_\s])TEST($|[-_\s])/i.test(transferReference)) {
        throw new Error("Test transfer references cannot be verified as real payments.");
      }
      const plan = PLANS[payment.plan];
      if (!plan || payment.amountIdr !== plan.amount) throw new Error("Plan/amount mismatch; refusing activation.");
      const now = Timestamp.now();
      const memberSnap = await tx.get(memberRef);
      if (!memberSnap.exists) throw new Error("VIP member profile does not exist. Ask the user to sign in to M Asisten first.");
      const member = memberSnap.data();
      const currentExpiry = member.expiresAt || null;
      const existingPaidActive = member.membershipStatus === "ACTIVE" && member.testMode !== true;
      const existingPermanent = existingPaidActive && currentExpiry === null;
      const baseMillis = existingPaidActive && currentExpiry &&
        currentExpiry.toMillis() > now.toMillis()
        ? currentExpiry.toMillis()
        : now.toMillis();
      const expiresAt = plan.days === null || existingPermanent
        ? null
        : Timestamp.fromMillis(baseMillis + plan.days * 24 * 60 * 60 * 1000);
      tx.update(memberRef, {
        membershipStatus: "ACTIVE",
        membershipPlan: existingPermanent ? "VIP+ Permanen" : payment.plan,
        startedAt: existingPaidActive && currentExpiry && currentExpiry.toMillis() > now.toMillis()
          ? (member.startedAt || now)
          : now,
        expiresAt,
        verifiedPaymentRequestId: requestId,
        testMode: FieldValue.delete(),
        testPaymentRequestId: FieldValue.delete(),
        updatedAt: now
      });
      tx.delete(pendingRef);
      tx.update(requestRef, {
        status: "VERIFIED",
        adminUid: operatorUid,
        reviewedAt: FieldValue.serverTimestamp(),
        adminNote: note || "Pembayaran diverifikasi."
      });
    });
    console.log(command === "verify" ? "Payment verified and VIP+ activated." : "Payment request rejected.");
    return;
  }
  console.log("Commands:");
  console.log("  node vip-admin.js set-admin <uid>");
  console.log("  node vip-admin.js set-primary-admin");
  console.log("  node vip-admin.js remove-admin <uid>");
  console.log("  node vip-admin.js grant-permanent <email>");
  console.log("  node vip-admin.js grant-temporary <email> <days: 1-30>");
  console.log("  node vip-admin.js verify <request-id> [note]");
  console.log("  node vip-admin.js reject <request-id> [note]");
  process.exitCode = 2;
}
main().catch(error => { console.error("ERROR:", error.message); process.exit(1); });
