create unique index one_scheduled_dispatch on outbox(order_id);
create table failed_dispatch_jobs(id bigint generated always as identity primary key, order_id uuid not null references orders, at timestamptz not null default now());
