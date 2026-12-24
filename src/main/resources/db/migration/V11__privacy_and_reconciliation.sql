-- V10 readers accept both historical objects and fingerprints.
update order_keys set payload=replay_fingerprint(payload::jsonb)::text
where jsonb_typeof(payload::jsonb)='object';
update webhook_events set payload=replay_fingerprint(payload)
where jsonb_typeof(payload)='object';

-- Internal closure notes belong exclusively to the operations audit.
update order_history h set reason='Closed by operations'
where status='CANCELLED' and exists(select 1 from fulfilment_closures c where c.order_id=h.order_id);

-- The mock records gateway truth regardless of arrival order. One row per paid
-- cancellation, including historical ones. This view does not initiate a refund.
create view payment_reviews as
select p.order_id,p.event_id,o.total,o.updated_at cancelled_at
from orders o join payments p on p.order_id=o.id
where o.status='CANCELLED' and p.status='SUCCEEDED';
