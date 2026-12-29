CREATE TABLE ai_request.synthetic_pilot_budget (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    enabled boolean NOT NULL DEFAULT false,
    input_microusd_per_million bigint CHECK (input_microusd_per_million > 0),
    output_microusd_per_million bigint CHECK (output_microusd_per_million > 0),
    CHECK (NOT enabled OR (input_microusd_per_million IS NOT NULL AND output_microusd_per_million IS NOT NULL))
);

INSERT INTO ai_request.synthetic_pilot_budget DEFAULT VALUES;

CREATE TABLE ai_request.synthetic_pilot_reservation (
    attempt_id uuid PRIMARY KEY,
    reserved_microusd bigint NOT NULL CHECK (reserved_microusd BETWEEN 1 AND 2000000),
    reserved_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
