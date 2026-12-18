import { assertEquals } from "jsr:@std/assert";
import { chunkPlan, contentRange, rangeHeader, ytTitle, ytDescription, platformWarnings, retryDelay, failStatus, aggregateStatus, stateExpired } from "./lib.ts";

Deno.test("chunkPlan: file piccolo, un chunk", () => {
  assertEquals(chunkPlan(1000), [[0, 1000]]);
  assertEquals(chunkPlan(0), []);
});

Deno.test("chunkPlan: chunk esatti da 5MB", () => {
  const t = 12 * 1024 * 1024;
  const p = chunkPlan(t);
  assertEquals(p.length, 3);
  assertEquals(p[0], [0, 5 * 1024 * 1024]);
  assertEquals(p[2][1], t); // ultimo assorbe il resto
});

Deno.test("contentRange: formato corretto", () => {
  assertEquals(contentRange(0, 100, 200), "bytes 0-99/200");
  assertEquals(contentRange(100, 200, 200), "bytes 100-199/200");
});

Deno.test("rangeHeader: formato bytes=START-END", () => {
  assertEquals(rangeHeader(0, 100), "bytes=0-99");
  assertEquals(rangeHeader(100, 200), "bytes=100-199");
  assertEquals(rangeHeader(5 * 1024 * 1024, 10 * 1024 * 1024), "bytes=5242880-10485759");
});

Deno.test("ytTitle: taglia per caratteri, non byte", () => {
  assertEquals(ytTitle("ciao"), "ciao");
  const long = "a".repeat(150);
  assertEquals([...ytTitle(long)].length, 100);
  assertEquals(ytTitle(long).endsWith("..."), true);
  // emoji: nessuna panic, conta caratteri
  const emoji = "🎉".repeat(120);
  assertEquals([...ytTitle(emoji)].length, 100);
});

Deno.test("ytDescription: max 5000", () => {
  assertEquals([...ytDescription("b".repeat(6000))].length, 5000);
});

Deno.test("platformWarnings: tiktok foto, instagram hashtag", () => {
  const w1 = platformWarnings("tiktok", "ok", false);
  assertEquals(w1.some(x => x.includes("solo video")), true);
  const w2 = platformWarnings("instagram", Array(35).fill("#tag").join(" "), true);
  assertEquals(w2.some(x => x.includes("hashtag")), true);
  assertEquals(platformWarnings("facebook", "breve", true), []);
});

Deno.test("retryDelay: 60, 300, 900", () => {
  assertEquals(retryDelay(0), 60);
  assertEquals(retryDelay(1), 300);
  assertEquals(retryDelay(2), 900);
  assertEquals(retryDelay(5), 900);
});

Deno.test("failStatus: requires_action, failed, scheduled", () => {
  assertEquals(failStatus(1, "requires_action: token scaduto"), "requires_action");
  assertEquals(failStatus(3, "errore generico"), "failed");
  assertEquals(failStatus(4, "errore generico"), "failed");
  assertEquals(failStatus(1, "errore generico"), "scheduled");
  assertEquals(failStatus(2, "errore generico"), "scheduled");
});

Deno.test("aggregateStatus: regole", () => {
  assertEquals(aggregateStatus(["published", "published"]), "published");
  assertEquals(aggregateStatus(["published", "requires_action"]), "requires_action");
  assertEquals(aggregateStatus(["published", "failed"]), "failed");
  assertEquals(aggregateStatus(["scheduled"]), "uploading");
  assertEquals(aggregateStatus([]), "uploading");
  assertEquals(aggregateStatus(["cancelled", "cancelled"]), "cancelled");
  assertEquals(aggregateStatus(["cancelled", "published"]), "uploading");
});

Deno.test("aggregateStatus: combinazioni miste", () => {
  assertEquals(aggregateStatus(["published", "cancelled", "scheduled"]), "uploading");
  assertEquals(aggregateStatus(["failed", "requires_action"]), "requires_action");
  assertEquals(aggregateStatus(["failed", "scheduled"]), "failed");
  assertEquals(aggregateStatus(["cancelled", "scheduled"]), "uploading");
  assertEquals(aggregateStatus(["requires_action", "requires_action"]), "requires_action");
});

Deno.test("stateExpired: 10 minuti", () => {
  const now = Date.now();
  assertEquals(stateExpired(new Date(now - 11 * 60 * 1000).toISOString(), now), true);
  assertEquals(stateExpired(new Date(now - 5 * 60 * 1000).toISOString(), now), false);
});