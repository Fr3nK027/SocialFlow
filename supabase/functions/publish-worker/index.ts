// SocialFlow — worker di pubblicazione (Edge Function Deno).
// Deploy: supabase functions deploy publish-worker --no-verify-jwt
// Azioni: enqueue | oauth_start | callback | retry | sync | process
// 'process' è chiamata dal cron (Bearer = CRON_SECRET), il resto dal'app (Bearer = JWT utente).

import { createClient } from "npm:@supabase/supabase-js@2";
import { chunkPlan, contentRange, rangeHeader, ytTitle, ytDescription, platformWarnings, retryDelay, failStatus, aggregateStatus, stateExpired } from "./lib.ts";

const SUPABASE_URL = Deno.env.get("SUPABASE_URL")!;
const SERVICE_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!;
const CRON_SECRET = Deno.env.get("CRON_SECRET")!;
const REDIRECT_BASE = Deno.env.get("SF_REDIRECT_BASE") ?? `${SUPABASE_URL}/functions/v1`;
const QUEUE = "socialflow";
const META_VER = "v21.0";

const db = createClient(SUPABASE_URL, SERVICE_KEY, { auth: { persistSession: false } });

// ---------- helper ----------
function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });
}

async function userFromJwt(req: Request): Promise<string> {
  const jwt = (req.headers.get("Authorization") ?? "").replace(/^Bearer\s+/i, "");
  if (!jwt) throw new Error("manca Authorization");
  const { data, error } = await db.auth.getUser(jwt);
  if (error || !data.user) throw new Error("JWT non valido");
  return data.user.id;
}

function isCron(req: Request): boolean {
  const bearer = (req.headers.get("Authorization") ?? "").replace(/^Bearer\s+/i, "");
  return bearer.length > 0 && bearer === CRON_SECRET;
}

async function signedUrl(path: string): Promise<string> {
  const { data, error } = await db.storage.from("media").createSignedUrl(path, 3600);
  if (error || !data) throw new Error("signed URL: " + error?.message);
  return data.signedUrl;
}

async function log(pp_id: string, level: string, message: string) {
  await db.from("publication_logs").insert({ post_platform_id: pp_id, level, message });
}

/** Log a livello post: la FK richiede un post_platform_id, uso il primo del post. */
async function logPost(post_id: string, level: string, message: string) {
  const { data } = await db.from("post_platforms").select("id").eq("post_id", post_id).limit(1);
  if (!data?.[0]) return;
  await db.from("publication_logs").insert({ post_platform_id: data[0].id, level, message });
}

// ---------- OAuth: config ----------
type PlatCfg = { client_id: string; client_secret: string; auth_url: string; token_url: string; scopes: string };

function cfg(p: string): PlatCfg {
  const redirect = `${REDIRECT_BASE}/publish-worker?action=callback`;
  switch (p) {
    case "tiktok": return {
      client_id: Deno.env.get("TIKTOK_CLIENT_KEY")!, client_secret: Deno.env.get("TIKTOK_CLIENT_SECRET")!,
      auth_url: "https://www.tiktok.com/v2/auth/authorize/",
      token_url: "https://open.tiktokapis.com/v2/oauth/token/",
      scopes: "user.info.basic,user.info.stats,video.publish",
    };
    case "youtube": return {
      client_id: Deno.env.get("GOOGLE_CLIENT_ID")!, client_secret: Deno.env.get("GOOGLE_CLIENT_SECRET")!,
      auth_url: "https://accounts.google.com/o/oauth2/v2/auth",
      token_url: "https://oauth2.googleapis.com/token",
      scopes: "youtube.upload youtube.readonly yt-analytics.readonly",
    };
    case "facebook": case "instagram": return {
      client_id: Deno.env.get("META_APP_ID")!, client_secret: Deno.env.get("META_APP_SECRET")!,
      auth_url: `https://www.facebook.com/${META_VER}/dialog/oauth`,
      token_url: `https://graph.facebook.com/${META_VER}/oauth/access_token`,
      scopes: "pages_show_list,pages_manage_posts,pages_read_engagement,read_insights,instagram_basic,instagram_content_publish,instagram_manage_insights,business_management",
    };
  }
  throw new Error("piattaforma sconosciuta: " + p);
}

