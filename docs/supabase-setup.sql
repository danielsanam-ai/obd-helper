-- OBD 진단 도우미 · 회원·클라우드 저장용 Supabase 설정
-- Supabase 대시보드 → SQL Editor → New query 에 전체를 붙여 넣고 Run 을 누르세요. (한 번만)

-- 1) 회원 정보
create table if not exists public.profiles (
  id uuid primary key references auth.users on delete cascade,
  email text,
  name text,
  share_admin boolean not null default false,   -- 관리자에게 분석 도움 받기 (본인 동의)
  agreed_at timestamptz,                         -- 가입 안내 동의 시각
  car jsonb,                                     -- 차종·연식·주행거리 요약
  last_seen timestamptz,
  created_at timestamptz not null default now()
);

-- 2) 관리자 목록 (다니엘님 계정만 넣음)
create table if not exists public.admins (
  user_id uuid primary key references auth.users on delete cascade
);

-- 3) 차량 상태 (차량 정보·정비·주유·고장코드 이력 등, 사람당 1줄)
create table if not exists public.car_state (
  user_id uuid primary key references auth.users on delete cascade,
  data jsonb not null,
  updated_at timestamptz not null default now()
);

-- 4) 기록 목록 (실제 내용은 Storage 의 logs 버킷에 압축 파일로 저장)
create table if not exists public.sessions_index (
  user_id uuid not null references auth.users on delete cascade,
  id bigint not null,
  time timestamptz,
  kind text,
  minutes int,
  bytes int,
  path text,
  updated_at timestamptz not null default now(),
  primary key (user_id, id)
);

-- 도우미 함수
create or replace function public.is_admin() returns boolean
language sql stable security definer set search_path = public as $$
  select exists (select 1 from admins where user_id = auth.uid())
$$;
create or replace function public.shares(u uuid) returns boolean
language sql stable security definer set search_path = public as $$
  select coalesce((select share_admin from profiles where id = u), false)
$$;
-- 본인 계정 삭제 (기록은 연쇄 삭제)
create or replace function public.delete_me() returns void
language plpgsql security definer set search_path = public as $$
begin
  delete from auth.users where id = auth.uid();
end $$;
revoke all on function public.delete_me() from public, anon;
grant execute on function public.delete_me() to authenticated;

-- 행 단위 보안: 본인 것만 읽고 쓰기, 관리자는 "동의한 사람"의 것만 읽기
alter table public.profiles enable row level security;
alter table public.admins enable row level security;
alter table public.car_state enable row level security;
alter table public.sessions_index enable row level security;

drop policy if exists "본인 프로필" on public.profiles;
create policy "본인 프로필" on public.profiles for all to authenticated
  using (id = auth.uid()) with check (id = auth.uid());
drop policy if exists "관리자 열람(동의자)" on public.profiles;
create policy "관리자 열람(동의자)" on public.profiles for select to authenticated
  using (public.is_admin() and share_admin);

drop policy if exists "본인 차량 상태" on public.car_state;
create policy "본인 차량 상태" on public.car_state for all to authenticated
  using (user_id = auth.uid()) with check (user_id = auth.uid());
drop policy if exists "관리자 열람(동의자)" on public.car_state;
create policy "관리자 열람(동의자)" on public.car_state for select to authenticated
  using (public.is_admin() and public.shares(user_id));

drop policy if exists "본인 기록 목록" on public.sessions_index;
create policy "본인 기록 목록" on public.sessions_index for all to authenticated
  using (user_id = auth.uid()) with check (user_id = auth.uid());
drop policy if exists "관리자 열람(동의자)" on public.sessions_index;
create policy "관리자 열람(동의자)" on public.sessions_index for select to authenticated
  using (public.is_admin() and public.shares(user_id));

-- 5) 기록 파일 저장소 (비공개 버킷, 파일 하나 최대 20MB)
insert into storage.buckets (id, name, public, file_size_limit)
values ('logs', 'logs', false, 20971520)
on conflict (id) do nothing;

drop policy if exists "본인 폴더" on storage.objects;
create policy "본인 폴더" on storage.objects for all to authenticated
  using (bucket_id = 'logs' and (storage.foldername(name))[1] = auth.uid()::text)
  with check (bucket_id = 'logs' and (storage.foldername(name))[1] = auth.uid()::text);
drop policy if exists "관리자 열람(동의자)" on storage.objects;
create policy "관리자 열람(동의자)" on storage.objects for select to authenticated
  using (bucket_id = 'logs' and public.is_admin() and public.shares(((storage.foldername(name))[1])::uuid));

-- 6) 관리자 등록: 앱에서 다니엘님 Google 계정으로 한 번 가입한 뒤,
--    아래 이메일을 본인 것으로 바꿔 이 한 줄만 따로 실행하세요.
-- insert into public.admins (user_id) select id from auth.users where email = '여기에_내_구글_이메일';
