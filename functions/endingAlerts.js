"use strict";

/*
 * Pure rules for the "Your wish ends in 1 hour" (ENDING) alert, kept free of Firebase
 * so they can be unit tested with `npm test`.
 */

const ENDING_ALERT_WINDOW_MILLIS = 60 * 60 * 1000;

/** Mirrors AlertType.ENDING in the app (data/model/SocialDto.kt). */
const ALERT_TYPE_ENDING = "ENDING";

/**
 * The author gets one ENDING alert when an open wish has an hour or less left.
 * Wishes without an end time, already closed, with a posted result, or already alerted are skipped.
 */
function shouldSendEndingAlert(wish, nowMillis) {
  const deadline = Number(wish.deadlineMillis || 0);
  if (deadline <= 0) return false;
  if (!wish.authorId) return false;
  if (wish.endingAlertSent === true) return false;
  if ((wish.status || "VOTING") !== "VOTING") return false;
  return deadline > nowMillis && deadline - nowMillis <= ENDING_ALERT_WINDOW_MILLIS;
}

/** Matches the wireframe copy; wishes posted with less than an hour left show the minutes. */
function buildEndingAlertMessage(deadlineMillis, nowMillis) {
  const minutesLeft = Math.max(1, Math.round((deadlineMillis - nowMillis) / 60000));
  if (minutesLeft >= 55) return "Your wish ends in 1 hour";
  return `Your wish ends in ${minutesLeft} minute${minutesLeft === 1 ? "" : "s"}`;
}

/** Same fields as AlertDto in the app, so observeAlerts() can read it. */
function buildEndingAlert({ alertId, wishId, wish, nowMillis }) {
  return {
    alertId,
    targetUserId: wish.authorId,
    type: ALERT_TYPE_ENDING,
    actorId: "",
    actorNickname: "",
    wishId,
    wishTitle: wish.title || "",
    message: buildEndingAlertMessage(Number(wish.deadlineMillis), nowMillis),
    voterChoice: "",
    resultStatus: "",
    satisfactionRating: 0,
    purchaseReview: "",
    isRead: false,
    createdAt: nowMillis,
  };
}

module.exports = {
  ENDING_ALERT_WINDOW_MILLIS,
  ALERT_TYPE_ENDING,
  shouldSendEndingAlert,
  buildEndingAlertMessage,
  buildEndingAlert,
};
