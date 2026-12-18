-- SocialFlow — schema Supabase (PostgreSQL 15+)
-- Applica con: supabase db push  (oppure incolla nell'SQL Editor del dashboard)

create extension if not exists "pgcrypto";
create extension if not exists "pg_cron";
create extension if not exists "pg_net";
create extension if not exists "pgmq";

-- ============ ENUM ============
create type platform_t as enum ('tiktok','instagram','youtube','facebook');
create type pub_status_t as enum ('draft','scheduled','uploading','published','failed','requires_action','cancelled');

-- ============ TABELLE ============

create table media_files (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references auth.users(id) on delete cascade,
  storage_path text not null,            -- path in bucket 'media'
  mime_type text not null,               -- image/jpeg | image/png | video/mp4 ...
  kind text not null check (kind in ('image','video')),
  size_bytes bigint not null default 0,
  created_at timestamptz not null default now()
);

create table social_accounts (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references auth.users(id) on delete cascade,
  platform platform_t not null,
  external_id text not null,             -- id account/pagina sulla piattaforma
  username text not null,
  avatar_url text,
  access_token text not null,            -- visibile solo alla service key (Edge Function)
  refresh_token text,
  token_expires_at timestamptz,
  scopes text[] not null default '{}',
  last_sync timestamptz,
  created_at timestamptz not null default now(),
  unique (platform, external_id)
);

create table posts (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references auth.users(id) on delete cascade,
  media_file_id uuid references media_files(id) on delete set null,
  caption text not null default '',      -- descrizione unica, condivisa
  scheduled_at timestamptz,              -- null = pubblica subito
  status pub_status_t not null default 'draft',
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

create table post_platforms (
  id uuid primary key default gen_random_uuid(),
  post_id uuid not null references posts(id) on delete cascade,
  social_account_id uuid not null references social_accounts(id) on delete cascade,
  platform platform_t not null,
  status pub_status_t not null default 'scheduled',
  remote_id text,                        -- id del post sulla piattaforma
  error text,
  attempts int not null default 0,
  published_at timestamptz,
  unique (post_id, social_account_id)
);

create table scheduled_posts (
  post_id uuid primary key references posts(id) on delete cascade,
  run_at timestamptz not null,           -- quando eseguire (UTC)
  queued boolean not null default false, -- dedup: già in coda pgmq?
  unique (post_id)
);

create table oauth_states (
  state text primary key,
  user_id uuid not null references auth.users(id) on delete cascade,
  platform platform_t not null,
  created_at timestamptz not null default now()
);

create table analytics (
  id uuid primary key default gen_random_uuid(),
  social_account_id uuid not null references social_accounts(id) on delete cascade,
  post_platform_id uuid references post_platforms(id) on delete cascade,
  day date not null,
  followers int,
  views bigint,
  likes int,
  comments int,
  shares int,
  metric_source text not null default 'api',
  unique (social_account_id, day, post_platform_id)
);

create table publication_logs (
  id bigint generated always as identity primary key,
  post_platform_id uuid not null references post_platforms(id) on delete cascade,
  level text not null check (level in ('info','warn','error')),
  message text not null,
  created_at timestamptz not null default now()
);

create index idx_scheduled_run on scheduled_posts (run_at) where not queued;
create index idx_post_platforms_post on post_platforms (post_id);
create index idx_analytics_day on analytics (social_account_id, day desc);
create index idx_oauth_states_created on oauth_states (created_at);

-- ============ ROW LEVEL SECURITY ============
alter table media_files      enable row level security;
alter table social_accounts  enable row level security;
alter table posts            enable row level security;
alter table post_platforms   enable row level security;
alter table scheduled_posts  enable row level security;
alter table oauth_states     enable row level security;
alter table analytics        enable row level security;
alter table publication_logs enable row level security;

-- helper: owner della riga
create or replace function owns_post(pid uuid) returns boolean language sql stable as $$
  select exists (select 1 from posts p where p.id = pid and p.user_id = auth.uid())
$$;
create or replace function owns_platform(ppid uuid) returns boolean language sql stable as $$
  select exists (
    select 1 from post_platforms pp join posts p on p.id = pp.post_id
    where pp.id = ppid and p.user_id = auth.uid())
$$;

-- media_files: solo owner
create policy mf_sel on media_files for select using (user_id = auth.uid());
create policy mf_ins on media_files for insert with check (user_id = auth.uid());
create policy mf_del on media_files for delete using (user_id = auth.uid());

-- social_accounts: l'app vede i metadati, NON i token.
-- I token li scrivono e li leggono solo la service key (Edge Function).
revoke select on social_accounts from authenticated, anon;
grant select (id, user_id, platform, external_id, username, avatar_url, token_expires_at, last_sync, created_at)
  on social_accounts to authenticated;

create policy sa_sel on social_accounts for select using (user_id = auth.uid());
-- nessuna policy insert/update: scrive solo la service key

-- posts
create policy p_sel on posts for select using (user_id = auth.uid());
create policy p_ins on posts for insert with check (user_id = auth.uid());
create policy p_upd on posts for update using (user_id = auth.uid() and status not in ('published', 'cancelled'));
create policy p_del on posts for delete using (user_id = auth.uid() and status not in ('published'));

-- post_platforms: owner del post E account proprio
create policy pp_sel on post_platforms for select using (owns_post(post_id));
create policy pp_ins on post_platforms for insert with check (
  owns_post(post_id)
  and exists (select 1 from social_accounts s where s.id = social_account_id and s.user_id = auth.uid()));
create policy pp_upd on post_platforms for update using (
  owns_post(post_id)
  and exists (select 1 from posts p where p.id = post_id and p.status not in ('published', 'cancelled')));
create policy pp_del on post_platforms for delete using (
  owns_post(post_id)
  and exists (select 1 from posts p where p.id = post_id and p.status not in ('published')));

-- scheduled_posts via owner; modifica/eliminazione solo se non già pubblicato
create policy sp_sel on scheduled_posts for select using (owns_post(post_id));
create policy sp_ins on scheduled_posts for insert with check (owns_post(post_id));
create policy sp_upd on scheduled_posts for update using (
  owns_post(post_id)
  and exists (select 1 from posts p where p.id = post_id and p.status not in ('published', 'cancelled')));
create policy sp_del on scheduled_posts for delete using (
  owns_post(post_id)
  and exists (select 1 from posts p where p.id = post_id and p.status not in ('published')));

-- oauth_states: RLS attiva, nessuna policy (legge solo la service key)

-- analytics via owner dell'account
create policy an_sel on analytics for select using (
  exists (select 1 from social_accounts s where s.id = social_account_id and s.user_id = auth.uid()));

-- publication_logs via owner del post
create policy pl_sel on publication_logs for select using (owns_platform(post_platform_id));

-- ============ STORAGE ============
insert into storage.buckets (id, name, public) values ('media','media', false)
  on conflict (id) do nothing;

create policy "media owner read" on storage.objects for select
  using (bucket_id = 'media' and owner = auth.uid());
create policy "media owner write" on storage.objects for insert
  with check (bucket_id = 'media' and owner = auth.uid());
create policy "media owner delete" on storage.objects for delete
  using (bucket_id = 'media' and owner = auth.uid());

-- ============ CODA pgmq ============
-- La coda si chiama 'socialflow'. Espila verso PostgREST:
-- Dashboard → Queues → "Expose Queues via Queues" (schema pgmq_public).
select pgmq.create('socialflow');

-- ============ CRON ============
-- 1) Accoda i post in scadenza (atomico, senza doppioni)
select cron.schedule('enqueue-due-posts', '* * * * *', $$
  with due as (
    update scheduled_posts set queued = true
    where run_at <= now() and not queued
    returning post_id
  )
  select pgmq.send('socialflow', jsonb_build_object('post_id', post_id)) from due;
$$);

-- 2) Fa lavorare la Edge Function ogni minuto.
-- Prima crea il secret: select vault.create_secret('una-stringa-lunga-casuale', 'cron_secret');
-- Poi imposta il project ref: set app.project_ref = 'abcdefghijklmnop'; (quello in https://abcdefghijklmnop.supabase.co)
-- Estrai il project ref dal SF_SUPABASE_URL: es. https://abcdefghijklmnop.supabase.co → abcdefghijklmnop
do $$
declare
  project_ref text := current_setting('app.project_ref', true);
begin
  if project_ref is null or project_ref = '' then
    raise exception 'PROJECT_REF non impostato. Esegui: set app.project_ref = ''tuo-ref-progetto''; prima di questo blocco.';
  end if;
  
  perform cron.schedule('process-queue', '* * * * *', format($cron$
    select net.http_post(
      url := 'https://%s.supabase.co/functions/v1/publish-worker?action=process',
      headers := jsonb_build_object('Authorization', 'Bearer ' ||
        (select decrypted_secret from vault.decrypted_secrets where name = 'cron_secret')),
      body := '{}'::jsonb
    );
  $cron$, project_ref));
end $$;