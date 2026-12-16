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
