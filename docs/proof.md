# Proof

Three experiments and an audit. The experiments run on GitHub's machines: Actions, `proof`, Run workflow.
The numbers below are from [this run](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/51964960115) on 26 Dec 2026, where every log can be read.

## What are the locks and the database rules worth?

Two layers keep an order from going to two riders: row locks and one-statement updates in the code, and two unique
indexes and a CHECK in the database. [`remove_locks.py`](../scripts/proof/remove_locks.py) sends the same rush, 300 orders in
10 s for 100 riders on two servers, to four versions of the code. Three rounds each:

| Version | Orders given to two riders | Riders over capacity | Wrong counters | Writes refused by PostgreSQL | Food ready to accepted, p95 |
|---|---|---|---|---|---|
| As it is | 0, 0, 0 | 0, 0, 0 | 0, 0, 0 | 0, 0, 0 | 3.1 s, 3.2 s, 3.1 s |
| Database rules dropped | 0, 0, 0 | 0, 0, 0 | 0, 0, 0 | 0, 0, 0 | 3.1 s, 3.1 s, 3.1 s |
| Locks removed | 0, 0, 0 | 0, 0, 0 | 0, 0, 0 | 27, 31, 28 | 3.3 s, 3.3 s, 3.2 s |
| Both removed | **3, 6, 8** | 0, 0, 1 | 3, 6, 8 | 0, 0, 0 | 42.2 s, 37.8 s, 39.8 s |

Either layer is enough. "Both removed" is the version most people write first: read the counter, check it in Java, write it
back. How much it breaks is luck: in my other runs it was between 0 and 13 orders of 300. It is also slow, because riders are
kept busy with orders that already belong to somebody else.

Why keep both, if one is enough? The locks give a rider a clear answer at once. The database rules hold when a later
change to the code gets the locks wrong.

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
| The AI may claim a stage not reached | `SupportToolLoopTest.anInventedAnswerIsReplacedByTheFacts` |
| Twice the limit at the turn of the minute | `RateLimiterTest.aNewWindowDoesNotAllowASecondBurst` |

## Do the tests always say the same?

[`repeat_tests.sh`](../scripts/proof/repeat_tests.sh) runs all 43 tests 60 times, each time on an empty database: 60 of 60 passed.
The first time it was 59. One run hung, and the thread dump showed why: two tests had picked random places less than
12 km apart, and a rider of one was offered the order of the other. The app was right and the test was wrong.

## Did a real order ever break a rule?

[`audit.sql`](../scripts/audit.sql) reads the whole history of a database and works out again who carried what, and when. It does
not use the counters of the app. On the live link, 26 Dec 2026, with every load test, killed server and deploy so far in it:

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

Looked at: 10,437 orders, 10,256 offers, 9,835 accepts. The same script finds the damage in the "both removed" version
above, so it can tell the difference.
