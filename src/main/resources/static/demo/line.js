// The strip under the map: every order passes these stations, and each count is something the server confirmed.
import { $ } from './common.js';

const STATIONS = [
  ['placed', 'Placed', 'Idempotency key checked'],
  ['paid', 'Paid', 'Webhook signature checked'],
  ['ready', 'Food ready', 'Job queued in PostgreSQL'],
  ['offered', 'Rider offered', 'Nearest free one, from Redis'],
  ['accepted', 'Accepted', 'Row lock, so one winner'],
  ['tracked', 'Live updates', 'Pushed to the customer'],
  ['delivered', 'Delivered', 'The rider is free again']
];
const calm = matchMedia('(prefers-reduced-motion: reduce)');
const counts = {};
const items = {};

for (const [name, title, how] of STATIONS) {
  const item = document.createElement('li');
  item.innerHTML = '<span class="track"></span><b>0</b><strong></strong><span class="how"></span>';
  item.querySelector('strong').textContent = title;
  item.querySelector('.how').textContent = how;
  $('#line').append(item);
  items[name] = item;
  counts[name] = 0;
}

export function clearLine() {
  for (const name in counts) {
    counts[name] = 0;
    items[name].querySelector('b').textContent = '0';
  }
}

/** One order reached a station: count it, and send a dot along the track that leads there. */
export function pass(name) {
  items[name].querySelector('b').textContent = ++counts[name];
  const track = items[name].querySelector('.track');
  if (calm.matches || document.hidden || track.childElementCount > 5) return;
  const dot = document.createElement('i');
  track.append(dot);
  dot.animate([{ transform: 'translateX(-100%)' }, { transform: 'none' }], { duration: 650, easing: 'cubic-bezier(.3,0,.2,1)' })
      .finished.finally(() => dot.remove());
}
