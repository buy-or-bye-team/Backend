"use strict";

const { onSchedule } = require("firebase-functions/v2/scheduler");
const logger = require("firebase-functions/logger");
const { initializeApp } = require("firebase-admin/app");
const { getFirestore } = require("firebase-admin/firestore");
const {
  ENDING_ALERT_WINDOW_MILLIS,
  shouldSendEndingAlert,
  buildEndingAlert,
} = require("./endingAlerts");

initializeApp();
const db = getFirestore();

/**
 * Every 10 minutes, sends the author an ENDING alert ("Your wish ends in 1 hour")
 * for each open wish whose deadline is within the next hour.
 * Each wish is alerted once: wishes/{id}.endingAlertSent is set in the same transaction.
 */
exports.sendEndingAlerts = onSchedule(
  { schedule: "every 10 minutes", timeZone: "Asia/Seoul", retryCount: 0 },
  async () => {
    const now = Date.now();
    // Single-field range query: covered by the automatic deadlineMillis index.
    const snapshot = await db
      .collection("wishes")
      .where("deadlineMillis", ">", now)
      .where("deadlineMillis", "<=", now + ENDING_ALERT_WINDOW_MILLIS)
      .get();

    let sent = 0;
    for (const wishDoc of snapshot.docs) {
      if (!shouldSendEndingAlert(wishDoc.data(), now)) continue;

      const didSend = await db.runTransaction(async (tx) => {
        const fresh = await tx.get(wishDoc.ref);
        const wish = fresh.data();
        if (!fresh.exists || !shouldSendEndingAlert(wish, now)) return false;

        const alertRef = db.collection("users").doc(wish.authorId).collection("alerts").doc();
        tx.set(alertRef, buildEndingAlert({ alertId: alertRef.id, wishId: wishDoc.id, wish, nowMillis: now }));
        tx.update(wishDoc.ref, { endingAlertSent: true });
        return true;
      });
      if (didSend) sent += 1;
    }

    logger.info(`sendEndingAlerts: ${sent} alert(s) sent, ${snapshot.size} wish(es) checked.`);
  }
);
