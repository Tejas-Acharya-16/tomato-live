// The dinner rush: this page plays 1 customer account, 4 kitchens and 12 riders against the public API.
import { $, accept, api, clearMap, drive, follow, metres, must, newKey, pin, ping, setStatus, sleep, ticket } from './common.js';
import { pass } from './line.js';

const ORDERS = 30;
const CAPACITY = 2;
const LIMIT_MS = 180_000;
// HTTP/1.1 allows a browser six connections per server, and every followed order holds one of them.
const FOLLOWED = performance.getEntriesByType('navigation')[0]?.nextHopProtocol === 'http/1.1' ? 2 : ORDERS;

const random = (from, to) => from + Math.random() * (to - from);
const median = values => [...values].sort((a, b) => a - b)[Math.floor(values.length / 2)];

/** An empty bill, so that the page has something to say from the first moment. */
export function emptyBill() {
  printBill([['Orders placed', `0 of ${ORDERS}`], ['Riders found', `0 of ${ORDERS}`], ['Delivered', `0 of ${ORDERS}`],
    ['Trips with two orders at once', '0'], ['Food ready to rider accepted', 'not yet'], ['Orders given to two riders', '0', 'key']]);
}

function printBill(lines) {
  $('#bill').replaceChildren(...lines.map(([name, value, kind]) => {
    const row = document.createElement('div');
    if (kind) row.className = kind;
    row.innerHTML = '<dt></dt><span class="dots"></span><dd></dd>';
    row.querySelector('dt').textContent = name;
    row.querySelector('dd').textContent = value;
    return row;
  }));
}

