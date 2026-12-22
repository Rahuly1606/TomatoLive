alter table assignments add column route_id uuid, add column drop_sequence smallint,
    add constraint valid_route_stop check (
        (route_id is null and drop_sequence is null) or
        (route_id is not null and drop_sequence is not null and drop_sequence in (1,2))
    );
create unique index route_stop on assignments(route_id,drop_sequence) where route_id is not null;
create index rider_unbatched on assignments(rider_id) where completed_at is null and route_id is null;
create index ready_by_restaurant on orders(restaurant_id,id) where status='READY';
alter table dispatch_attempts add column surge boolean not null default false;
