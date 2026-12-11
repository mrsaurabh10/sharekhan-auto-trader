-- Additive schema for the app_ng Simulator pilot. Retain it on application rollback.
CREATE TABLE IF NOT EXISTS app_ng_actions (
    id UUID PRIMARY KEY,
    signature VARCHAR(256) NOT NULL,
    result VARCHAR(160) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);

ALTER TABLE triggered_trade_setups
    ADD COLUMN IF NOT EXISTS app_ng_limit_price DOUBLE PRECISION,
    ADD COLUMN IF NOT EXISTS app_ng_limit_id UUID;
