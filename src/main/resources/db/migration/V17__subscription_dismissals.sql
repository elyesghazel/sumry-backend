-- "Not a subscription": payees the user has ruled out of subscription detection.
-- payee_key is InsightsService.normalise(description), the key detection groups by.
CREATE TABLE subscription_dismissals (
    id         uuid PRIMARY KEY,
    user_id    uuid         NOT NULL REFERENCES users (id),
    payee_key  varchar(100) NOT NULL,
    created_at timestamp(6) NOT NULL DEFAULT now(),
    UNIQUE (user_id, payee_key)
);
