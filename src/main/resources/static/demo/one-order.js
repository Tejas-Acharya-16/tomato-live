// One order from payment to doorstep, with every call to the server written out.
import { $, accept, api, clearMap, drive, metres, must, newKey, pin, ping, plain, setStatus, sleep, ticket } from './common.js';

let session, order, stream, updates;

function step(title) {
  const item = document.createElement('li');
  item.className = 'doing';
  item.innerHTML = '<h2></h2><ul></ul>';
  item.querySelector('h2').textContent = title;
  $('#steps').append(item);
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
  $('#state').textContent = plain(data.status);
  $('#eta').textContent = data.eta_seconds == null ? '' : `arrives in about ${Math.max(1, Math.round(data.eta_seconds / 60))} min`;
  updates++;
  $('#updates').textContent = updates + ' live updates received';
}

/** What a customer's phone would do: keep one connection open and show whatever the server pushes. */
function follow(token) {
  const source = new EventSource(`/api/orders/${order.id}/track?token=${encodeURIComponent(token)}`);
  const handle = event => {
    const data = JSON.parse(event.data);
    show(data);
    // The server ends the stream on a final status; closing here stops the browser from reconnecting.
    if (data.status === 'DELIVERED' || data.status === 'CANCELLED') source.close();
  };
  source.addEventListener('status', handle);
  source.addEventListener('location', handle);
  return source;
}

async function change(current, actor, status) {
  must(await setStatus(order, actor, status), 200);
  current.log(`POST /api/orders/:id/status ${status}: 200`);
}

/** Waits until one of the demo riders (other than the excluded one) holds an offer for this order. */
async function nextOffer(excluded, limitSeconds) {
  const deadline = Date.now() + limitSeconds * 1000;
  while (Date.now() < deadline) {
    for (const rider of session.riders.filter(r => r !== excluded)) {
      const { data } = must(await api('GET', `/api/riders/${rider.id}/offers`, { token: rider.token }), 200);
      const offer = data.offers.find(o => o.order_id === order.id);
      if (offer) return { rider, offer };
    }
    await sleep(500);
  }
  throw new Error('No demo rider was offered this order. Another rider on this server may be closer. Run it again.');
}

export async function oneOrder(firstRiderIgnores) {
  stream?.close();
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
    current.log(`POST /api/orders: 201, total ₹${order.total}`);
    const again = must(await api('POST', '/api/orders', request), 200);
    current.log(`Same request, same Idempotency-Key: 200, ${again.data.id === order.id ? 'same order' : 'A DIFFERENT ORDER'}`);
    current.done();
    const paper = ticket('1', restaurant.name);
    paper.show('making', 'Waiting for payment');
    $('#follow').hidden = false;
    stream = follow(customer.token);

    current = step('Payment webhook');
    const forged = await api('POST', '/api/payments/webhook', {
      headers: { 'X-Signature': `t=${Math.floor(Date.now() / 1000)},v1=${'0'.repeat(64)}` },
      body: { id: 'forged-' + Date.now(), type: 'payment.succeeded', data: { order_id: order.id, amount: order.total } }
    });
    must(forged, 401);
    current.log('Forged signature: 401, the order stays unpaid');
    const paid = must(await api('POST', `/api/demo/pay/${order.id}`, { token: customer.token }), 200).data;
    current.log(`Signed payment.succeeded: accepted, duplicate ${paid.first.duplicate}`);
    current.log(`Same event replayed: accepted, duplicate ${paid.replay.duplicate}, not applied twice`);
    current.done();

    current = step('Restaurant accepts and cooks');
    await sleep(1000);
    await change(current, restaurant, 'ACCEPTED');
    paper.show('making', 'Cooking');
    await sleep(2000);
    await change(current, restaurant, 'READY');
    paper.show('making', 'Finding a rider');
    current.done();

    current = step('Dispatch offers the order to the nearest free rider');
    const readyAt = Date.now();
    let { rider, offer } = await nextOffer(null, 20);
    current.log(`Offer to ${rider.name}, ${Math.round(metres(rider.at, restaurant.at))} m away, after ${((Date.now() - readyAt) / 1000).toFixed(1)} s`);
    if (firstRiderIgnores) {
      current.log(`${rider.name} does not answer. The offer closes after 30 s.`);
      const late = { rider, offer };
      ({ rider, offer } = await nextOffer(late.rider, 45));
      current.log(`Offer moved to ${rider.name}, ${Math.round(metres(rider.at, restaurant.at))} m away`);
      const refused = must(await accept(late.rider, late.offer), 409);
      current.log(`${late.rider.name} accepts too late: 409 ${refused.data.error.code}`);
    }
    must(await accept(rider, offer), 200);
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
    rider.pin.show('');
    paper.show('gone', 'Delivered');
    current.done();
  } catch (error) {
    current.fail(error.message);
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
