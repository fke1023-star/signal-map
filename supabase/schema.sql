-- Signal Map · Supabase database setup
-- How to use: Supabase dashboard -> SQL Editor -> paste this whole file -> Run (once).

-- 1. Raw measurements. Only the ~100 m grid cell is stored:
--    no exact position, no user id, no device id, no track.
create table if not exists public.measurements (
  id            bigserial primary key,
  created_at    timestamptz not null default now(),
  cell_lat      numeric(8,3) not null,      -- south-west corner of the grid cell (0.001 deg ~ 111 m)
  cell_lon      numeric(9,3) not null,
  mcc           text not null check (mcc ~ '^[0-9]{3}$'),
  mnc           text not null check (mnc ~ '^[0-9]{2,3}$'),
  operator_name text check (char_length(operator_name) <= 40),
  rat           text not null check (rat in ('LTE', 'NR')),
  rsrp          smallint not null check (rsrp between -156 and -31),
  rsrq          smallint check (rsrq between -43 and 20),
  sinr          smallint check (sinr between -23 and 40)
);

create index if not exists measurements_cell_idx on public.measurements (cell_lat, cell_lon);
create index if not exists measurements_time_idx on public.measurements (created_at);

-- 2. Access: the app (anonymous key) may only INSERT raw rows, never read them.
alter table public.measurements enable row level security;

drop policy if exists "anon can insert" on public.measurements;
create policy "anon can insert" on public.measurements
  for insert to anon with check (true);

grant insert on public.measurements to anon;
grant usage on sequence public.measurements_id_seq to anon;

-- 3. Aggregated view the app reads: per grid cell x operator x 4G/5G, last 90 days.
create or replace view public.grid_stats as
select
  cell_lat,
  cell_lon,
  mcc,
  mnc,
  max(operator_name)      as operator_name,
  rat,
  round(avg(rsrp))::int   as avg_rsrp,
  round(avg(rsrq))::int   as avg_rsrq,
  round(avg(sinr))::int   as avg_sinr,
  count(*)::int           as samples,
  max(created_at)         as last_seen
from public.measurements
where created_at > now() - interval '90 days'
group by cell_lat, cell_lon, mcc, mnc, rat;

grant select on public.grid_stats to anon;

-- 4. Speed tests (same privacy rules: grid cell only, no identity)
create table if not exists public.speed_tests (
  id            bigserial primary key,
  created_at    timestamptz not null default now(),
  cell_lat      numeric(8,3) not null,
  cell_lon      numeric(9,3) not null,
  mcc           text not null check (mcc ~ '^[0-9]{3}$'),
  mnc           text not null check (mnc ~ '^[0-9]{2,3}$'),
  operator_name text check (char_length(operator_name) <= 40),
  rat           text not null check (rat in ('LTE', 'NR')),
  rsrp          smallint check (rsrp between -156 and -31),
  down_mbps     real not null check (down_mbps between 0 and 10000),
  up_mbps       real not null check (up_mbps between 0 and 10000),
  ping_ms       integer not null check (ping_ms between 0 and 10000)
);
create index if not exists speed_tests_cell_idx on public.speed_tests (cell_lat, cell_lon);

alter table public.speed_tests enable row level security;
drop policy if exists "anon can insert" on public.speed_tests;
create policy "anon can insert" on public.speed_tests for insert to anon with check (true);
grant insert on public.speed_tests to anon;
grant usage on sequence public.speed_tests_id_seq to anon;

create or replace view public.speed_stats as
select
  cell_lat, cell_lon, mcc, mnc,
  max(operator_name)              as operator_name,
  rat,
  round(avg(down_mbps)::numeric, 1) as avg_down,
  round(avg(up_mbps)::numeric, 1)   as avg_up,
  round(avg(ping_ms))::int          as avg_ping,
  count(*)::int                     as samples
from public.speed_tests
where created_at > now() - interval '90 days'
group by cell_lat, cell_lon, mcc, mnc, rat;

grant select on public.speed_stats to anon;
