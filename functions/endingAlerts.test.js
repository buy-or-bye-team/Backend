"use strict";

const test = require("node:test");
const assert = require("node:assert/strict");
const {
  shouldSendEndingAlert,
  buildEndingAlertMessage,
  buildEndingAlert,
} = require("./endingAlerts");

const NOW = 1_000_000_000;
const MINUTE = 60 * 1000;
const openWish = (overrides = {}) => ({
  authorId: "A",
  title: "AirPods",
  status: "VOTING",
  deadlineMillis: NOW + 30 * MINUTE,
  ...overrides,
});

test("open wish ending within the hour gets an alert", () => {
  assert.equal(shouldSendEndingAlert(openWish(), NOW), true);
  assert.equal(shouldSendEndingAlert(openWish({ deadlineMillis: NOW + 60 * MINUTE }), NOW), true);
});

test("legacy wish without a status counts as open", () => {
  assert.equal(shouldSendEndingAlert(openWish({ status: undefined }), NOW), true);
});

test("skips wishes outside the window, without an end time, closed, or already alerted", () => {
  assert.equal(shouldSendEndingAlert(openWish({ deadlineMillis: NOW + 61 * MINUTE }), NOW), false);
  assert.equal(shouldSendEndingAlert(openWish({ deadlineMillis: NOW }), NOW), false);
  assert.equal(shouldSendEndingAlert(openWish({ deadlineMillis: 0 }), NOW), false);
  assert.equal(shouldSendEndingAlert(openWish({ status: "BOUGHT" }), NOW), false);
  assert.equal(shouldSendEndingAlert(openWish({ endingAlertSent: true }), NOW), false);
  assert.equal(shouldSendEndingAlert(openWish({ authorId: "" }), NOW), false);
});

test("message follows the wireframe and shows minutes when less is left", () => {
  assert.equal(buildEndingAlertMessage(NOW + 60 * MINUTE, NOW), "Your wish ends in 1 hour");
  assert.equal(buildEndingAlertMessage(NOW + 56 * MINUTE, NOW), "Your wish ends in 1 hour");
  assert.equal(buildEndingAlertMessage(NOW + 20 * MINUTE, NOW), "Your wish ends in 20 minutes");
  assert.equal(buildEndingAlertMessage(NOW + 10 * 1000, NOW), "Your wish ends in 1 minute");
});

test("alert document has the AlertDto fields", () => {
  const alert = buildEndingAlert({ alertId: "x", wishId: "w1", wish: openWish(), nowMillis: NOW });
  assert.deepEqual(alert, {
    alertId: "x",
    targetUserId: "A",
    type: "ENDING",
    actorId: "",
    actorNickname: "",
    wishId: "w1",
    wishTitle: "AirPods",
    message: "Your wish ends in 30 minutes",
    voterChoice: "",
    resultStatus: "",
    satisfactionRating: 0,
    purchaseReview: "",
    isRead: false,
    createdAt: NOW,
  });
});
