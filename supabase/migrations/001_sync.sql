-- djb ai — cross-device sync storage.
--
-- The app already worked offline; what it could not do is survive being lost, or live on
-- two phones without one erasing the other. This file is the whole server-side truth.
--
-- Design notes worth keeping:
--
--  * One row per space holds the *current* merged state; `rev` is a compare-and-swap token
--    that the phone must name on every push. A push that names an old revision is refused.
--    Refusing is the feature: it is the only mechanism by which two phones can both be
--    right. The alternative — last write wins — silently deletes the other phone's learning.
--
--  * Merging is per FILE, not per space. A phone that learned three lessons this week
--    writes `lessons.json` and leaves `soul_diary.json` untouched, even though it has never
--    seen that file. Files the push does not name are copied forward unchanged.
--
--  * Every accepted revision is also written to `djb_space_history`. A merge that turns out
--    to be wrong is then a rollback, not a lost month.
--
--  * RLS is enabled and no policies are created: the anon and authenticated roles can read
--    nothing. Only the service role — held by the edge function / worker, never by the
--    phone — can touch these tables, and only through the function below.

create table if not exists public.djb_space (
  space_id   text primary key,
  rev        bigint not null default 0,
  files      jsonb  not null default '{}'::jsonb,
  device     text,
  updated_at timestamptz not null default now()
);

create table if not exists public.djb_space_history (
  space_id   text not null,
  rev        bigint not null,
  files      jsonb not null,
  device     text,
  created_at timestamptz not null default now(),
  primary key (space_id, rev)
);

alter table public.djb_space         enable row level security;
alter table public.djb_space_history enable row level security;

create index if not exists djb_space_history_created_idx
  on public.djb_space_history (space_id, created_at desc);

comment on table public.djb_space is
  'djb ai: one row per sync space. rev is a compare-and-swap token; a push whose base_rev is stale is refused so two phones cannot silently clobber each other.';
comment on table public.djb_space_history is
  'djb ai: every accepted revision, so a bad merge can be rolled back instead of lost.';

create or replace function public.djb_push(
  p_space    text,
  p_base_rev bigint,
  p_device   text,
  p_files    jsonb
) returns jsonb
language plpgsql
as $$
declare
  cur_rev   bigint;
  cur_files jsonb;
  new_rev   bigint;
begin
  if p_space is null or p_space !~ '^[A-Za-z0-9_-]{1,64}$' then
    return jsonb_build_object('error', 'bad_space');
  end if;

  -- Create the space on first push so a brand-new install needs no setup step.
  insert into public.djb_space (space_id, rev, files, device)
    values (p_space, 0, '{}'::jsonb, p_device)
    on conflict (space_id) do nothing;

  select rev, files into cur_rev, cur_files
    from public.djb_space where space_id = p_space for update;

  -- Compare-and-swap inside the row lock: two phones pushing at the same instant are
  -- serialised here, so the loser gets a real refusal instead of a silent overwrite.
  if p_base_rev is null then
    if cur_rev <> 0 then
      return jsonb_build_object('error', 'stale', 'rev', cur_rev);
    end if;
  elsif p_base_rev <> cur_rev then
    return jsonb_build_object('error', 'stale', 'rev', cur_rev);
  end if;

  -- Per-file merge: files this push does not name survive untouched. A null value is an
  -- explicit deletion, not a stored null.
  cur_files := coalesce(cur_files, '{}'::jsonb) || coalesce(p_files, '{}'::jsonb);
  select coalesce(jsonb_object_agg(key, value), '{}'::jsonb) into cur_files
    from jsonb_each(cur_files) where value <> 'null'::jsonb;

  new_rev := cur_rev + 1;

  update public.djb_space
     set rev = new_rev, files = cur_files, device = p_device, updated_at = now()
   where space_id = p_space;

  insert into public.djb_space_history (space_id, rev, files, device)
    values (p_space, new_rev, cur_files, p_device);

  return jsonb_build_object('ok', true, 'rev', new_rev, 'files', cur_files);
end;
$$;

-- `from public` is the important word. Revoking from anon and authenticated alone leaves
-- both still able to execute, because PostgreSQL grants EXECUTE to PUBLIC by default and
-- they inherit it. This was verified against the live database: the first version of this
-- file left anon with execute rights, which is a hole that looks exactly like a fix.
revoke all on function public.djb_push(text, bigint, text, jsonb) from public, anon, authenticated;
grant execute on function public.djb_push(text, bigint, text, jsonb) to service_role;

comment on function public.djb_push is
  'djb ai: atomic compare-and-swap sync push. Refuses a stale base_rev instead of overwriting newer learning from another phone.';