function authUrl(p: string, state: string): string {
  const c = cfg(p);
  const u = new URL(c.auth_url);
  u.searchParams.set("client_id", c.client_id);
  u.searchParams.set("redirect_uri", `${REDIRECT_BASE}/publish-worker?action=callback`);
  u.searchParams.set("scope", c.scopes);
  u.searchParams.set("state", state);
  u.searchParams.set("response_type", "code");
  if (p === "youtube") u.searchParams.set("access_type", "offline");
  if (p === "youtube") u.searchParams.set("prompt", "consent");
  return u.toString();
}

async function exchangeToken(p: string, code: string): Promise<any> {
  const c = cfg(p);
  const body = new URLSearchParams({
    client_id: c.client_id, client_secret: c.client_secret,
    code, redirect_uri: `${REDIRECT_BASE}/publish-worker?action=callback`,
    grant_type: "authorization_code",
  });
  const r = await fetch(c.token_url, {
    method: "POST", headers: { "Content-Type": "application/x-www-form-urlencoded" }, body,
  });
  const tok = await r.json();
  if (!tok.access_token) throw new Error("token: " + JSON.stringify(tok));
  return tok;
}

async function refreshToken(p: string, refresh_token: string): Promise<any> {
  const c = cfg(p);
  const body = new URLSearchParams({
    client_id: c.client_id, client_secret: c.client_secret,
    refresh_token, grant_type: "refresh_token",
  });
  const r = await fetch(c.token_url, {
    method: "POST", headers: { "Content-Type": "application/x-www-form-urlencoded" }, body,
  });
  const tok = await r.json();
  if (!tok.access_token) throw new Error("refresh: " + JSON.stringify(tok));
  return tok;
}

/** Rinnova se in scadenza (entro 5 min). Ritorna il token da usare. */
async function freshToken(acc: any): Promise<string> {
  const exp = acc.token_expires_at ? new Date(acc.token_expires_at).getTime() : 0;
  if (exp > Date.now() + 5 * 60 * 1000) return acc.access_token;
  if (!acc.refresh_token) throw new Error("requires_action");
  const tok = await refreshToken(acc.platform, acc.refresh_token);
  const upd: any = { access_token: tok.access_token };
  if (tok.refresh_token) upd.refresh_token = tok.refresh_token;
  if (tok.expires_in) upd.token_expires_at = new Date(Date.now() + tok.expires_in * 1000).toISOString();
  await db.from("social_accounts").update(upd).eq("id", acc.id);
  return tok.access_token;
}

// ---------- OAuth callback: salva gli account ----------
async function saveMetaAccount(user_id: string, tok: any) {
  // token breve ? long-lived (60 giorni)
  let lt: any = tok;
  try {
    const c = cfg("facebook");
    const u = new URLSearchParams({
      grant_type: "fb_exchange_token", client_id: c.client_id, client_secret: c.client_secret,
      fb_exchange_token: tok.access_token,
    });
    const r = await fetch(`https://graph.facebook.com/${META_VER}/oauth/access_token?${u}`);
    const j = await r.json();
    if (j.access_token) lt = j;
  } catch { /* long-lived fallito: uso il token breve */ }
  const expires = lt.expires_in ? new Date(Date.now() + lt.expires_in * 1000).toISOString() : null;

  const pages = await (await fetch(
    `https://graph.facebook.com/${META_VER}/me/accounts?fields=id,name,access_token,instagram_business_account{id,username}&access_token=${lt.access_token}`
  )).json();
  for (const page of pages.data ?? []) {
    await db.from("social_accounts").upsert({
      user_id, platform: "facebook", external_id: page.id, username: page.name,
      access_token: page.access_token, token_expires_at: expires,
      scopes: cfg("facebook").scopes.split(","), last_sync: new Date().toISOString(),
    }, { onConflict: "platform,external_id" });
    const ig = page.instagram_business_account;
    if (ig) {
      await db.from("social_accounts").upsert({
        user_id, platform: "instagram", external_id: ig.id, username: ig.username ?? ig.id,
        access_token: page.access_token, token_expires_at: expires,
        scopes: cfg("instagram").scopes.split(","), last_sync: new Date().toISOString(),
      }, { onConflict: "platform,external_id" });
    }
  }
}

