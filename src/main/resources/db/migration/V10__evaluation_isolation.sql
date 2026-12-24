alter table accounts add column evaluation_run uuid;
create index evaluation_members on accounts(evaluation_run) where evaluation_run is not null;

-- Legacy synthetic accounts have no trustworthy batch membership. Quarantine
-- them individually instead of grouping unrelated runs together.
update accounts set evaluation_run=id where password_hash='!session-only';

-- Keep JSONB key ordering and array order for replay comparisons. Store the
-- fingerprint in a JSON string so it cannot equal a legacy request object.
create function replay_fingerprint(body jsonb) returns jsonb
language sql immutable strict as $$
    select to_jsonb(encode(sha256(convert_to(body::text,'UTF8')),'hex'))
$$;
