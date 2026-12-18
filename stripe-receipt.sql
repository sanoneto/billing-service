BEGIN;
CREATE TABLE billing.stripe_webhook_receipt (
    event_id text PRIMARY KEY CHECK (length(trim(event_id)) > 0),
    received_at timestamptz NOT NULL DEFAULT current_timestamp
);
INSERT INTO billing.stripe_webhook_receipt(event_id)
SELECT last_processed_event_id FROM billing.tb_subscriptions WHERE last_processed_event_id LIKE 'evt_%'
UNION
SELECT stripe_event_id FROM billing.tb_payment_history WHERE stripe_event_id LIKE 'evt_%';
REVOKE ALL ON billing.stripe_webhook_receipt FROM PUBLIC;
GRANT INSERT(event_id), SELECT(event_id) ON billing.stripe_webhook_receipt TO pa_horas_billing;
COMMIT;
