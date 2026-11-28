"use strict";

const { onSchedule } = require("firebase-functions/v2/scheduler");
const { onCall, HttpsError } = require("firebase-functions/v2/https");
const { defineSecret, defineString } = require("firebase-functions/params");
const logger = require("firebase-functions/logger");
const { initializeApp } = require("firebase-admin/app");
const { getFirestore } = require("firebase-admin/firestore");
const {
  ENDING_ALERT_WINDOW_MILLIS,
  shouldSendEndingAlert,
  buildEndingAlert,
} = require("./endingAlerts");
const {
  EMPTY_SUMMARY,
  isValidDocumentId,
  canViewWish,
  shouldUseCachedSummary,
  selectComments,
  commentsFingerprint,
  buildSummaryMessages,
  requestOpenAiSummary,
} = require("./commentSummary");

// Set with `firebase functions:secrets:set OPENAI_API_KEY`; never commit the key.
const OPENAI_API_KEY = defineSecret("OPENAI_API_KEY");
// Override per project in functions/.env (OPENAI_MODEL=...) without changing code.
const OPENAI_MODEL = defineString("OPENAI_MODEL", { default: "gpt-4o-mini" });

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

/**
 * AI summary of a wish's comments, called from the app (FirebaseFeedRepository.summarizeWishComments).
 * Returns the cached summary while no comment is newer than it; otherwise asks OpenAI and stores
 * the result on wishes/{id}.aiCommentSummary. Only this function writes the summary (see firestore.rules).
 * Request: { wishId: string, forceRefresh?: boolean } → Response: { summary: string }
 */
exports.summarizeWishComments = onCall(
  { secrets: [OPENAI_API_KEY], timeoutSeconds: 60 },
  async (request) => {
    const viewerId = request.auth?.uid;
    if (!viewerId) throw new HttpsError("unauthenticated", "Please sign in to continue.");

    const rawWishId = request.data?.wishId;
    const wishId = typeof rawWishId === "string" ? rawWishId.trim() : "";
    if (!wishId) throw new HttpsError("invalid-argument", "Wish ID is required.");
    // Checked before any Firestore or OpenAI call so a path cannot reach another document.
    if (!isValidDocumentId(wishId)) throw new HttpsError("invalid-argument", "Wish ID is invalid.");
    const forceRefresh = request.data?.forceRefresh === true;

    const wishRef = db.collection("wishes").doc(wishId);
    const [wishSnap, viewerSnap] = await Promise.all([
      wishRef.get(),
      db.collection("users").doc(viewerId).get(),
    ]);
    if (!wishSnap.exists) throw new HttpsError("not-found", "Wish not found.");
    const wish = wishSnap.data();

    if (!canViewWish(wish, viewerId, viewerSnap.get("followingIds") || [])) {
      throw new HttpsError("permission-denied", "This wish is only visible to followers.");
    }

    const commentsQuery = wishRef.collection("comments").orderBy("createdAt", "asc");
    const commentsSnap = await commentsQuery.get();
    const allComments = commentsSnap.docs.map((d) => ({ ...d.data(), commentId: d.id }));
    const comments = selectComments(allComments);
    const latestCommentAt = comments.reduce((max, c) => Math.max(max, Number(c.createdAt || 0)), 0);
    const now = Date.now();

    if (shouldUseCachedSummary({ wish, latestCommentAt, forceRefresh, nowMillis: now })) {
      return { summary: wish.aiCommentSummary };
    }

    let summary = EMPTY_SUMMARY;
    if (comments.length > 0) {
      try {
        summary = await requestOpenAiSummary({
          apiKey: OPENAI_API_KEY.value(),
          model: OPENAI_MODEL.value(),
          messages: buildSummaryMessages(wish.title || "", comments),
        });
      } catch (error) {
        logger.error(`summarizeWishComments: ${wishId} failed`, error);
        throw new HttpsError("unavailable", "Could not summarize the comments. Please try again.");
      }
    }

    // Save only if the comments are still exactly the ones summarized; otherwise the next call regenerates.
    const fingerprint = commentsFingerprint(allComments);
    await db.runTransaction(async (tx) => {
      const [freshWish, freshComments] = await Promise.all([tx.get(wishRef), tx.get(commentsQuery)]);
      if (!freshWish.exists) return;
      const current = freshComments.docs.map((d) => ({ ...d.data(), commentId: d.id }));
      if (commentsFingerprint(current) !== fingerprint) return;
      tx.update(wishRef, { aiCommentSummary: summary, aiSummaryUpdatedAt: Date.now() });
    });
    return { summary };
  }
);
