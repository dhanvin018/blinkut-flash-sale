# ADR 0002: Inventory consistency model and reservation state machine

- Status: **To be written by Dhanvin** (Claude only wrote the questions; this is the 20-point area and the walkthrough's first question)
- Deciders: Dhanvin

> How to use this file: answer each question below in 2–5 lines, in your own words. Write the SQL yourself. When done, Claude reviews it the way an interviewer would ("what if two requests arrive at the same millisecond?").

## Context

- The evaluators "hammer one product at one store": many concurrent `POST /api/cart/reserve` for the same `(store_id, product_id)`.
- Required: zero oversell, 409 when sold out, reservations expire after a TTL, confirm on payment, release on failure or timeout.

## Questions to answer

1. **Data model.** Which tables and columns? Hint: what do you store per `(store_id, product_id)`, and what per reservation? Is "available" a stored column or computed?
2. **The reserve operation.** Write the exact SQL. What makes it impossible for two concurrent requests to both take the last unit? Name the guarantee you rely on (from your Java concurrency notes: what is the database equivalent of `AtomicInteger.compareAndSet`?).
3. **Hot row.** Every request for the flash product hits one row. What does Postgres do with the 2nd–500th concurrent request? What's the throughput ceiling, roughly, and why is it acceptable (or not) here?
4. **Reservation states.** List the states and the allowed transitions (draw them). Which transitions give stock back?
5. **TTL expiry.** Who moves a reservation to EXPIRED, and how do you make sure two sweeper instances never release the same reservation twice?
6. **The race.** A reservation expires and is released at 20:05:00.000; the payment-success webhook confirms it at 20:05:00.001. What happens in your design? Which update wins, how does the loser find out, and what does the saga do about it?
7. **Idempotency.** If the client retries `reserve` after a timeout, does it get two reservations? Is that acceptable? (There's no Idempotency-Key on reserve in the contract.)
8. **Consistency model, in one sentence.** What's strongly consistent, what's eventually consistent, and where is the boundary?
9. **Alternatives.** Why not Redis `DECR`/Lua as the source of truth? Why not `SELECT ... FOR UPDATE` then `UPDATE`? Give one trade-off each.
10. **What breaks first at 10x?** For this service specifically.

## Decision

_(your answers → then condense into a decision paragraph + state diagram)_

## Consequences

_(what you gain, what it costs, what you'd change at 10x)_
