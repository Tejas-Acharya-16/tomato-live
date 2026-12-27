// Shared by the demos: API calls, the map, and the ticket rail.

export const $ = selector => document.querySelector(selector);
export const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
export const narrow = () => innerWidth <= 860;
export const plain = status => status.replaceAll('_', ' ').toLowerCase();

/** How many of this page's requests each server answered. */
export const answeredBy = {};

export async function api(method, path, { token, body, headers = {} } = {}) {
  const all = { ...headers };
  if (token) all.Authorization = 'Bearer ' + token;
  if (body !== undefined) all['Content-Type'] = 'application/json';
  const response = await fetch(path, { method, headers: all, body: body === undefined ? undefined : JSON.stringify(body) });
  const server = response.headers.get('X-Served-By');
  answeredBy[server] = (answeredBy[server] ?? 0) + 1;
  let data = null;
  try { data = await response.json(); } catch (e) { /* an empty body is fine */ }
  return { status: response.status, data };
}

export function must(result, ...allowed) {
  if (!allowed.includes(result.status)) {
    throw new Error(result.status + ' ' + (result.data?.error?.message ?? 'unexpected answer'));
  }
  return result;
}

export const newKey = () => 'demo-' + Date.now() + '-' + Math.random().toString(36).slice(2);

export function setStatus(order, actor, status) {
  return api('POST', `/api/orders/${order.id}/status`, { token: actor.token, body: { status } });
}

export function ping(rider) {
  return api('POST', `/api/riders/${rider.id}/location`, { token: rider.token, body: rider.at });
}

export function accept(rider, offer) {
  return api('POST', `/api/riders/${rider.id}/offers/${offer.offer_id}/accept`, { token: rider.token });
}

export function metres(a, b) {
  const r = Math.PI / 180;
  const h = Math.sin((b.lat - a.lat) * r / 2) ** 2
      + Math.cos(a.lat * r) * Math.cos(b.lat * r) * Math.sin((b.lng - a.lng) * r / 2) ** 2;
  return 2 * 6371000 * Math.asin(Math.sqrt(h));
}

/** Waits until one of these riders holds an offer for the order. */
export async function nextOffer(order, riders, limitSeconds) {
  const deadline = Date.now() + limitSeconds * 1000;
  while (Date.now() < deadline) {
    for (const rider of riders) {
      const { data } = must(await api('GET', `/api/riders/${rider.id}/offers`, { token: rider.token }), 200);
      const offer = data.offers.find(o => o.order_id === order.id);
      if (offer) return { rider, offer };
    }
    await sleep(400);
  }
  throw new Error('No demo rider was offered this order. Another rider on this server may be closer. Run it again.');
}

/**
 * What a customer's phone would do: keep one connection open and take whatever the server pushes.
 * If the server has no place left for another viewer, ask for the order every 3 s instead.
 */
export function follow(order, token, onUpdate) {
  const source = new EventSource(`/api/orders/${order.id}/track?token=${encodeURIComponent(token)}`);
  let asking;
  const close = () => { source.close(); clearInterval(asking); };
  const take = data => {
    onUpdate(data);
    // The server ends the stream on a final status; closing here stops the browser from reconnecting.
    if (data.status === 'DELIVERED' || data.status === 'CANCELLED') close();
  };
  source.onmessage = event => take(JSON.parse(event.data));
  source.onerror = () => {
    if (source.readyState !== EventSource.CLOSED || asking) return; // a lost connection comes back by itself
    asking = setInterval(async () => {
      const { status, data } = await api('GET', `/api/orders/${order.id}`, { token });
      if (status === 200) take({ ...data, type: 'location' });
    }, 3000);
  };
  return { close };
}