async function saveSingle(user_id: string, platform: string, tok: any) {
  const expires = tok.expires_in ? new Date(Date.now() + tok.expires_in * 1000).toISOString() : null;
  if (platform === "tiktok") {
    const r = await (await fetch("https://open.tiktokapis.com/v2/user/info/?fields=display_name,avatar_url,open_id", {
      headers: { Authorization: `Bearer ${tok.access_token}` } })).json();
    const d = r.data?.user;
    if (!d) throw new Error("TikTok profile: " + JSON.stringify(r));
    await db.from("social_accounts").upsert({
      user_id, platform: "tiktok", external_id: d.open_id, username: d.display_name,
      avatar_url: d.avatar_url ?? null, access_token: tok.access_token,
      refresh_token: tok.refresh_token ?? null, token_expires_at: expires,
      scopes: cfg("tiktok").scopes.split(","), last_sync: new Date().toISOString(),
    }, { onConflict: "platform,external_id" });
  } else {
    const r = await (await fetch("https://www.googleapis.com/youtube/v3/channels?part=snippet,statistics&mine=true", {
      headers: { Authorization: `Bearer ${tok.access_token}` } })).json();
    const ch = r.items?.[0];
    if (!ch) throw new Error("YouTube channel: " + JSON.stringify(r));
    await db.from("social_accounts").upsert({
      user_id, platform: "youtube", external_id: ch.id, username: ch.snippet.title,
      avatar_url: ch.snippet.thumbnails?.default?.url ?? null, access_token: tok.access_token,
      refresh_token: tok.refresh_token ?? null, token_expires_at: expires,
      scopes: cfg("youtube").scopes.split(","), last_sync: new Date().toISOString(),
    }, { onConflict: "platform,external_id" });
  }
}

