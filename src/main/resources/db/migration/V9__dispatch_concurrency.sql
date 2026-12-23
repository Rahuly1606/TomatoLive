-- The due time doubles as lease expiry while a relay owns a row.
alter table outbox add column claim_id uuid;
create index outbox_claim on outbox(claim_id) where claim_id is not null;

-- Capture workload at acceptance without changing public assignment projections.
create table assignment_load (
    order_id uuid primary key references orders,
    occupied int not null,
    capacity int not null
);
create index unfinished_by_rider on assignments(rider_id) where completed_at is null;
alter table assignments alter column assigned_at set default clock_timestamp();
alter table order_history alter column at set default clock_timestamp();
