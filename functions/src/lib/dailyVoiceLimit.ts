import { Firestore } from "firebase-admin/firestore";
import * as logger from "firebase-functions/logger";
import { HttpsError } from "firebase-functions/v2/https";
import { entitlementDocument } from "./entitlement";

const USERS_COLLECTION = "users";
const USAGE_COLLECTION = "usage";
const VOICE_GRADING_DOCUMENT = "voiceGrading";
const FIELD_DAY = "day";
const FIELD_COUNT = "count";
const FIELD_LIMIT = "limit";
const FIELD_DAILY_VOICE_LIMIT_OVERRIDE = "dailyVoiceLimit";
const FIELD_IS_PREMIUM = "isPremium";

/** The UTC calendar day of `now`, as `YYYY-MM-DD`. The Daily Voice Limit resets at midnight UTC. */
export function utcDay(now: Date): string {
  return now.toISOString().slice(0, 10);
}

/**
 * The limit that applies to one User: the `dailyVoiceLimit` an admin set on their Premium record when it
 * is a non-negative integer, otherwise `defaultLimit`.
 */
function effectiveLimit(override: unknown, defaultLimit: number): number {
  return typeof override === "number" && Number.isInteger(override) && override >= 0 ? override : defaultLimit;
}

/**
 * Counts one answer against the User's Daily Voice Limit in one transaction, or rejects it as
 * `resource-exhausted` at the limit, and as `permission-denied` when the User is no longer Premium. Call it after the Premium and payload checks and before the first
 * paid call (ADR-0080).
 */
export async function countDailyVoiceAnswer(firestore: Firestore, uid: string, defaultLimit: number, now: Date = new Date()): Promise<void> {
  const usageDocument = firestore.collection(USERS_COLLECTION).doc(uid).collection(USAGE_COLLECTION).doc(VOICE_GRADING_DOCUMENT);
  const today = utcDay(now);
  await firestore.runTransaction(async (transaction) => {
    const [usage, entitlement] = await transaction.getAll(usageDocument, entitlementDocument(firestore, uid));
    // Checked again inside the transaction, so an answer whose Premium record was revoked or deleted
    // (by Account Deletion) after the Premium check writes nothing under the User.
    if (entitlement.get(FIELD_IS_PREMIUM) !== true) {
      throw new HttpsError("permission-denied", "No active premium entitlement");
    }
    const limit = effectiveLimit(entitlement.get(FIELD_DAILY_VOICE_LIMIT_OVERRIDE), defaultLimit);
    const storedDay = usage.get(FIELD_DAY);
    const storedCount = usage.get(FIELD_COUNT);
    // A request that read the clock before midnight but commits after one from the new day counts on
    // the stored day: the day never moves back, so it never resets the new day's count.
    const day = typeof storedDay === "string" && storedDay > today ? storedDay : today;
    const countToday = storedDay === day && typeof storedCount === "number" ? storedCount : 0;
    if (countToday >= limit) {
      logger.info("Daily Voice Limit reached", { limit });
      throw new HttpsError("resource-exhausted", "Daily voice limit reached");
    }
    transaction.set(usageDocument, { [FIELD_DAY]: day, [FIELD_COUNT]: countToday + 1, [FIELD_LIMIT]: limit });
  });
}