// ---------- Router ----------
Deno.serve(async (req) => {
  const url = new URL(req.url);
  const action = url.searchParams.get("action");

  try {
    if (action === "enqueue") {
      const user_id = await userFromJwt(req);
      const { post_id } = await req.json();
      const { data: post } = await db.from("posts").select("id,user_id").eq("id", post_id).single();
      if (!post || post.user_id !== user_id) return json({ error: "post non tuo" }, 403);
      const { data: pls } = await db.from("post_platforms").select("id").eq("post_id", post_id).limit(1);
      if (!pls?.length) return json({ error: "nessuna piattaforma selezionata" }, 400);
      const { error } = await db.schema("pgmq_public").rpc("send", {
        queue_name: QUEUE, message: { post_id }, sleep_seconds: 0,
      });
      if (error) return json(error, 500);
      await logPost(post_id, "info", "post accodato per pubblicazione");
      return json({ ok: true });
    }

    if (action === "oauth_start") {
      const user_id = await userFromJwt(req);
      const p = url.searchParams.get("platform")!;
      const state = crypto.randomUUID();
      await db.from("oauth_states").insert({ state, user_id, platform: p });
      return json({ url: authUrl(p, state) });
    }

    if (action === "callback") {
      const state = url.searchParams.get("state") ?? "";
      const code = url.searchParams.get("code");
      const back = (ok: boolean, err?: string) =>
        new Response(null, { status: 302, headers: { location: `socialflow://oauth-done?ok=${ok ? 1 : 0}${err ? "&err=" + encodeURIComponent(err) : ""}` } });
      if (!code) return back(false, "autorizzazione negata");

      const { data: st } = await db.from("oauth_states").select("*").eq("state", state).single();
      if (!st || stateExpired(st.created_at)) return back(false, "state scaduto, riprova");
      await db.from("oauth_states").delete().eq("state", state);

      const tok = await exchangeToken(st.platform, code);
      if (st.platform === "facebook" || st.platform === "instagram") {
        await saveMetaAccount(st.user_id, tok);
      } else {
        await saveSingle(st.user_id, st.platform, tok);
      }
      return back(true);
    }

    if (action === "retry") {
      const user_id = await userFromJwt(req);
      const { pp_id } = await req.json();
      const { data: pp } = await db.from("post_platforms").select("*,posts!inner(user_id)").eq("id", pp_id).single();
      if (!pp || pp.posts.user_id !== user_id) return json({ error: "non tuo" }, 403);
      
      // Verifica che il post non sia già pubblicato o cancellato
      const { data: all } = await db.from("post_platforms").select("status").eq("post_id", pp.post_id);
      const agg = aggregateStatus((all ?? []).map(x => x.status));
      if (agg === "published") return json({ error: "post già pubblicato su tutte le piattaforme" }, 400);
      if (agg === "cancelled") return json({ error: "post cancellato" }, 400);
      
      // Resetta tutte le piattaforme non-published/cancelled, non solo quella richiesta
      await db.from("post_platforms").update({ status: "scheduled", attempts: 0, error: null })
        .eq("post_id", pp.post_id).neq("status", "published").neq("status", "cancelled");
      const { error } = await db.schema("pgmq_public").rpc("send", {
        queue_name: QUEUE, message: { post_id: pp.post_id }, sleep_seconds: 0,
      });
      if (error) return json(error, 500);
      await logPost(pp.post_id, "info", "retry avviato");
      return json({ ok: true });
    }

    if (action === "delete") {
      const user_id = await userFromJwt(req);
      const { post_id } = await req.json();
      const { data: post } = await db.from("posts").select("id,user_id,status").eq("id", post_id).single();
      if (!post || post.user_id !== user_id) return json({ error: "post non tuo" }, 403);
      if (post.status === "published") return json({ error: "post già pubblicato" }, 400);
      
      // Elimina scheduled_posts, post_platforms, posts in cascata
      await db.from("scheduled_posts").delete().eq("post_id", post_id);
      await db.from("post_platforms").delete().eq("post_id", post_id);
      await db.from("posts").delete().eq("id", post_id);
      await logPost(post_id, "info", "post eliminato");
      return json({ ok: true });
    }

    if (action === "status") {
      const user_id = await userFromJwt(req);
      const { post_id } = await req.json();
      const { data: post } = await db.from("posts").select("id,user_id,status,scheduled_at").eq("id", post_id).single();
      if (!post || post.user_id !== user_id) return json({ error: "post non tuo" }, 403);
      
      const { data: pls } = await db.from("post_platforms").select("platform,status,remote_id,error,attempts,published_at").eq("post_id", post_id);
      return json({ post, platforms: pls ?? [] });
    }

    if (action === "cancel") {
      const user_id = await userFromJwt(req);
      const { post_id } = await req.json();
      const { data: post } = await db.from("posts").select("id,user_id,status").eq("id", post_id).single();
      if (!post || post.user_id !== user_id) return json({ error: "post non tuo" }, 403);
      if (post.status === "published") return json({ error: "post già pubblicato" }, 400);
      if (post.status === "cancelled") return json({ error: "post già cancellato" }, 400);
      
      // Marca post_platforms come cancelled (tranne già published), aggiorna posts.status
      await db.from("post_platforms").update({ status: "cancelled", error: null }).eq("post_id", post_id).neq("status", "published");
      await db.from("posts").update({ status: "cancelled" }).eq("id", post_id);
      await db.from("scheduled_posts").delete().eq("post_id", post_id);
      await logPost(post_id, "info", "post cancellato");
      return json({ ok: true });
    }

    if (action === "sync") {
      const user_id = await userFromJwt(req);
      await syncAnalytics(user_id);
      return json({ ok: true });
    }

    if (action === "process") {
      if (!isCron(req)) return json({ error: "non autorizzato" }, 401);
      return await worker();
    }

    return json({ error: "azione sconosciuta: " + action }, 400);
  } catch (e) {
    return json({ error: String(e) }, 500);
  }
});