/** Moves a rider in steps, reporting every new position to the server. A line shows where they are heading. */
export async function drive(rider, to, seconds) {
  const from = { ...rider.at };
  const ticks = Math.max(1, Math.round(seconds / 0.8));
  rider.moving = true;
  rider.pin.head(to);
  for (let i = 1; i <= ticks; i++) {
    rider.at = { lat: from.lat + (to.lat - from.lat) * i / ticks, lng: from.lng + (to.lng - from.lng) * i / ticks };
    rider.pin.move(rider.at);
    await ping(rider);
    await sleep(800);
  }
  rider.pin.head(null);
  rider.moving = false;
}

// The demo still works, without a map, if the map library cannot be loaded.
const map = window.L ? L.map('map', { scrollWheelZoom: false, zoomSnap: 0.25, zoomControl: false }).setView([12.9698, 77.7500], 14) : null;
if (map) {
  L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png',
      { maxZoom: 19, attribution: '&copy; OpenStreetMap contributors' }).addTo(map);
}
if (map) L.control.zoom({ position: 'topright' }).addTo(map);
if (map) new ResizeObserver(() => map.invalidateSize()).observe($('#map'));
let pins = [];

export function clearMap(...places) {
  pins.forEach(pin => pin.remove());
  pins = [];
  map?.invalidateSize();
  // On a wide screen the text stands on the left part of the map and the order's panel at the bottom,
  // so the action goes to the free part.
  const height = $('#map').offsetHeight;
  const free = $('.stage').classList.contains('one') ? Math.max(200, innerHeight - (innerWidth < 1200 ? 560 : 480)) : height - 60;
  map?.fitBounds(places.map(p => [p.lat, p.lng]), narrow() ? { padding: [26, 40] }
      : { paddingTopLeft: [$('.counter').offsetWidth + 10, 60], paddingBottomRight: [70, height - free] });
}

/** kind: kitchen, door or rider. A rider takes the colour of the ticket they carry: fetching or coming. */
export function pin(at, text, kind) {
  if (!map) return { move() {}, show() {}, head() {}, remove() {} };
  const element = document.createElement('span');
  element.className = 'pin ' + kind;
  element.textContent = kind === 'rider' && narrow() ? text.slice(0, 2) : text; // a phone has no room for names
  const marker = L.marker([at.lat, at.lng], {
    icon: L.divIcon({ html: element, className: kind === 'rider' ? 'glide' : '', iconSize: [0, 0] }),
    interactive: false, keyboard: false, zIndexOffset: kind === 'rider' ? 1000 : 0
  }).addTo(map);
  const way = kind === 'rider' && L.polyline([], { className: 'way', interactive: false }).addTo(map);
  let goal = null;
  const drawWay = () => way && way.setLatLngs(goal ? [marker.getLatLng(), [goal.lat, goal.lng]] : []);
  const made = {
    move: to => { marker.setLatLng([to.lat, to.lng]); drawWay(); },
    show: state => { element.className = `pin ${kind} ${state}`; },
    head: to => { goal = to; drawWay(); },
    remove: () => { marker.remove(); if (way) way.remove(); }
  };
  pins.push(made);
  return made;
}

/** Lines of [name, value], printed like a restaurant bill. The third item makes a line stand out. */
export function printBill(place, lines) {
  $(place).replaceChildren(...lines.map(([name, value, kind]) => {
    const row = document.createElement('div');
    if (kind) row.className = kind;
    row.innerHTML = '<dt></dt><span class="dots"></span><dd></dd>';
    row.querySelector('dt').textContent = name;
    row.querySelector('dd').textContent = value;
    return row;
  }));
}

/** A ticket on the rail. The state is making, fetching, coming or gone, and sets its colour. */
export function ticket(number, restaurant) {
  const item = document.createElement('li');
  item.className = 'ticket making';
  item.innerHTML = '<b></b><span class="from"></span><span class="now"></span>';
  item.querySelector('b').textContent = number;
  item.querySelector('.from').textContent = restaurant;
  $('#tickets').append(item);
  return {
    show(state, text) {
      item.className = 'ticket ' + state;
      item.querySelector('.now').textContent = text;
      if (state === 'gone') setTimeout(() => item.remove(), 500);
    }
  };
}
