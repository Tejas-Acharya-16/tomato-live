// One order from payment to doorstep, with every call to the server written out.
import { $, accept, api, clearMap, drive, follow, metres, must, narrow, newKey, nextOffer, pin, ping, plain, setStatus, sleep, ticket } from './common.js';
import { pass } from './line.js';

class Stopped extends Error {}

let session, order, stream, updates, wanted;

const count = station => { if (wanted()) pass(station); };

function step(title) {
  if (!wanted()) throw new Stopped();
  const item = document.createElement('li');
  item.className = 'doing';
  item.innerHTML = '<h2></h2><ul></ul>';
  item.querySelector('h2').textContent = title;
  const before = $('#steps').lastElementChild?.getBoundingClientRect();
  $('#steps').append(item);
  // The list grows out of a small screen. The page follows it, unless the visitor is reading something else.
  if (!narrow() && before && before.bottom > 0 && before.top < innerHeight) {
    requestAnimationFrame(() => item.scrollIntoView({ block: 'nearest' }));
  }
  return {
    log(text) {
      const line = document.createElement('li');
      line.textContent = text;
      item.querySelector('ul').append(line);
    },
    done() { item.className = 'done'; },
    fail(text) { item.className = 'failed'; this.log(text); }
  };
}

function show(data) {
  if (!wanted()) return;
  $('#state').textContent = plain(data.status);
  $('#eta').textContent = data.eta_seconds == null ? '' : `arrives in about ${Math.max(1, Math.round(data.eta_seconds / 60))} min`;
  updates++;
  count('tracked');
  $('#updates').textContent = updates + ' live updates received';
}

async function change(current, actor, status) {
  must(await setStatus(order, actor, status), 200);
  current.log(`POST /api/orders/:id/status ${status}: 200`);
}

/** Stops at the next step once {@code stillWanted()} says that the visitor chose something else. */
export async function oneOrder(stillWanted) {
  stream?.close();
  wanted = stillWanted;
  updates = 0;
  let keepAlive;
  let current = step('Set up one restaurant, one customer and three riders');
  try {
    session = must(await api('POST', '/api/demo/session'), 200).data;
    const { restaurants: [restaurant], customer, riders } = session;
    clearMap(restaurant.at, customer.at, ...riders.map(r => r.at));
    pin(restaurant.at, restaurant.name, 'kitchen');
    pin(customer.at, '', 'door');
    for (const rider of riders) {
      rider.pin = pin(rider.at, rider.name, 'rider');
      must(await ping(rider), 200);
    }
    // A rider that is silent for 60 s goes offline, so idle riders keep reporting.
    keepAlive = setInterval(() => riders.filter(r => !r.moving).forEach(ping), 4000);
    current.log(session.area);
    current.log('POST /api/riders/:id/location: 200 for all three');
    current.done();

    current = step('Customer places an order');
    const request = {
      token: customer.token,
      headers: { 'Idempotency-Key': newKey() },
      body: {
        restaurant_id: restaurant.id,
        drop: customer.at,
        items: [{ name: 'Paneer biryani', qty: 1, price: 249 }, { name: 'Masala chaas', qty: 2, price: 49 }]
      }
    };
    order = must(await api('POST', '/api/orders', request), 201).data;
    count('placed');
    current.log(`POST /api/orders: 201, total ₹${order.total}`);
    const again = must(await api('POST', '/api/orders', request), 200);
    current.log(`Same request, same Idempotency-Key: 200, ${again.data.id === order.id ? 'same order' : 'A DIFFERENT ORDER'}`);
    current.done();
    const paper = ticket('1', restaurant.name);
    paper.show('making', 'Waiting for payment');
    $('#follow').hidden = false;
    stream = follow(order, customer.token, show);

    current = step('Payment webhook');
    const forged = await api('POST', '/api/payments/webhook', {
      headers: { 'X-Signature': `t=${Math.floor(Date.now() / 1000)},v1=${'0'.repeat(64)}` },
      body: { id: 'forged-' + Date.now(), type: 'payment.succeeded', data: { order_id: order.id, amount: order.total } }
    });
    must(forged, 401);
    current.log('Forged signature: 401, the order stays unpaid');
    const paid = must(await api('POST', `/api/demo/pay/${order.id}`, { token: customer.token }), 200).data;
    count('paid');
    current.log(`Signed payment.succeeded: accepted, duplicate ${paid.first.duplicate}`);
    current.log(`Same event replayed: accepted, duplicate ${paid.replay.duplicate}, not applied twice`);
    current.done();

    current = step('Restaurant accepts and cooks');
    await sleep(1000);
    await change(current, restaurant, 'ACCEPTED');
    paper.show('making', 'Cooking');
    await sleep(2000);
    await change(current, restaurant, 'READY');
    count('ready');
    paper.show('making', 'Finding a rider');
    current.done();

    current = step('Dispatch offers the order to the nearest free rider');
    const readyAt = Date.now();
    const { rider, offer } = await nextOffer(order, riders, 20);
    count('offered');
    current.log(`Offer to ${rider.name}, ${Math.round(metres(rider.at, restaurant.at))} m away, ${Date.now() - readyAt} ms after the food was ready`);
    must(await accept(rider, offer), 200);
    count('accepted');
    current.log(`${rider.name}: POST .../offers/:offerId/accept: 200`);
    current.done();

    current = step(`${rider.name} rides to the restaurant`);
    rider.pin.show('fetching');
    paper.show('fetching', `${rider.name} is fetching it`);
    await drive(rider, restaurant.at, 8);
    await change(current, rider, 'PICKED_UP');
    current.done();

    current = step(`${rider.name} delivers`);
    rider.pin.show('coming');
    paper.show('coming', `${rider.name} is on the way`);
    await drive(rider, customer.at, 14);
    await change(current, rider, 'DELIVERED');
    count('delivered');
    rider.pin.show('');
    paper.show('gone', 'Delivered');
    current.done();
  } catch (error) {
    if (!(error instanceof Stopped)) current.fail(error.message);
  } finally {
    clearInterval(keepAlive);
  }
}

$('#ask').addEventListener('submit', async event => {
  event.preventDefault();
  const answer = $('#answer');
  answer.textContent = 'Checking the order…';
  const result = await api('POST', '/api/support/ask',
      { token: session.customer.token, body: { question: $('#question').value, order_id: order.id } });
  if (result.status !== 200) {
    answer.textContent = result.data?.error?.message ?? 'Support is not available right now. Ask again in a minute.';
    return;
  }
  const data = result.data;
  answer.textContent = data.answer;
  const detail = document.createElement('small');
  detail.textContent = `Written by ${data.source === 'llm' ? 'an AI model and checked against the order' : 'fixed rules, without an AI model'}, `
      + `after reading ${data.tool_calls.map(name => name.replace('get_', '').replaceAll('_', ' ')).join(', ')}.`;
  answer.append(detail);
});

for (const question of document.querySelectorAll('.try button')) {
  question.addEventListener('click', () => {
    $('#question').value = question.textContent;
    $('#ask').requestSubmit();
  });
}