// ---------- Worker: processa la coda (max 3 messaggi) ----------
async function worker() {
  const { data: batch, error } = await db.schema("pgmq_public").rpc("read", {
    queue_name: QUEUE, sleep_seconds: 30, n: 3,
  });
  if (error) return json(error, 500);
  if (!batch?.length) return json({ done: true });

  for (const m of batch) {
    const post_id = m.message.post_id;
    
    // Verifica che il post esista e non sia cancellato
    const { data: post } = await db.from("posts").select("id,status").eq("id", post_id).single();
    if (!post) {
      // Post inesistente: elimina il messaggio dalla coda e passa al successivo
      await db.schema("pgmq_public").rpc("delete", { queue_name: QUEUE, message_id: m.msg_id });
      continue;
    }
    if (post.status === "cancelled") {
      // Post cancellato: elimina il messaggio dalla coda e passa al successivo
      await db.schema("pgmq_public").rpc("delete", { queue_name: QUEUE, message_id: m.msg_id });
      continue;
    }
    
    try {
      await db.from("posts").update({ status: "uploading" }).eq("id", post_id);
      const { data: pls } = await db.from("post_platforms").select("*").eq("post_id", post_id);
      if (!pls?.length) {
        await db.from("posts").update({ status: "failed", error: "nessuna piattaforma", updated_at: new Date().toISOString() }).eq("id", post_id);
        continue;
      }
      for (const pp of pls ?? []) {
        if (pp.status === "published" || pp.status === "cancelled") continue; // dedup
        try {
          const remote_id = await publishOne(pp);
          await db.from("post_platforms").update({
            status: "published", remote_id, published_at: new Date().toISOString(), error: null,
          }).eq("id", pp.id);
          await log(pp.id, "info", "pubblicato su " + pp.platform);
        } catch (e) {
          const att = pp.attempts + 1;
          const msg = String(e);
          const status = failStatus(att, msg);
          await db.from("post_platforms").update({ status, attempts: att, error: msg }).eq("id", pp.id);
          await log(pp.id, "error", `tentativo ${att}: ${msg}`);
          if (status === "scheduled") {
            // riaccoda dopo il backoff; il messaggio originale resta in coda fino alla fine
            await db.schema("pgmq_public").rpc("send", {
              queue_name: QUEUE, message: { post_id }, sleep_seconds: retryDelay(pp.attempts),
            });
          }
        }
      }
      const { data: all } = await db.from("post_platforms").select("status").eq("post_id", post_id);
      const agg = aggregateStatus((all ?? []).map(x => x.status));
      await db.from("posts").update({ status: agg, updated_at: new Date().toISOString() }).eq("id", post_id);
    } catch (e) {
      // Errore DB: logga e passa al successivo
      await logPost(post_id, "error", `worker: ${e}`);
    }
    await db.schema("pgmq_public").rpc("delete", { queue_name: QUEUE, message_id: m.msg_id });
  }
  return json({ processed: batch.length });
}

// ---------- Publish per piattaforma ----------
async function publishOne(pp: any): Promise<string> {
  const { data: acc } = await db.from("social_accounts").select("*").eq("id", pp.social_account_id).single();
  if (!acc) throw new Error("account non trovato");
  const { data: post } = await db.from("posts").select("*").eq("id", pp.post_id).single();
  if (!post) throw new Error("post non trovato");

  let m: any = null;
  if (post.media_file_id) {
    const { data } = await db.from("media_files").select("*").eq("id", post.media_file_id).single();
    m = data;
  }
  if (!m) {
    const { data } = await db.from("media_files").select("*").eq("user_id", post.user_id)
      .order("created_at", { ascending: false }).limit(1);
    m = data?.[0];
  }
  if (!m) throw new Error("nessun media");

  await log(pp.id, "info", `publishOne: piattaforma=${pp.platform}, media=${m.id}, tipo=${m.kind}`);
  const warns = platformWarnings(pp.platform, post.caption ?? "", m.kind === "video");
  for (const w of warns) await log(pp.id, "warn", w);
  const token = await freshToken(acc);
  acc.access_token = token;

  switch (pp.platform) {
    case "tiktok": return ttUpload(pp, acc, post, m);
    case "youtube": return ytUpload(pp, acc, post, m);
    case "instagram": return igUpload(pp, acc, post, m);
    case "facebook": return fbUpload(pp, acc, post, m);
  }
  throw new Error("piattaforma sconosciuta");
}

