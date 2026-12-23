create index failed_job_order on failed_dispatch_jobs(order_id);
create index recent_dispatch_attempt on dispatch_attempts(order_id,at desc);
create index ready_recovery on orders(updated_at,id) where status='READY';
