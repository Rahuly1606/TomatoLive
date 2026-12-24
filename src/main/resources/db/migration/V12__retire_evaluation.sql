-- Explicit operator action on a fenced evaluation database. Never select runs
-- by age alone. Foreign keys protect any unexpected references from other runs.
create function retire_evaluation(run_id uuid) returns integer
language plpgsql as $$
declare
    members uuid[];
    jobs uuid[];
    removed integer;
begin
    perform 1 from accounts where evaluation_run=run_id order by id for update;
    select array_agg(id) into members from accounts where evaluation_run=run_id;
    if members is null then return 0; end if;
    if exists(select 1 from accounts where id=any(members)
              and (password_hash<>'!session-only' or created_at+interval '48 hours'>now()))
       or exists(select 1 from sessions where account_id=any(members) and expires_at>now()) then
        raise exception 'Evaluation is active or contains non-synthetic members';
    end if;
    select array_agg(id) into jobs from orders
        where customer_id=any(members) and restaurant_id=any(members);
    -- Preserve operator records. A reviewed exception requires a separate policy.
    if exists(select 1 from dispatch_recoveries where order_id=any(jobs))
       or exists(select 1 from fulfilment_closures where order_id=any(jobs))
       or exists(select 1 from admin_audit where target=any(members))
       or exists(select 1 from assignments where order_id=any(jobs) and not rider_id=any(members))
       or exists(select 1 from offers where order_id=any(jobs) and not rider_id=any(members)) then
        raise exception 'Run has audit or cross-run references';
    end if;

    delete from notifications where order_id=any(jobs) and user_id=any(members);
    delete from assignment_load where order_id=any(jobs);
    delete from assignments where order_id=any(jobs);
    delete from offers where order_id=any(jobs);
    delete from outbox where order_id=any(jobs);
    delete from failed_dispatch_jobs where order_id=any(jobs);
    delete from dispatch_attempts where order_id=any(jobs);
    delete from webhook_events where order_id=any(jobs);
    delete from payments where order_id=any(jobs);
    delete from order_history where order_id=any(jobs);
    delete from order_keys where order_id=any(jobs) and customer_id=any(members);
    delete from order_items where order_id=any(jobs);
    delete from orders where id=any(jobs);
    delete from menu_items where restaurant_id=any(members);
    delete from restaurants where id=any(members);
    delete from addresses where customer_id=any(members);
    delete from riders where id=any(members);
    delete from sessions where account_id=any(members);
    delete from accounts where id=any(members);
    get diagnostics removed = row_count;
    return removed;
end
$$;
revoke execute on function retire_evaluation(uuid) from public;