// --- TikTok: Direct Post con chunk 5MB ---
async function ttUpload(pp: any, acc: any, post: any, m: any): Promise<string> {
  if (m.kind !== "video") throw new Error("TikTok: solo video via API (foto richiedono dominio verificato)");
  const H = { Authorization: `Bearer ${acc.access_token}`, "Content-Type": "application/json" };

  const priv = await (await fetch("https://open.tiktokapis.com/v2/post/publish/creator_info/query/", {
    method: "POST", headers: H, body: JSON.stringify({}),
  })).json();
  const allowed: string[] = priv.data?.privacy_level_options ?? ["SELF_ONLY"];
  const privacy = allowed.includes("PUBLIC_TO_EVERYONE") ? "PUBLIC_TO_EVERYONE" : "SELF_ONLY";

  const mediaUrl = await signedUrl(m.storage_path);
  const head = await fetch(mediaUrl, { method: "HEAD" });
  const total = Number(head.headers.get("content-length"));
  if (!total) throw new Error("TikTok: size sconosciuta");

  const init = await (await fetch("https://open.tiktokapis.com/v2/post/publish/video/init/", {
    method: "POST", headers: H,
    body: JSON.stringify({
      post_info: { title: ytTitle(post.caption, 150), privacy_level: privacy },
      source_info: { source: "FILE_UPLOAD", video_size: total, chunk_size: 5 * 1024 * 1024, total_chunk_count: chunkPlan(total).length },
    }),
  })).json();
  if (init.error?.code) throw new Error("TikTok init: " + init.error.message);
  const upload_url: string = init.data.upload_url;
  const publish_id: string = init.data.publish_id;
  await log(pp.id, "info", `TikTok init: publish_id=${publish_id}, chunks=${chunkPlan(total).length}, size=${total}`);

  for (const [start, end] of chunkPlan(total)) {
    const r = await fetch(mediaUrl, {
      method: "GET",
      headers: { Range: rangeHeader(start, end) },
    });
    const part = await r.arrayBuffer();
    await fetch(upload_url, {
      method: "PUT",
      headers: {
        "Content-Range": contentRange(start, end, total),
        "Content-Type": m.mime_type || "video/mp4",
        "Content-Length": String(part.byteLength),
      },
      body: part,
    });
  }

  // poll stato (max ~60s)
  for (let i = 0; i < 20; i++) {
    const st = await (await fetch("https://open.tiktokapis.com/v2/post/publish/status/fetch/", {
      method: "POST", headers: H, body: JSON.stringify({ publish_id }),
    })).json();
    if (st.data?.status === "PUBLISH_COMPLETE") {
      await log(pp.id, "info", "TikTok poll: PUBLISH_COMPLETE");
      return publish_id;
    }
    if (st.data?.status === "FAILED") throw new Error("TikTok failed: " + JSON.stringify(st.data));
    await new Promise(r => setTimeout(r, 3000));
  }
  await log(pp.id, "warn", "TikTok poll: timeout 60s, restituisco publish_id");
  return publish_id;
}

// --- YouTube: resumable upload ---
async function ytUpload(pp: any, acc: any, post: any, m: any): Promise<string> {
  if (m.kind !== "video") throw new Error("YouTube: solo video");
  const meta = {
    snippet: { title: ytTitle(post.caption), description: ytDescription(post.caption) },
    status: { privacyStatus: "public", selfDeclaredMadeForKids: false },
  };
  const init = await fetch(
    "https://www.googleapis.com/upload/youtube/v3/videos?part=snippet,status&uploadType=resumable", {
      method: "POST",
      headers: {
        Authorization: `Bearer ${acc.access_token}`,
        "Content-Type": "application/json",
        "X-Upload-Content-Type": m.mime_type,
        "X-Upload-Content-Length": String(m.size_bytes || 0),
      },
      body: JSON.stringify(meta),
    });
  const loc = init.headers.get("location");
  if (!loc) throw new Error("YouTube init: " + JSON.stringify(await init.json()));
  await log(pp.id, "info", "YouTube init: location ottenuta");

  const { data: blob, error: dlErr } = await db.storage.from("media").download(m.storage_path);
  if (dlErr || !blob) throw new Error("download media: " + dlErr?.message);
  const file = await blob.arrayBuffer();
  await log(pp.id, "info", `YouTube download: ${file.byteLength} bytes`);
  const up = await fetch(loc, {
    method: "PUT",
    headers: {
      "Content-Type": m.mime_type,
      "Content-Length": String(file.byteLength),
    },
    body: file,
  });
  const r = await up.json();
  if (!r.id) throw new Error("YouTube upload: " + JSON.stringify(r));
  await log(pp.id, "info", `YouTube upload completato: video_id=${r.id}`);
  return r.id;
}

// --- Instagram: container + publish ---
async function igUpload(pp: any, acc: any, post: any, m: any): Promise<string> {
  const mediaUrl = await signedUrl(m.storage_path);
  const base = `https://graph.facebook.com/${META_VER}`;
  const params = new URLSearchParams({ caption: post.caption, access_token: acc.access_token });
  if (m.kind === "video") { params.set("media_type", "REELS"); params.set("video_url", mediaUrl); }
  else params.set("image_url", mediaUrl);

  const cont = await (await fetch(`${base}/${acc.external_id}/media`, { method: "POST", body: params })).json();
  if (!cont.id) throw new Error("IG container: " + JSON.stringify(cont));
  await log(pp.id, "info", `IG container creato: ${cont.id}`);

  for (let i = 0; i < 20; i++) {
    const s = await (await fetch(`${base}/${cont.id}?fields=status_code&access_token=${acc.access_token}`)).json();
    if (s.status_code === "FINISHED") break;
    if (s.status_code === "ERROR") throw new Error("IG processing: " + JSON.stringify(s));
    await new Promise(r => setTimeout(r, 3000));
  }
  const pub = await (await fetch(`${base}/${acc.external_id}/media_publish`, {
    method: "POST", body: new URLSearchParams({ creation_id: cont.id, access_token: acc.access_token }),
  })).json();
  if (!pub.id) throw new Error("IG publish: " + JSON.stringify(pub));
  await log(pp.id, "info", `IG publish: media_id=${pub.id}`);
  return pub.id;
}

