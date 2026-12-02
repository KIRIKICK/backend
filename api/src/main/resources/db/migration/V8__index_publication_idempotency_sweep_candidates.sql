create index idx_publication_idempotency_expired_complete_finite
    on publication_idempotency (record_expires_at, user_id, request_key)
    where game_id is not null
      and record_expires_at is not null
      and isfinite(record_expires_at);
