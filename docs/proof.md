# Proof

Ten experiments and an audit. The experiments run on GitHub's machines: Actions, `proof`, Run workflow.
The numbers below are from [this run](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/52076549341) on 27 Dec 2026, where every log can be read.

| Question | Short answer |
|---|---|
| [What are the locks and the database rules worth?](#what-are-the-locks-and-the-database-rules-worth) | Each one alone keeps every order with one rider. Without both, 122 of 6,000 orders go to two |
| [Does a test guard every rule?](#does-a-test-guard-every-rule) | 25 of 25 |
| [Do the tests always say the same?](#do-the-tests-always-say-the-same) | 60 of 60 runs |
| [Is it still fast with a million old orders?](#is-it-still-fast-with-a-million-old-orders) | As fast as with none |
| [How many customers can watch at once?](#how-many-customers-can-watch-at-once) | 4,000 in 4 GB, and one too many harms nobody |
| [What does a tool find that knows nothing about this project?](#what-does-a-tool-find-that-knows-nothing-about-this-project) | One 500. Now none in 25,516 requests |
| [What survives hours of random failures?](#what-survives-hours-of-random-failures) | Everything: 1,304 failures, 90,480 of 90,480 orders delivered |
| [Does a server find a database that has moved?](#does-a-server-find-a-database-that-has-moved) | Now within 2.3 s. Before, it took up to 10 minutes |
| [What do two security scanners say?](#what-do-two-security-scanners-say) | Nothing |
| [Can a running system get a new major version?](#can-a-running-system-get-a-new-major-version) | Yes, in the middle of 500 orders, without one failed request |
| [Did a real order ever break a rule?](#did-a-real-order-ever-break-a-rule) | 0 of 13,788 |

## What are the locks and the database rules worth?

Two layers keep an order from going to two riders: row locks and one-statement updates in the code, and two unique
indexes and a CHECK in the database. [`remove_locks.py`](../scripts/proof/remove_locks.py) sends the same rush, 300 orders in
10 s for 100 riders on two servers, to four versions of the code. Ten rounds in [one run](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/52066210507) and ten in
[another](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/52076549341), so 6,000 orders for each version:

| Version | Orders given to two riders | Riders over capacity | Wrong counters | Writes refused by PostgreSQL | Food ready to accepted, p95, typical round |
|---|---|---|---|---|---|
| As it is | 0 | 0 | 0 | 0 | 3.1 s |
| Database rules dropped | 0 | 0 | 0 | 0 | 3.1 s |
| Locks removed | 0 | 0 | 1, in 1 of 20 rounds | 604, 22 to 50 per round | 3.1 s |
| Both removed | **122, 0 to 12 per round** | 33, 0 to 5 per round | 120, 0 to 12 per round | 0 | 33.7 s |

The locks alone get everything right. The rules alone keep the main promise, one order for one rider, but a rider's counter
can go wrong: two changes read the same old value, and the later one overwrites the earlier. No index can see that.
"Both removed" is the version most people write first: read the counter, check it in Java, write it back. It is also slow,
because riders are kept busy with orders that already belong to somebody else.

Why keep both? The locks keep the counters right and give a rider a clear answer at once. The rules hold the main
promise even when a later change to the code gets the locks wrong.

After three rounds I had written here that either layer is enough. The first of these twenty showed that this was too much said.

## Does a test guard every rule?

[`remove_rules.py`](../scripts/proof/remove_rules.py) takes one rule at a time out of a copy of the code and runs all tests on
an empty database. If they stayed green, nothing would protect that rule. The first time I did this, ten rules went
unnoticed. Now each one is caught by the test that belongs to it:

| Without the rule, this is possible | The test that fails |
|---|---|
| Accept with no space left | `DispatchRaceTest.acceptIsRefusedForAStrangerAndForAFullRider` |
| Accept after 30 s | `DispatchRaceTest.acceptingAfterTheTimeoutIsRejected` |
| Accept without locking the order | `DispatchRaceTest.acceptingAndCancellingAtTheSameMomentLeavesNoRiderBehind` |
| Accept somebody else's offer | `DispatchRaceTest.acceptIsRefusedForAStrangerAndForAFullRider` |
| Offer more than a rider can carry | `DispatchRaceTest.parallelDispatchNeverDoubleAssignsOrOverfills` |
| Ask the same rider again at once | `QueueTest.operationsCanGiveAnUncollectedOrderToAnotherRider` |
| A failing order blocks the queue | `QueueTest.anOrderThatAlwaysFailsDoesNotBlockTheOnesBehindIt` |
| A newer order overtakes the oldest | `QueueTest.theNextOrderIsOfferedWhenTheOldestHasJustGoneToSomebodyElse` |
| Riders who went quiet are asked first | `QueueTest.aRiderWhoWentQuietIsAskedLastAndNotLeftOut` |
| Any status after any status | `OrderRulesTest.onlyTheStepsOfTheBriefArePossible` |
| Cook before payment | `OrderRulesTest.nothingIsCookedBeforeItIsPaid` |
| Change a status without locking the order | `DispatchRaceTest.acceptingAndCancellingAtTheSameMomentLeavesNoRiderBehind`, `RefundTest.cancellingAndPayingAtTheSameMomentNeverKeepsTheMoney`, `RefundTest.cancellingManyTimesAtOncePaysBackOnce` |
| Cancel a paid order without a refund | `RefundTest.aFailedRefundIsTriedAgainLaterWithTheSameKey`, `RefundTest.cancellingAndPayingAtTheSameMomentNeverKeepsTheMoney`, `RefundTest.cancellingManyTimesAtOncePaysBackOnce` |
| One idempotency key for two different orders | `OrderRulesTest.oneKeyMakesOneOrder` |
| Count a repeated payment | `OrderRulesTest.aRepeatedPaymentCountsOnce` |
| Pay any amount | `OrderRulesTest.aWrongAmountDoesNotPayAndLeavesNoTrace` |
| Keep money that came after the cancellation | `RefundTest.cancellingAndPayingAtTheSameMomentNeverKeepsTheMoney`, `RefundTest.moneyForAnOrderThatIsAlreadyCancelledGoesBack` |
| Accept an old signature | `RulesTest.signatureAcceptsGenuineAndRejectsForgedOrOld` |
| Accept any signature | `RulesTest.signatureAcceptsGenuineAndRejectsForgedOrOld` |
| Retry a failed refund without a pause | `RefundTest.aFailedRefundIsTriedAgainLaterWithTheSameKey`, `RefundTest.cancellingManyTimesAtOncePaysBackOnce` |
| An ETA that forgets the other customer | `EtaTest.ordersFromOneKitchenAreCollectedTogether`, `EtaTest.theSecondOfTwoOppositeDropsWaitsForTheWholeRoundTrip` |
| More viewers than the memory holds | `TrackingHubTest.oneViewerTooManyIsRefused` |
| Read the watched orders while they change | `TrackingHubTest.customersMayJoinWhileTheQueryIsBuilt` |
| The AI may claim a stage not reached | `SupportToolLoopTest.anInventedAnswerIsReplacedByTheFacts` |
| Twice the limit at the turn of the minute | `RateLimiterTest.aNewWindowDoesNotAllowASecondBurst` |

## Do the tests always say the same?

[`repeat_tests.sh`](../scripts/proof/repeat_tests.sh) runs all 45 tests 60 times, each time on an empty database: 60 of 60 passed.
The first time it was 59. One run hung, and the thread dump showed why: two tests had picked random places less than
12 km apart, and a rider of one was offered the order of the other. The app was right and the test was wrong.

## Is it still fast with a million old orders?

[`million.py`](../scripts/proof/million.py) sends the same rush, 300 orders in 30 s, before and after
[filling the database](../scripts/proof/million.sql) with one million finished orders: 6.9 million status changes, 2 GB. Then it calls every
read the app offers 12 times.

| | Empty | One million old orders |
|---|---|---|
| Food ready to rider accepted, p50 / p95 | 0.6 s / 1.0 s | 0.8 s / 1.0 s |
| Slowest of 33 different reads, 100 orders per page | | 42 ms |
| Big tables read from start to end by the app | | none |
| Audit of the whole history, 13 rules | | 21 s, nothing broken |

Why 12 times? The first time I did this, one list was fast five times and then took 1.9 s. After five calls PostgreSQL
may settle on one plan for every value of a parameter, and the plan for "any state" cannot use the small index of open orders.
The state is written into the query now, and that list takes 6 ms.

## How many customers can watch at once?

[`viewers.py`](../scripts/proof/viewers.py) connects thousands of customers to the setup of the live link: load balancer with HTTPS,
two servers, PostgreSQL and Redis. Every customer has an own order on the way and an own rider, who sends a position every 5 s.

| Customers | Watching | Refused with 503 | Positions that arrived | From rider to screen, p50 / p99 | Other requests, p99 | Other requests that failed |
|---|---|---|---|---|---|---|
| 1,000 | 1,000 | 0 | 7,000 of 7,000 | 1 ms / 10 ms | 26 ms | 0 of 156 |
| 4,000 | 4,000 | 0 | 28,000 of 28,000 | 1 ms / 9 ms | 37 ms | 0 of 156 |
| 5,000 | 4,000 | 1,000 | 28,000 of 28,000 | 1 ms / 4 ms | 13 ms | 0 of 157 |

The times are without the way over the internet, because the riders and customers run on the same machine. With 4,000
watching, all containers together needed 2.9 GB. The live machine has 4 GB, so 2,000 per server is the limit there. With twice the
limit and more memory the same two servers [held 8,000](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/52004686445).

Before this test there was no limit. With 9,000 viewers one server stopped answering anybody, payments included. Now the
next viewer gets a 503, and the demo page then asks for the order every 3 s, so that customer still sees the rider move.

What if one of two full servers dies? The other one has no place left, so 2,000 customers ask every 3 s, 667 requests a second.
On one server on a 2-core machine that ran next to a rush of 200 orders in 20 s, and the rush kept its p95 of 1.0 s.

## What does a tool find that knows nothing about this project?

My own checks only find what I thought of. [Schemathesis](https://schemathesis.io) reads `/openapi.json` and invents requests: valid,
broken, with missing headers, wrong methods and wrong types. [`fuzz.py`](../scripts/fuzz.py) runs it as customer, restaurant, rider and
admin, with one real order and one real rider so that it gets past the 404s.

The first run took 20 seconds to find a 500 that my own checks had missed: `Content-Type: multipart/form-data` without a
boundary, on every endpoint. It also found 405 answers without the `Allow` header and 14 places where the description was not
exact. After the fixes: 25,516 requests, no 500, and every answer as described. It runs on every push.

Two of its checks are switched off. Other common spellings and empty filters are accepted on purpose, and "the total must be
above 0" cannot be written into the description.

## What survives hours of random failures?

[`chaos.py`](../scripts/proof/chaos.py) runs the complete setup of the live link on one machine. In every round 120 orders and 40 riders
meet a failure at a random moment. First every failure comes alone, then two or three follow each other. The clients behave like
phones: without an answer they ask again. After each round
- every order must be delivered, by exactly the rider who was told "yes, it is yours",
- the server must still know everything that it answered with a 200,
- the audit of the whole history must find no broken rule.

[Four machines did this for three hours each](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/52076576420): 754 rounds, 1,304 failures, no round with a problem. The slowest round took 62 s.
Without a failure it is about 46 s.

| Failure in the middle of 120 orders | Times | Delivered | Longest time without any answer, typical / worst |
|---|---|---|---|
| One server killed | 39 | 4,680 of 4,680 | 1.0 s / 1.0 s |
| One server frozen for 10 s | 38 | 4,560 of 4,560 | 1.0 s / 1.0 s |
| One server replaced, as in a deploy | 40 | 4,800 of 4,800 | 1.0 s / 1.0 s |
| Both servers killed at once | 39 | 4,680 of 4,680 | 9.1 s / 11.1 s |
| PostgreSQL killed | 40 | 4,800 of 4,800 | 1.0 s / 1.5 s |
| PostgreSQL frozen for 8 s | 40 | 4,800 of 4,800 | 7.4 s / 8.2 s |
| Redis killed, all positions lost | 39 | 4,680 of 4,680 | 1.0 s / 1.3 s |
| Redis frozen for 8 s | 40 | 4,800 of 4,800 | 1.0 s / 2.2 s |
| Redis and one server killed | 40 | 4,800 of 4,800 | 1.0 s / 1.1 s |
| Load balancer killed | 39 | 4,680 of 4,680 | 1.5 s / 1.5 s |
| Two or three of these in a row | 360 | 43,200 of 43,200 | 2.5 s / 17.0 s |

The riders ask once a second, so about 1 s means that nobody noticed. Everything stands still only while PostgreSQL or both servers
are away. The test does not cover a disk that is lost: for that the next step is a standby database.

This is the fifth long run. Two on Spring Boot 3.5 also delivered every order ([497 rounds](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/52016321407), [1,230 rounds](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/52000114667)).
The third, on 4.2, did not, and what it found is next. The fourth, with the fix, was clean ([507 rounds](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/52063853328)).

## Does a server find a database that has moved?

The first run of these failures on Spring Boot 4.2 [was not clean](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/52045859020): in 3 of 472 rounds, 4 of 56,640 orders
were not delivered within 4 minutes. The slow rounds came in groups, and most groups began when Redis and one server had been
killed together. Docker gives a starting container the lowest free address, so the two can swap addresses. The other server
kept asking the old address. It still took orders from the dispatch queue, but could not find riders for them.

[`new_address.py`](../scripts/proof/new_address.py) forces such a swap again and again and asks each server directly, without the load balancer
that would hide it. How long until the server that stayed up is connected again:

| | New addresses | Typical | Slowest |
|---|---|---|---|
| Redis, Spring Boot 3.5, [before the fix](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/52063851082) | 77 | 18 s | 64 s |
| Redis, Spring Boot 4.2, [before the fix](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/52063848785) | 7 | 606 s | 607 s |
| Redis, now ([one](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/52061476790), [two](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/52061479085)) | 451 | 0.7 s | 2.3 s |
| PostgreSQL, [now](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/52063906268) | 62 | 1.0 s | 1.3 s |

Why 606 s? The newer Redis client looks addresses up by itself and remembers them for as long as the DNS server allows.
Docker's says 600 s. Java's own lookup remembers for 30 s. Now both ask again after 1 s.

Spring Boot 3.5 had the fault too, but its runs of random failures were called clean: every order arrived in the end, and nobody had
looked at the rounds of 80 to 104 s. Since then a round of more than 75 s counts as a finding.

## What do two security scanners say?

CodeQL reads the Java code with GitHub's extended security rules: 0 findings. Trivy compares every library and system
package with the public lists of known vulnerabilities. The first time it found 188, 10 of them critical, all in libraries and in the
base image. Newer single libraries closed 180. The last 8 are fixed only in Spring 7, so the project moved from Spring Boot 3.5 to
4.2. Now it is 0 without any exception, and a new one makes the scan fail.

## Can a running system get a new major version?

[The rehearsal](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/52071103459) sets up the version that was live on 26 Dec (Spring Boot 3.5, Tomcat 10, Jackson 2) with
some orders in it. Then it deploys the new one (Spring Boot 4.2, Tomcat 11, Jackson 3) on top while 500 orders arrive, so for
a moment both versions work side by side on the same tables, queue and messages.

| | |
|---|---|
| Orders that found a rider | 500 of 500, p95 1.0 s, none given to two |
| Requests during the deploy | 324, 0 failed |
| Token and idempotency key from the older version | still valid, and the same order came back |
| Contract check afterwards | 114 of 114 |
| Audit of the whole history, both versions | 13 of 13 rules clean |

## Did a real order ever break a rule?

[`audit.sql`](../scripts/audit.sql) reads the whole history of a database and works out again who carried what, and when. It does
not use the counters of the app. On the live link, 27 Dec 2026, with every load test, killed server and deploy so far in it:

| Rule | Broken |
|---|---|
| An order had two riders at the same time | 0 |
| A rider carried more than their capacity | 0 |
| An offer was accepted after its 30 s | 0 |
| An order skipped a step or went backwards | 0 |
| A kitchen started before the money came | 0 |
| An order was paid twice | 0 |
| Food was delivered by nobody | 0 |
| A paid order was cancelled and no refund is written down | 0 |
| A refund without a cancelled order, or sent twice | 0 |
| A refund has waited more than an hour | 0 |
| Ready food was forgotten by dispatch | 0 |
| The dispatch queue is more than a minute behind | 0 |
| A rider's counter does not match the orders in hand | 0 |

Looked at: 13,788 orders, 13,633 offers, 13,097 accepts. The same script finds the damage in the "both removed" version
above, so it can tell the difference.