// --- Facebook: pagina, video con file_url o foto con url ---
async function fbUpload(pp: any, acc: any, post: any, m: any): Promise<string> {
  const base = `https://graph.facebook.com/${META_VER}`;
  const mediaUrl = await signedUrl(m.storage_path);
  if (m.kind === "video") {
    const r = await (await fetch(`${base}/${acc.external_id}/videos`, {
      method: "POST",
      body: new URLSearchParams({ file_url: mediaUrl, description: post.caption, access_token: acc.access_token }),
    })).json();
    if (!r.id) throw new Error("FB video: " + JSON.stringify(r));
    await log(pp.id, "info", `FB video pubblicato: video_id=${r.id}`);
    return r.id;
  }
  const r = await (await fetch(`${base}/${acc.external_id}/photos`, {
    method: "POST",
    body: new URLSearchParams({ url: mediaUrl, caption: post.caption, access_token: acc.access_token }),
  })).json();
  if (!r.id && !r.post_id) throw new Error("FB photo: " + JSON.stringify(r));
  await log(pp.id, "info", `FB photo pubblicata: id=${r.id ?? r.post_id}`);
  return r.id ?? r.post_id;
}

// ---------- Analytics ----------
async function syncAnalytics(user_id: string) {
  const { data: accs } = await db.from("social_accounts").select("*").eq("user_id", user_id);
  const today = new Date().toISOString().slice(0, 10);
  for (const acc of accs ?? []) {
    try {
      const token = await freshToken(acc);
      let row: any = { followers: null, views: null, likes: null, comments: null, shares: null };
      if (acc.platform === "youtube") {
        const r = await (await fetch(
          `https://www.googleapis.com/youtube/v3/channels?part=statistics&id=${acc.external_id}`,
          { headers: { Authorization: `Bearer ${token}` } })).json();
        const s = r.items?.[0]?.statistics;
        if (s) row = { followers: Number(s.subscriberCount ?? null), views: Number(s.viewCount ?? null), likes: null, comments: null, shares: null };
      } else if (acc.platform === "tiktok") {
        const r = await (await fetch(
          "https://open.tiktokapis.com/v2/user/info/?fields=follower_count,likes_count,video_count",
          { headers: { Authorization: `Bearer ${token}` } })).json();
        const u = r.data?.user;
        if (u) row = { followers: u.follower_count ?? null, views: null, likes: u.likes_count ?? null, comments: null, shares: null };
      } else if (acc.platform === "facebook") {
        const r = await (await fetch(
          `${`https://graph.facebook.com/${META_VER}`}/${acc.external_id}/insights?metric=page_follows_fan_canvas_liked&period=lifetime&access_token=${token}`
        )).json();
        const v = r.data?.[0]?.values?.[0]?.value;
        if (v != null) row = { ...row, followers: Number(v) };
      } else if (acc.platform === "instagram") {
        const r = await (await fetch(
          `https://graph.facebook.com/${META_VER}/${acc.external_id}?fields=followers_count&access_token=${token}`
        )).json();
        if (r.followers_count != null) row = { ...row, followers: Number(r.followers_count) };
      }
      await db.from("analytics").upsert(
        { social_account_id: acc.id, day: today, post_platform_id: "00000000-0000-0000-0000-000000000000", ...row, metric_source: "api" },
        { onConflict: "social_account_id,day,post_platform_id" },
      );
    } catch (e) {
      // Log: serve un post_platform_id valido per la FK
      const pp = (await db.from("post_platforms").select("id").eq("social_account_id", acc.id).limit(1)).data?.[0];
      if (pp) await db.from("publication_logs").insert({ post_platform_id: pp.id, level: "warn", message: `sync ${acc.platform}: ${e}` });
    }
  }
}