-- Resolved incidents leave the existing failed-jobs view, retaining their original ID and time.
create table dispatch_recoveries (
    failure_id bigint primary key,
    order_id uuid not null references orders,
    failed_at timestamptz not null,
    actor uuid not null references accounts,
    retried_at timestamptz not null default clock_timestamp()
);
create index dispatch_recovery_order on dispatch_recoveries(order_id,failure_id desc);
create index kitchen_open_work on orders(restaurant_id) where status in ('PLACED','ACCEPTED');

-- Preserve the original assignment or incident without counting a cancellation as delivery.
create table fulfilment_closures (
    order_id uuid primary key references orders,
    actor uuid not null references accounts,
    responsible_id uuid not null references accounts,
    previous_status text not null,
    reason text not null,
    assignment jsonb,
    failure jsonb,
    closed_at timestamptz not null default clock_timestamp()
);