/** Runs until everything is delivered, or until {@code wanted()} says that the visitor chose something else. */
export async function rush(wanted) {
  const session = must(await api('POST', '/api/demo/session?rush=true'), 200).data;
  const { restaurants, customer, riders } = session;
  const orders = new Map();
  const failures = [];
  const offered = new Set();
  let shared = 0;
  let followed = 0;
  const endBy = Date.now() + LIMIT_MS;
  const open = () => wanted() && Date.now() < endBy && (orders.size < ORDERS || [...orders.values()].some(o => !o.delivered));

  if (!wanted()) return;
  $('#railHint').textContent = `Dinner time in ${session.area}`;
  clearMap(...restaurants.map(r => r.at), ...riders.map(r => r.at));
  restaurants.forEach(r => pin(r.at, r.name, 'kitchen'));
  riders.forEach(r => { r.pin = pin(r.at, r.name, 'rider'); r.orders = []; });
  await Promise.all(riders.map(ping));

  function bill() {
    if (!wanted()) return;
    const all = [...orders.values()];
    const waits = all.filter(o => o.acceptedAt).map(o => (o.acceptedAt - o.readyAt) / 1000);
    const twice = all.filter(o => o.riders.size > 1).length;
    const lines = [
      ['Orders placed', `${all.length} of ${ORDERS}`],
      ['Riders found', `${waits.length} of ${ORDERS}`],
      ['Delivered', `${all.filter(o => o.delivered).length} of ${ORDERS}`],
      ['Trips with two orders at once', String(shared)],
      ['Food ready to rider accepted', waits.length ? `${median(waits).toFixed(1)} s` : 'not yet'],
      ['Orders given to two riders', String(twice), 'key']
    ];
    if (failures.length) lines.push(['Calls that failed', String(failures.length)]);
    printBill(lines);
  }

  const count = station => { if (wanted()) pass(station); };

  async function placeAndCook(number) {
    const restaurant = restaurants[number % restaurants.length];
    const middle = restaurants[0].at;
    const drop = { lat: middle.lat + random(-0.011, 0.011), lng: middle.lng + random(-0.014, 0.014) };
    const { data } = must(await api('POST', '/api/orders', {
      token: customer.token,
      headers: { 'Idempotency-Key': newKey() },
      body: { restaurant_id: restaurant.id, drop, total: Math.round(random(150, 700)) }
    }), 201);
    const order = { id: data.id, restaurant, drop, riders: new Set(), paper: ticket(number, restaurant.name) };
    orders.set(order.id, order);
    count('placed');
    order.paper.show('making', 'Cooking');
    bill();
    if (followed < FOLLOWED) {
      followed++;
      order.stream = follow(order, customer.token, () => count('tracked'));
    }
    must(await api('POST', `/api/demo/pay/${order.id}`, { token: customer.token }), 200);
    count('paid');
    must(await setStatus(order, restaurant, 'ACCEPTED'), 200);
    await sleep(random(1000, 3000));
    must(await setStatus(order, restaurant, 'READY'), 200);
    order.readyAt = Date.now();
    count('ready');
    order.paper.show('making', 'Finding a rider');
  }

  async function takeOffers(rider) {
    const { data } = must(await api('GET', `/api/riders/${rider.id}/offers`, { token: rider.token }), 200);
    for (const offer of data.offers) {
      const order = orders.get(offer.order_id);
      if (!order) continue; // somebody else's order; it goes to the next rider after 30 s
      if (!offered.has(offer.offer_id)) {
        offered.add(offer.offer_id);
        count('offered');
      }
      await sleep(random(150, 500)); // a rider needs a moment to look at the phone
      if ((await accept(rider, offer)).status !== 200) continue;
      order.acceptedAt ??= Date.now();
      order.riders.add(rider.id);
      count('accepted');
      rider.orders.push(order);
      order.paper.show('fetching', `${rider.name} is fetching it`);
      bill();
    }
  }

  /** Collects everything the rider holds at one restaurant, delivers it, and repeats until nothing is left. */
  async function ride(rider) {
    while (rider.orders.length && wanted()) {
      const { restaurant } = rider.orders[0];
      rider.pin.show('fetching');
      await drive(rider, restaurant.at, Math.max(1.6, metres(rider.at, restaurant.at) / 330));
      const load = rider.orders.filter(o => o.restaurant === restaurant);
      if (load.length > 1) shared++;
      for (const order of load) {
        must(await setStatus(order, rider, 'PICKED_UP'), 200);
        order.paper.show('coming', `${rider.name} is on the way`);
        order.door = pin(order.drop, '', 'door');
      }
      rider.pin.show('coming');
      for (const order of load) {
        await drive(rider, order.drop, Math.max(1.6, metres(rider.at, order.drop) / 330));
        must(await setStatus(order, rider, 'DELIVERED'), 200);
        rider.orders.splice(rider.orders.indexOf(order), 1);
        order.delivered = true;
        count('delivered');
        order.door.remove();
        order.paper.show('gone', 'Delivered');
        bill();
      }
    }
    rider.pin.show('');
  }

  async function work(rider) {
    let trip = null;
    for (let round = 0; open(); round++) {
      try {
        if (rider.orders.length < CAPACITY) await takeOffers(rider);
        if (rider.orders.length && !trip) {
          trip = ride(rider).catch(e => failures.push(e.message)).finally(() => { trip = null; });
        }
        if (!rider.moving && round % 4 === 0) await ping(rider);
      } catch (e) {
        failures.push(e.message);
      }
      await sleep(900);
    }
  }

  bill();
  const shifts = riders.map(work);
  const cooking = [];
  for (let number = 1; number <= ORDERS && wanted(); number++) {
    cooking.push(placeAndCook(number).catch(e => failures.push(e.message)));
    await sleep(random(350, 850));
  }
  await Promise.all(cooking);
  await Promise.all(shifts);
  orders.forEach(order => order.stream?.close());
  if (!wanted()) return;

  // Do not trust this page's own count: ask the server about every order.
  const stored = await Promise.all([...orders.values()].map(async o =>
      ({ order: o, data: (await api('GET', `/api/orders/${o.id}`, { token: customer.token })).data })));
  const right = stored.filter(({ order, data }) =>
      data?.status === 'DELIVERED' && order.riders.size === 1 && order.riders.has(data.rider_id)).length;
  $('#railHint').textContent = right === ORDERS
      ? `All ${ORDERS} orders read back from the server. Each was delivered by the one rider who accepted it.`
      : `Read back from the server: ${right} of ${ORDERS} orders were delivered by the one rider who accepted them.`;
}
