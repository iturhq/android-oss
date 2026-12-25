/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * Emulator-only admission functions for the location-freshness harness.
 */
const { initializeApp } = require("firebase-admin/app");
const { FieldValue, getFirestore } = require("firebase-admin/firestore");
const { HttpsError, onCall } = require("firebase-functions/v2/https");

if (process.env.FUNCTIONS_EMULATOR !== "true") {
  throw new Error("These functions only run in the Firebase emulator");
}
initializeApp();
const firestore = getFirestore();

async function changeMembership(request, { participantIds, activeActivityId }) {
  const uid = request.auth?.uid;
  const activityId = request.data?.activityId;
  if (!uid) throw new HttpsError("unauthenticated", "Sign in first");
  if (typeof activityId !== "string" || !/^[A-Za-z0-9]{20}$/.test(activityId)) {
    throw new HttpsError("invalid-argument", "Invalid activity identifier");
  }
  const activity = firestore.doc(`activities/${activityId}`);
  await firestore.runTransaction(async (transaction) => {
    const snapshot = await transaction.get(activity);
    if (snapshot.get("status") !== "ONGOING") {
      throw new HttpsError("failed-precondition", "The activity is not ongoing");
    }
    transaction.update(activity, { participantIds: participantIds(uid) });
    transaction.set(
      firestore.doc(`users/${uid}`),
      { activeActivityId: activeActivityId(activityId) },
      { merge: true },
    );
  });
  return { activityId };
}

exports.joinActivity = onCall((request) => changeMembership(request, {
  participantIds: (uid) => FieldValue.arrayUnion(uid),
  activeActivityId: (activityId) => activityId,
}));

exports.leaveActivity = onCall((request) => changeMembership(request, {
  participantIds: (uid) => FieldValue.arrayRemove(uid),
  activeActivityId: () => null,
}));
