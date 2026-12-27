# What hostile testing broke, and the fix

Found by attacking the running server, by load, by stopping its parts, and by reading the code as a stranger.

| Found | Cause | Fix |
|---|---|---|
| A price of `1e100000000` kept a CPU core busy long after the client had given up | BigDecimal aligns scales by building every digit | Range and scale are checked before any arithmetic |
| `/%61pi/auth/login` had no rate limit | The filter compared the raw URI, the router the decoded one | Filters use the decoded path |
| Tracking someone else's order gave an empty 500 | A JSON error could not be written to an event-stream request | Error replies set their content type |
| A finished order's stream stayed open | Nothing closed it | Sends the state, then completes |
| With more orders than riders, a newer order could overtake an older one | Every waiting job retried on its own timer | A freed rider is offered the longest-waiting nearby order in the same transaction |
| That order was still skipped now and then; GitHub's slower machine showed it | `SKIP LOCKED`: another worker was retrying it at that moment | The worker waits for the lock and looks again |
| Dispatch ran inside the request that marked an order delivered | It was the easiest place to reuse the freed rider | The request only queues the freed rider; a worker does the rest |
| One order that always failed could stop all dispatch | The queue is oldest first, so it was picked again at once, forever | A failed order moves back 10 s |
| With Redis stopped, reading an order failed, and requests could hang for 60 s | Rider position was treated as required; default timeouts | Orders are shown without a position; 2 s and 5 s timeouts, then 503 |
| A restart took 32 s while anybody was tracking an order | Shutdown waited for streams that never end | Streams are closed first; now under 1 s |
| A test restaurant could be 1.5 km from the point the tester asked for | Positions were scattered around `near` | Restaurants stand exactly at `near`, so "the nearest rider" is the one the tester expects |
| A strict SSE client failed on the keep-alive line | It was sent as data that is not JSON | It is an SSE comment, which clients skip |
| The AI said "I cannot confirm it was delivered" for an order still in the kitchen | True, but a customer in a hurry reads "was delivered" | An answer that names a stage the order has not reached is replaced by the plain facts, and the prompt says so too |
| "Why is it taking so long?" sometimes got the template although the AI was up | The model read the three tools one at a time and had no turn left to answer | One more turn; `theModelMayReadEveryToolOneAtATime` fails without it |
| With two servers, a customer on one missed every change made on the other | Streams live in one server's memory | Changes and pings go through Redis pub/sub; a lost message is made up for within 5 s |
| With that, a server no longer started while Redis was down | Subscribing was part of starting | It subscribes when Redis answers |
| A ready order waited up to 0.3 s for its first offer | Workers slept between two looks at an empty queue | The commit wakes a worker; p95 went from 0.29 s to 0.01 s |
| Two customers on one trip got the same ETA, 158 s, though the second waits three times as long | The ETA knew only one order | It follows the rider's stops; the second one's time falls when the first is delivered |
| Food that had been cooking for 85 minutes was "2 minutes away" | A countdown with a floor | Once late, expect another quarter of the time already taken |
| A second load test at the same place, 25 s after the first: p95 30.9 s instead of 1 s | The first test's riders had stopped answering but count as online for 60 s, and each was given 30 s to accept | Riders who missed four pings are asked after all others; p95 1.0 s in the same test |
| A rider with a valid token got a 401, about once in four restarts | The JWT library loads its JSON parts on first use, and two first requests at the same moment broke that. The filter called every exception "invalid token" | One thread loads them at startup, and only a bad token is a 401. 26 restarts under load without one |
| With two servers, the demo's payment was refused half the time | Its customers were remembered in one server's memory | They are in Redis |
| A NUL character in a name, a sign-in, an item or a payment id gave a 500 | JSON allows it, PostgreSQL does not | What PostgreSQL calls a "data exception" is answered with 400, in one place |
| `{"status": 1}` accepted an order | Jackson read the number as a position in the list of states | Numbers are refused, and the error lists what is allowed |
| A URL with `%00` got an HTML error page | Tomcat refuses it before Spring sees it | Tomcat's own errors use the same JSON |
| One wrong counter could have stopped all dispatch | Giving a rider's place back failed, was rolled back and tried again first, forever | The counter stops at zero and the queue goes on. Found by a new test, never seen live |
| No security headers | Nobody had looked | Set on every reply, checked from outside |
| With a million old orders, operations waited 1.9 s for the list of orders in one state | The state was a parameter. After five calls PostgreSQL settles on one plan for every state, and that one cannot use the small index of open orders | The state, a value of our own enum, is written into the query: 6 ms |
| With 9,000 customers watching one server, it answered nobody any more, payments included | Each stream holds one of Tomcat's 8,192 connections and 115 KB. Memory would have been next | 2,000 viewers per server. The next one gets a 503 and asks for the order every few seconds instead |
| The repair of lost tracking messages failed now and then while customers joined | The query walked a live set twice, and it had grown in between: 1,205 ids for 1,204 places | The ids are copied once, into one array |
| `Content-Type: multipart/form-data` without a boundary was a 500, on every endpoint | Spring reads uploads before it knows whether anybody wants them | Nobody uploads files here, so that part is switched off. Found by Schemathesis, not by me |
| 188 known vulnerabilities in libraries and system packages, 10 of them critical | Spring Boot 3.5 no longer gets free updates, and the base image is older than its packages | Spring Boot 4.2, and system packages updated in the build. 0 are left |
| After that upgrade `/api/orders?=1` was a 500 | Tomcat 11 refuses a parameter without a name by throwing an exception, where Tomcat 10 ignored it | It is a 400 now. Found by Schemathesis |
| An error in a filter was answered in another format than all others | Spring's own error page came first | It is switched off, so the one error format is left |
| An order with a total of 0.001 was a 500 | It is above 0, and rounded to two decimals it is 0.00, which the database refuses | Round first, then check. Found by Schemathesis |
| Two servers started together on an empty database: in two of three tries one of them died | Each looked whether the demo accounts exist, and then both wrote them | The one that comes second accepts that the account is there. 12 of 12 starts since |
| The API also read YAML | The documentation library brings a YAML parser along, and Spring uses whatever it finds | Only JSON is accepted, anything else is a 415 |
| Redis and one server died together, and the other server could not find Redis any more: for up to 64 s, and with Spring Boot 4 for 10 minutes | Docker gave Redis a new address. Java remembers the old one for 30 s, the newer Redis client for as long as Docker's DNS allows, 600 s | Both ask again after 1 s: 2.3 s at worst in 451 tries. Found because 3 of 472 rounds of random failures went wrong |
| Every closed tracking page logged a stack trace | A client leaving was handled as an unknown error | It is expected and ignored; container logs are capped |
