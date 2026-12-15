-- Partial refunds: cumulative refunded amount per charge
ALTER TABLE charges ADD COLUMN refunded_amount_cents BIGINT NOT NULL DEFAULT 0;

-- Backfill previously fully refunded charges
UPDATE charges SET refunded_amount_cents = amount_cents WHERE status = 'REFUNDED';
