-- M7 (DECISIONS #100): the id of the checkout request that created the order. Saga timers put it in the
-- log context when they act on the order later, so one search shows the order's whole story.
ALTER TABLE orders ADD COLUMN correlation_id TEXT;
