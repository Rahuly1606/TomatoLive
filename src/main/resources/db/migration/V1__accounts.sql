create table accounts (
 id uuid primary key,
 email varchar(254) not null unique,
 name varchar(100) not null,
 password_hash varchar(100) not null,
 role varchar(16) not null check(role in ('CUSTOMER','RESTAURANT','RIDER','ADMIN')),
 enabled boolean not null default true,
 created_at timestamptz not null default now()
);
create table sessions (
 id uuid primary key,
 account_id uuid not null references accounts,
 refresh_hash varchar(64) not null unique,
 expires_at timestamptz not null
);
create index sessions_expiry on sessions(expires_at);
create index sessions_account on sessions(account_id);
