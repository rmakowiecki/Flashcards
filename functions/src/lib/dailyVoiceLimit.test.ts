// Runs against the Firestore emulator `npm test` starts (see package.json): the count is a real
// transaction over the usage and Premium documents, which a mock would only restate.
import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { after, before, describe, it } from "node:test";
import * as admin from "firebase-admin";
import { HttpsError } from "firebase-functions/v2/https";
import { countDailyVoiceAnswer, utcDay } from "./dailyVoiceLimit";

const TEST_PROJECT_ID = "flashcards-functions-test";
const DEFAULT_LIMIT = 3;
const NOON_UTC = new Date("2026-12-14T12:00:00Z");
const LAST_MINUTE_OF_DAY_UTC = new Date("2026-12-14T23:59:59Z");
const NEXT_DAY_UTC = new Date("2026-12-15T00:00:01Z");

before(() => {
  admin.initializeApp({ projectId: TEST_PROJECT_ID });
});

after(async () => {
  await Promise.all(admin.apps.map((app) => app?.delete()));
});

function usageDocument(uid: string) {
  return admin.firestore().doc(`users/${uid}/usage/voiceGrading`);
}

function premiumRecord(uid: string) {
  return admin.firestore().doc(`users/${uid}/entitlement/premium`);
}

/** A new User with a Premium record and no limit of their own. */
async function premiumUser(): Promise<string> {
  const uid = randomUUID();
  await premiumRecord(uid).set({ isPremium: true, source: "admin" });
  return uid;
}

async function countAnswers(uid: string, times: number, now: Date): Promise<void> {
  for (let answer = 0; answer < times; answer++) {
    await countDailyVoiceAnswer(admin.firestore(), uid, DEFAULT_LIMIT, now);
  }
}

function isDailyLimitRejection(error: unknown): boolean {
  return error instanceof HttpsError && error.code === "resource-exhausted";
}

function isPremiumRejection(error: unknown): boolean {
  return error instanceof HttpsError && error.code === "permission-denied";
}

describe("utcDay", () => {
  it("names the UTC calendar day, whatever the time of day", () => {
    assert.equal(utcDay(LAST_MINUTE_OF_DAY_UTC), "2026-12-14");
    assert.equal(utcDay(NEXT_DAY_UTC), "2026-12-15");
  });
});

describe("countDailyVoiceAnswer", () => {
  it("starts a day's counter at one, recording the day and the limit", async () => {
    const uid = await premiumUser();

    await countAnswers(uid, 1, NOON_UTC);

    const usage = await usageDocument(uid).get();
    assert.deepEqual(usage.data(), { day: "2026-12-14", count: 1, limit: DEFAULT_LIMIT });
  });

  it("accepts the answer that reaches the limit", async () => {
    const uid = await premiumUser();

    await countAnswers(uid, DEFAULT_LIMIT, NOON_UTC);

    assert.equal((await usageDocument(uid).get()).get("count"), DEFAULT_LIMIT);
  });

  it("rejects the answer after the limit as resource-exhausted, without counting it", async () => {
    const uid = await premiumUser();
    await countAnswers(uid, DEFAULT_LIMIT, NOON_UTC);

    await assert.rejects(countDailyVoiceAnswer(admin.firestore(), uid, DEFAULT_LIMIT, LAST_MINUTE_OF_DAY_UTC), isDailyLimitRejection);

    assert.equal((await usageDocument(uid).get()).get("count"), DEFAULT_LIMIT);
  });

  it("starts again from one on the next UTC day", async () => {
    const uid = await premiumUser();
    await countAnswers(uid, DEFAULT_LIMIT, NOON_UTC);

    await countAnswers(uid, 1, NEXT_DAY_UTC);

    const usage = await usageDocument(uid).get();
    assert.deepEqual(usage.data(), { day: "2026-12-15", count: 1, limit: DEFAULT_LIMIT });
  });

  it("counts an answer from before midnight that lands after the new day began on the new day", async () => {
    const uid = await premiumUser();
    await countAnswers(uid, 1, NEXT_DAY_UTC);

    await countAnswers(uid, 1, LAST_MINUTE_OF_DAY_UTC);

    const usage = await usageDocument(uid).get();
    assert.deepEqual(usage.data(), { day: "2026-12-15", count: 2, limit: DEFAULT_LIMIT });
  });

  it("lets concurrent answers take the last one only once", async () => {
    const uid = await premiumUser();
    await countAnswers(uid, DEFAULT_LIMIT - 1, NOON_UTC);

    const results = await Promise.allSettled([
      countDailyVoiceAnswer(admin.firestore(), uid, DEFAULT_LIMIT, NOON_UTC),
      countDailyVoiceAnswer(admin.firestore(), uid, DEFAULT_LIMIT, NOON_UTC),
    ]);

    assert.equal(results.filter((result) => result.status === "fulfilled").length, 1);
    assert.equal((await usageDocument(uid).get()).get("count"), DEFAULT_LIMIT);
  });

  it("rejects a User with no Premium record without writing a counter, as after Account Deletion", async () => {
    const uid = randomUUID();

    await assert.rejects(countDailyVoiceAnswer(admin.firestore(), uid, DEFAULT_LIMIT, NOON_UTC), isPremiumRejection);

    assert.equal((await usageDocument(uid).get()).exists, false);
  });

  it("rejects a User whose Premium was revoked without counting the answer", async () => {
    const uid = await premiumUser();
    await countAnswers(uid, 1, NOON_UTC);
    await premiumRecord(uid).set({ isPremium: false, source: "admin" });

    await assert.rejects(countDailyVoiceAnswer(admin.firestore(), uid, DEFAULT_LIMIT, NOON_UTC), isPremiumRejection);

    assert.equal((await usageDocument(uid).get()).get("count"), 1);
  });

  it("uses the User's own limit from their Premium record over the default", async () => {
    const uid = await premiumUser();
    await premiumRecord(uid).set({ isPremium: true, source: "admin", dailyVoiceLimit: DEFAULT_LIMIT + 2 });

    await countAnswers(uid, DEFAULT_LIMIT + 2, NOON_UTC);

    await assert.rejects(countDailyVoiceAnswer(admin.firestore(), uid, DEFAULT_LIMIT, NOON_UTC), isDailyLimitRejection);
    assert.equal((await usageDocument(uid).get()).get("limit"), DEFAULT_LIMIT + 2);
  });

  it("ignores a User's limit that is not a non-negative integer", async () => {
    const uid = await premiumUser();
    await premiumRecord(uid).set({ isPremium: true, source: "admin", dailyVoiceLimit: "unlimited" });

    await countAnswers(uid, DEFAULT_LIMIT, NOON_UTC);

    await assert.rejects(countDailyVoiceAnswer(admin.firestore(), uid, DEFAULT_LIMIT, NOON_UTC), isDailyLimitRejection);
  });
});
