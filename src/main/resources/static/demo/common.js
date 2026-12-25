// Shared by both demos: API calls, the map, and the ticket rail.

export const $ = selector => document.querySelector(selector);
export const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
export const narrow = () => innerWidth <= 860;
export const plain = status => status.replaceAll('_', ' ').toLowerCase();

export async function api(method, path, { token, body, headers = {} } = {}) {
  const all = { ...headers };
  if (token) all.Authorization = 'Bearer ' + token;
  if (body !== undefined) all['Content-Type'] = 'application/json';
  const response = await fetch(path, { method, headers: all, body: body === undefined ? undefined : JSON.stringify(body) });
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

/** Moves a rider in steps, reporting every new position to the server. */
export async function drive(rider, to, seconds) {
  const from = { ...rider.at };
  const ticks = Math.max(1, Math.round(seconds / 0.8));
  rider.moving = true;
  for (let i = 1; i <= ticks; i++) {
    rider.at = { lat: from.lat + (to.lat - from.lat) * i / ticks, lng: from.lng + (to.lng - from.lng) * i / ticks };
    rider.pin.move(rider.at);
    await ping(rider);
    await sleep(800);
  }
  rider.moving = false;
}

// The demo still works, without a map, if the map library cannot be loaded.
const map = window.L ? L.map('map', { scrollWheelZoom: false, zoomSnap: 0.25 }).setView([12.9698, 77.7500], 14) : null;
if (map) {
  L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png',
      { maxZoom: 19, attribution: '&copy; OpenStreetMap contributors' }).addTo(map);
}
let pins = [];

export function clearMap(...places) {
  pins.forEach(pin => pin.remove());
  pins = [];
  map?.fitBounds(places.map(p => [p.lat, p.lng]), { padding: narrow() ? [26, 26] : [50, 40] });
}

/** kind: kitchen, door or rider. A rider takes the colour of the ticket they carry: fetching or coming. */
export function pin(at, text, kind) {
  if (!map) return { move() {}, show() {}, remove() {} };
  const element = document.createElement('span');
  element.className = 'pin ' + kind;
  element.textContent = kind === 'rider' && narrow() ? text.slice(0, 2) : text; // a phone has no room for names
  const marker = L.marker([at.lat, at.lng], {
    icon: L.divIcon({ html: element, className: kind === 'rider' ? 'glide' : '', iconSize: [0, 0] }),
    interactive: false, keyboard: false, zIndexOffset: kind === 'rider' ? 1000 : 0
  }).addTo(map);
  const made = {
    move: to => marker.setLatLng([to.lat, to.lng]),
    show: state => { element.className = `pin ${kind} ${state}`; },
    remove: () => marker.remove()
  };
  pins.push(made);
  return made;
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
