"use strict";

const test = require("node:test");
const assert = require("node:assert/strict");
const { isValidDocumentId } = require("./commentSummary");

// Replace firebase-admin with fakes before index.js loads, so the real callable runs without a project
// and every Firestore access is recorded.
const firestoreCalls = [];
const fakeDb = new Proxy(
  {},
  {
    get(_target, prop) {
      return (...args) => {
        firestoreCalls.push({ prop, args });
        throw new Error(`Unexpected Firestore access: ${String(prop)}`);
      };
    },
  }
);
function stubModule(name, exports) {
  const path = require.resolve(name);
  require.cache[path] = { id: path, filename: path, loaded: true, exports };
}
stubModule("firebase-admin/app", { initializeApp: () => ({}) });
stubModule("firebase-admin/firestore", { getFirestore: () => fakeDb });

const { summarizeWishComments } = require("./index");

test("only single Firestore document IDs are valid", () => {
  assert.equal(isValidDocumentId("wish123"), true);
  assert.equal(isValidDocumentId("-NxYz_09"), true);
  assert.equal(isValidDocumentId(""), false);
  assert.equal(isValidDocumentId("abc/comments/xyz"), false);
  assert.equal(isValidDocumentId("abc/"), false);
  assert.equal(isValidDocumentId("."), false);
  assert.equal(isValidDocumentId(".."), false);
  assert.equal(isValidDocumentId("__reserved__"), false);
  assert.equal(isValidDocumentId("a".repeat(1501)), false);
  assert.equal(isValidDocumentId(123), false);
  assert.equal(isValidDocumentId({ id: "wish123" }), false);
});

test("invalid wish IDs are rejected before any Firestore or OpenAI call", async (t) => {
  const fetchCalls = [];
  t.mock.method(globalThis, "fetch", async (...args) => {
    fetchCalls.push(args);
    throw new Error("Unexpected OpenAI call");
  });

  const invalidIds = ["abc/comments/xyz", "abc/", "..", "__reserved__", "a".repeat(1501), 123, { id: "x" }, "", "   "];
  for (const wishId of invalidIds) {
    await assert.rejects(
      summarizeWishComments.run({ auth: { uid: "viewer" }, data: { wishId } }),
      (error) => error.code === "invalid-argument",
      `wishId ${JSON.stringify(wishId)} should be invalid-argument`
    );
  }
  assert.deepEqual(firestoreCalls, []);
  assert.deepEqual(fetchCalls, []);
});
