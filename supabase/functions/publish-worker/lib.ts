// Funzioni pure del worker SocialFlow. Nessuna I/O, nessuna dipendenza da Deno.env.

export type Platform = "tiktok" | "instagram" | "youtube" | "facebook";

/** Piano dei chunk per TikTok: chunk tra 5 e 64 MB, l'ultimo assorbe il resto.
 * Sotto i 5 MB un chunk unico. */
export function chunkPlan(total: number, chunkSize = 5 * 1024 * 1024): Array<[number, number]> {
  if (total <= 0) return [];
  if (total <= chunkSize) return [[0, total]];
  const plan: Array<[number, number]> = [];
  for (let off = 0; off < total; off += chunkSize) {
    plan.push([off, Math.min(off + chunkSize, total)]);
  }
  return plan;
}

/** Content-Range header per il chunk [start, end) su un file di `total` byte. */
export function contentRange(start: number, end: number, total: number): string {
  return `bytes ${start}-${end - 1}/${total}`;
}

/** Range header per GET: `bytes=START-END` (inclusivo). */
export function rangeHeader(start: number, end: number): string {
  return `bytes=${start}-${end - 1}`;
}

/** Titolo YouTube: max 100 CARATTERI (non byte), niente panic con emoji/accenti. */
export function ytTitle(caption: string, max = 100): string {
  const chars = [...caption.trim()];
  return chars.length > max ? chars.slice(0, max - 3).join("") + "..." : chars.join("");
}

/** Descrizione YouTube: max 5000 caratteri. */
export function ytDescription(caption: string, max = 5000): string {
  const chars = [...caption];
  return chars.length > max ? chars.slice(0, max - 3).join("") + "..." : chars.join("");
}

/** Avvisi di limite per piattaforma, prima della pubblicazione.
 * Ritorna le righe di avviso vuote se tutto ok. Non modifica il testo. */
export function platformWarnings(platform: Platform, caption: string, isVideo: boolean): string[] {
  const w: string[] = [];
  const n = [...caption].length;
  const tags = (caption.match(/#[^\s#]+/g) ?? []).length;
  if (platform === "instagram") {
    if (n > 2200) w.push("Instagram: testo oltre 2200 caratteri, verrà troncato dalla piattaforma.");
    if (tags > 30) w.push(`Instagram: ${tags} hashtag, massimo 30.`);
    if (!isVideo && n > 0) w.push("Instagram: ok foto e reel.");
  }
  if (platform === "tiktok") {
    if (n > 2200) w.push("TikTok: testo oltre 2200 caratteri.");
    if (!isVideo) w.push("TikTok: solo video via API (foto servono dominio verificato).");
  }
  if (platform === "youtube") {
    if (!isVideo) w.push("YouTube: solo video, la foto verrà saltata.");
    if ([...ytDescription(caption)].length > 5000) w.push("YouTube: descrizione oltre 5000 caratteri, verrà troncata.");
  }
  if (platform === "facebook" && n > 63206) w.push("Facebook: testo oltre 63206 caratteri.");
  return w;
}

/** Backoff del retry in secondi in base al numero di tentativi già fatti. */
export function retryDelay(attempts: number): number {
  return [60, 300, 900][Math.min(attempts, 2)];
}

/** Stato da impostare dopo un fallimento: "requires_action" se token scaduto,
 * "failed" dopo 3 tentativi, "scheduled" per riprova. */
export function failStatus(attempts: number, err: string): "requires_action" | "failed" | "scheduled" {
  if (err.includes("requires_action")) return "requires_action";
  if (attempts >= 3) return "failed";
  return "scheduled";
}

/** Stato aggregato del post dai stati delle piattaforme. */
export function aggregateStatus(statuses: string[]): "published" | "failed" | "requires_action" | "uploading" | "cancelled" {
  if (statuses.length === 0) return "uploading";
  if (statuses.every(s => s === "cancelled")) return "cancelled";
  if (statuses.every(s => s === "published")) return "published";
  if (statuses.some(s => s === "requires_action")) return "requires_action";
  if (statuses.some(s => s === "failed")) return "failed";
  return "uploading";
}

/** Scadenza OAuth: uno stato vale 10 minuti. */
export function stateExpired(createdAt: string, nowMs = Date.now(), ttlMs = 10 * 60 * 1000): boolean {
  return nowMs - new Date(createdAt).getTime() > ttlMs;
}