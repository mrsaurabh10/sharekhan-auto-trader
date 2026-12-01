-- Covered Call reservations. Supplied for controlled deployment; not applied during development.
CREATE TABLE IF NOT EXISTS covered_call_position (
  id VARCHAR(255) PRIMARY KEY,
  user_id BIGINT,
  broker_id BIGINT,
  submission_key VARCHAR(255),
  stock_code INTEGER,
  call_code INTEGER,
  call_expiry VARCHAR(255),
  call_strike DOUBLE PRECISION,
  call_lot_size INTEGER,
  symbol VARCHAR(255),
  units BIGINT NOT NULL,
  eligible_before BIGINT NOT NULL,
  stock_cost DOUBLE PRECISION,
  limit_price DOUBLE PRECISION,
  request_id BIGINT,
  kind VARCHAR(255),
  released BOOLEAN NOT NULL,
  created_at TIMESTAMP WITH TIME ZONE,
  CONSTRAINT uq_covered_call_submission UNIQUE (broker_id, submission_key)
);
