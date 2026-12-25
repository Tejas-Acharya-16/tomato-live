// The dinner rush: this page plays 1 customer account, 4 kitchens and 12 riders against the public API.
import { $, accept, api, clearMap, drive, metres, must, newKey, pin, ping, setStatus, sleep, ticket } from './common.js';

const ORDERS = 30;
const CAPACITY = 2;
const LIMIT_MS = 180_000;

const random = (from, to) => from + Math.random() * (to - from);
const median = values => [...values].sort((a, b) => a - b)[Math.floor(values.length / 2)];

export async function rush() {
  const session = must(await api('POST', '/api/demo/session?rush=true'), 200).data;
  const { restaurants, customer, riders } = session;
  const orders = new Map();
  const failures = [];
  let shared = 0;
  const endBy = Date.now() + LIMIT_MS;
  const open = () => Date.now() < endBy && (orders.size < ORDERS || [...orders.values()].some(o => !o.delivered));

  clearMap(...restaurants.map(r => r.at), ...riders.map(r => r.at));
  restaurants.forEach(r => pin(r.at, r.name, 'kitchen'));
  riders.forEach(r => { r.pin = pin(r.at, r.name, 'rider'); r.orders = []; });
  await Promise.all(riders.map(ping));

  function bill(note) {
    const all = [...orders.values()];
    const waits = all.filter(o => o.acceptedAt).map(o => (o.acceptedAt - o.readyAt) / 1000);
    const twice = all.filter(o => o.riders.size > 1).length;
    const lines = [
      ['Orders placed', `${all.length} of ${ORDERS}`],
      ['Riders found', `${waits.length} of ${ORDERS}`],
      ['Delivered', `${all.filter(o => o.delivered).length} of ${ORDERS}`],
      ['Trips with two orders at once', String(shared)],
      ['Food ready to rider accepted', waits.length ? `${median(waits).toFixed(1)} s` : ''],
      ['Orders given to two riders', String(twice), 'key']
    ];
    if (failures.length) lines.push(['Calls that failed', String(failures.length)]);
    $('#bill').replaceChildren(...lines.map(([name, value, kind]) => {
      const row = document.createElement('div');
      if (kind) row.className = kind;
      row.innerHTML = '<dt></dt><span class="dots"></span><dd></dd>';
      row.querySelector('dt').textContent = name;
      row.querySelector('dd').textContent = value;
      return row;
    }));
    if (note) {
      const p = document.createElement('p');
      p.textContent = note;
      $('#bill').append(p);
    }
    $('#bill').hidden = false;
  }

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
    order.paper.show('making', 'Cooking');
    bill();
    must(await api('POST', `/api/demo/pay/${order.id}`, { token: customer.token }), 200);
    must(await setStatus(order, restaurant, 'ACCEPTED'), 200);
    await sleep(random(1000, 3000));
    must(await setStatus(order, restaurant, 'READY'), 200);
    order.readyAt = Date.now();
    order.paper.show('making', 'Finding a rider');
  }

  async function takeOffers(rider) {
    const { data } = must(await api('GET', `/api/riders/${rider.id}/offers`, { token: rider.token }), 200);
    for (const offer of data.offers) {
      const order = orders.get(offer.order_id);
      if (!order) continue; // somebody else's order; it goes to the next rider after 30 s
      await sleep(random(150, 500)); // a rider needs a moment to look at the phone
      if ((await accept(rider, offer)).status !== 200) continue;
      order.acceptedAt ??= Date.now();
      order.riders.add(rider.id);
      rider.orders.push(order);
      order.paper.show('fetching', `${rider.name} is fetching it`);
      bill();
    }
  }

  /** Collects everything the rider holds at one restaurant, delivers it, and repeats until nothing is left. */
  async function ride(rider) {
    while (rider.orders.length) {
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
  for (let number = 1; number <= ORDERS; number++) {
    cooking.push(placeAndCook(number).catch(e => failures.push(e.message)));
    await sleep(random(350, 850));
  }
  await Promise.all(cooking);
  await Promise.all(shifts);

  // Do not trust this page's own count: ask the server about every order.
  const stored = await Promise.all([...orders.values()].map(async o =>
      ({ order: o, data: (await api('GET', `/api/orders/${o.id}`, { token: customer.token })).data })));
  const right = stored.filter(({ order, data }) =>
      data?.status === 'DELIVERED' && order.riders.size === 1 && order.riders.has(data.rider_id)).length;
  bill(right === ORDERS
      ? `Read all ${ORDERS} orders back from the server. Each was delivered by the one rider who accepted it.`
      : `Read the orders back from the server: ${right} of ${ORDERS} were delivered by the one rider who accepted them.`);
}
