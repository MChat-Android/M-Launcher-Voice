# M Asisten VIP Payment and Membership Operations

## Current implementation

- Android package: `com.m.launchervoice`
- Firebase project: `m-messenger-9d903`
- Membership collection: `vip_members`
- Payment request collection: `vip_payment_requests`
- Membership is activated only after an administrator checks the actual SeaBank transfer and verifies the pending request.
- The Android app does not automatically activate VIP from a customer-submitted reference or screenshot.
- The app and trusted admin tool both validate the package and exact amount before granting membership.
- Test/simulation memberships are marked with `testMode: true` and are ignored by the paid membership listener.
- Paid renewal extends from the later of the current valid expiry or the verification time. Permanent membership remains permanent.
- Firestore rules are tested in CI. Deploying the rules to the live Firebase project is a separate, manual operation.

## Customer payment flow

1. The customer signs in with a verified Google account.
2. The customer selects one of the following packages:
   - VIP Mingguan (7 hari): Rp15.000
   - VIP Bulanan (30 hari): Rp29.000
   - VIP Permanen: Rp499.000
3. The app displays the SeaBank transfer destination and collects the payer name and transfer reference.
4. The app creates a `PENDING_REVIEW` document in `vip_payment_requests`.
5. The customer sees that VIP is not active while the request is pending.
6. The administrator checks the actual bank transaction, then verifies or rejects the request from the admin area.
7. On verification, the membership and payment request are updated in one Firestore transaction. The customer receives an in-app status notification and the membership listener refreshes VIP access.

## Security boundaries

- A customer can create a payment request only for the signed-in, email-verified account and only for the fixed package/amount combinations.
- Customers cannot mark a payment as verified, edit a request after submission, or change protected membership fields.
- Only an authenticated Firebase user with the `admin: true` custom claim can review requests and update membership status.
- Admin verification checks that the request is still pending, the package and amount match, the member profile exists, and the transfer reference is not the test value.
- Admin temporary test grants use `testMode: true`; they are not treated as paid VIP.
- Service-account credentials stay in GitHub Actions secrets or a private operator environment and must never be added to the APK or repository.
- Firestore rules must be deployed to Firebase project `m-messenger-9d903` before the live app can rely on the updated rules.

## Live deployment

The repository contains `firebase.json` pointing to `firestore.rules`. The manual GitHub Actions workflow `.github/workflows/deploy-firestore-rules.yml` deploys only those rules, and requires the operator to type the exact Firebase project ID before deployment. It uses the existing `FIREBASE_SERVICE_ACCOUNT_JSON` repository secret.

Do not deploy to another Firebase project. Do not put service-account JSON, private keys, or payment credentials in source code.

## Payment automation limitation

The current flow is manual SeaBank transfer review. It is not an automatic payment gateway integration. A static/personal bank transfer reference is not sufficient proof for automatic activation. Automatic activation would require a merchant payment provider or bank integration with authenticated server-to-server transaction notifications, signature verification, and idempotent processing.

## Operational verification checklist

- [ ] Deploy the current Firestore rules to `m-messenger-9d903`.
- [ ] Sign in with a normal verified customer account and submit a pending payment request.
- [ ] Confirm the request appears in the admin pending list.
- [ ] Verify the real bank transaction before pressing VERIFY.
- [ ] Confirm the customer receives VERIFIED and VIP access becomes active.
- [ ] Confirm an incorrect amount/package cannot be verified.
- [ ] Confirm a test/simulation membership does not unlock paid VIP.
- [ ] Confirm a paid renewal extends the existing future expiry.
- [ ] Confirm permanent VIP remains permanent after another valid payment.
