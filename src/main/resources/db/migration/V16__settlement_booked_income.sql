-- "Mark paid" can now book the money that came back: the settle creates an INCOME transaction
-- on the chosen account and settles against it. booked marks those settlements, so undoing
-- one also takes its amount back out of that transaction (and deletes it once nothing is left).
ALTER TABLE receivable_settlements ADD COLUMN booked boolean NOT NULL DEFAULT false;
