# Prompts

Every prompt given to Claude Code while building this project, in order and verbatim (typos included).
Dates are UTC. Tool approvals, system notifications and shell commands typed directly into the prompt are left out,
except where noted.

Each build step ended the same way, as set in the first prompt: run the tests, walk through the code, say what the
original design got wrong, update `DESIGN.md`, and ask three interview questions.

## 1. Design review, DESIGN.md and CLAUDE.md
*2026-12-19 09:10*

> I had an LLD round where I designed a simulated digital wallet. My notes are in @"/Users/athithya/Downloads/Build a simulated digital wallet service.pdf". I want to build it for real: Java 21, Spring Boot 3, Spring MVC with virtual threads (not WebFlux for this one), JPA, Flyway, Postgres, and Testcontainers for tests.
>
> Before writing any code, review my design honestly. What's wrong or missing? Give me a concrete scenario for each problem, not just theory. Then write a DESIGN.md with the fixed entities, the APIs, and a short decisions log (what I picked, what else I could have done, and why). Copy my notes into docs/original-design.md so we can keep comparing.
>
> Also write a CLAUDE.md for the project: money is always a long in paise, secrets come from env, and ask before adding any dependency. At the end of every step: run the tests, walk me through the code, tell me what my original design got wrong for that part, update DESIGN.md, and ask me 3 interview questions. Keep explanations simple, I'm about 2 YOE.
>
> No code yet. Show me the dependencies you want and wait.

## 2. Project setup, schema, seed data
*2026-12-19 09:19*

> Let's set up the project: a Spring Boot skeleton, docker-compose for Postgres, Flyway migrations for users, wallets, transactions and a ledger table, and seed data for 4 users (make one KYC-pending and one inactive). Put the important rules in the DB too: balance can't go negative, amount > 0, one wallet per user, and a unique idempotency key per user. Add a quick test that the constraints actually reject bad data.

## 3. Login (phone + PIN → JWT)
*2026-12-19 09:27*

> Now login. My notes say "phone inbuilt" auth, but the server still needs to know who's calling. Simulate it with phone + PIN, returning a JWT (secret from env). Every wallet API should get the user from the token, not from the URL like my {userid}/balance design. Show me how my version could have been abused. Inactive users can't log in; KYC-pending users can view their wallet but can't send money.

## 4. Balance and history APIs
*2026-12-19 09:37*

> Add the balance and transaction history APIs. History should show sent and received together, newest first, with cursor pagination (explain why not offset). Show me the query plan so I know the index is used. Don't expose other users' phone numbers or PAN in the response.

## 5. Interview questions file
*2026-12-19 09:43*

> Can you paste all you interview qsts in a separate md file in our past conversation in this thread

## 6. Naive send money (no locking)
*2026-12-19 09:43*

> Build the send money API, but first write it exactly the way my notes describe it (read the balance, check it, update it), with no locking. I want to see it break. Do fix the validation order though: amount > 0, the receiver exists, I'm not sending to myself, KYC is done, all checked before touching any money. Leave the push notification out for now. Tell me what you think will go wrong when two requests hit at the same time.

## 7. Prove the race, then fix it
*2026-12-19 09:51*

> Now prove it breaks. Write a test with about 50 threads sending from the same wallet at the same time and show me it failing, then explain exactly how the money got messed up. Then fix it: compare a pessimistic lock, an optimistic lock and a conditional UPDATE, pick one, and justify it. Also make sure A→B and B→A running at the same time can't deadlock, with a test for that.

## 8. Idempotent send
*2026-12-19 10:05*

> Make send idempotent. The client sends an Idempotency-Key header. A retry with the same key gets the same response, and money doesn't move again. The same key with a different amount should be rejected. Also handle two identical requests landing at the exact same moment: only one should go through. My notes only had a unique constraint, so tell me what was missing.

## 9. Notifications and consistent errors
*2026-12-19 10:14*

> Add notifications and clean up the errors. Notify both users after the transfer commits, asynchronously; if a notification fails, the transfer still stands. Tell me what gets lost if the app crashes right after the commit (I just want to be able to talk about it, so don't build an outbox). Then make all errors consistent: the right status codes, a clear error code, no stack traces, and never log a PIN, PAN or token.

## 10. PENDING timeout, top-up, fake gateway, retry policy
*2026-12-19 11:06*

> My notes say to mark a transaction failed if it isn't done within 1 minute, but I never said how. Let's do it properly: PENDING → SUCCESS or FAILED, plus a scheduled job that fails anything stuck in PENDING for more than 60s. Make sure that job can't race with a transfer that finishes at the same moment. Add top-up too, with a fake payment gateway that calls back (sometimes it fails, sometimes it never calls back). Retry only on DB errors like deadlocks, never on insufficient funds.

## 11. Simulate the happy flow and edge cases
*2026-12-19 11:27*

> Lets simulate and test the happy flow and then start checking edge cases and identify the issues

## 12. Install Colima and Docker
*2026-12-19 11:29*

> yes, install colima and docker and go ahead

## 13. Run the tests
*2026-12-20 08:40*

> test the code now and let me see the output

## 14. Top-up cap and reconciliation
*2026-12-20 08:42*

> cap top-ups at ₹1 lakh and build the reconciliation

## 15. Durable refund retry
*2026-12-20 08:58*

> build the durable refund retry following the design

## 16. Manual testing guide
*2026-12-20 09:12*

> Do you have any guide to test the design manually?

## 17. Commit and push
*2026-12-20 09:19*

> Commit and push to remote

## 18. Create a private GitHub repo
*2026-12-20 09:20*

> create a new private GitHub repo and push

## 19. Install gh
*2026-12-20 09:22*

> yes, install gh

*(Then ran `gh auth login` directly in the prompt to sign in to GitHub.)*

## 20. New branch
*2026-12-20 10:11*

> Create a new branch and commit in that and push

## 21. Make main the default branch
*2026-12-20 10:15*

> make main the default branch and push it

## 22. Delete the duplicate branch
*2026-12-20 10:16*

> yes, delete it and switch to main

## 23. README
*2026-12-20 10:17*

> add a README for the repo

## 24. One-page test UI
*2026-12-20 12:06*

> Add a simple one-page UI so I can test everything by hand. Make it a single index.html in src/main/resources/static using plain JS and fetch: no React, no build step, no new dependencies, and make sure Spring Security lets the page load. Show two user panels side by side so I can be the sender and the receiver at once. Each panel should let me log in as a seeded user, see the balance, send money, top up, and page through history. When a call fails, show the raw error response so I can see the error code. Also add two test buttons: "retry with same key" to check idempotency, and "fire 20 sends at once" to watch the concurrency handling, refreshing both balances afterwards. Keep the token in memory, not localStorage. Then walk me through how the page calls each API.

## 25. UI URL
*2026-12-20 12:19*

> give me the ui url

## 26. Start the app
*2026-12-20 12:21*

> start the app

## 27. Fix user switching in the UI
*2026-12-20 12:31*

> not able to switch user after the default user a and b

## 28. Technical design document
*2026-12-20 14:16*

> Give me the tech design md file, containign all the design

## 29. Prompts file; untrack local-only docs
*2026-12-20 15:09*

> Add all the propmts given in this thread to and md and push it to remote along the readme file for the repo.
> Then remove these files - interview-qsts, manual-testing, tech-design md files from pushing to remote, dont track them at all, even if they exists , pls remove them.but keep it in local for my reference
